/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.keyguard.ui.composable.elements.nearby

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.delay

/** A normal microphone stream with a fixed deadline. Never compete with another recorder. */
internal class NearbySongSampler(private val context: Context, private val audio: AudioManager) {
    private val rate = ShazamSignatureGenerator.SAMPLE_RATE

    suspend fun recognize(eligible: () -> Boolean): String? {
        if (!eligible() || busy()) return null
        val data = ShortArray(5 * rate)
        val signature = try {
            if (!capture(data, eligible)) return null
            ShazamSignatureGenerator.generateSignature(data)
        } finally {
            data.fill(0)
        } ?: return null
        if (busy() || !eligible()) return null
        return NearbySongLookup.find(signature) { eligible() && !busy() }
    }

    private fun busy(ownSession: Int? = null) = audio.activeRecordingConfigurations.any {
        it.clientAudioSessionId != ownSession && !it.isClientSilenced
    }

    private suspend fun capture(data: ShortArray, eligible: () -> Boolean): Boolean {
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val min = AudioRecord.getMinBufferSize(rate, format.channelMask, format.encoding)
        if (min <= 0) return false
        val recorder = AudioRecord.Builder()
            .setContext(context)
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, rate))
            .build()
        try {
            if (!eligible() || busy()) return false
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return false
            val deadline = SystemClock.elapsedRealtime() + 6500L
            var offset = 0
            var checked = false
            while (offset < data.size && SystemClock.elapsedRealtime() < deadline) {
                delay(100)
                if (!eligible() || busy(recorder.audioSessionId) ||
                    recorder.activeRecordingConfiguration?.isClientSilenced == true) return false
                val count = recorder.read(data, offset, data.size - offset, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) return false
                offset += count
                if (!checked && offset >= rate) {
                    if (silent(data, rate)) return false
                    checked = true
                }
            }
            return offset == data.size && !silent(data, offset)
        } finally {
            recorder.release()
        }
    }

    private fun silent(samples: ShortArray, length: Int): Boolean {
        var sum = 0L
        for (i in 0 until length) sum += samples[i].toLong() * samples[i]
        return sum < 225L * length
    }
}
