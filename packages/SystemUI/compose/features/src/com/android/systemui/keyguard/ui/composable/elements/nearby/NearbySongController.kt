/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.keyguard.ui.composable.elements.nearby

import android.app.AlarmManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.ui.composable.elements.nearby.NearbySongPolicy.Mode
import com.android.systemui.media.remedia.data.repository.MediaPipelineRepository
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import com.android.systemui.util.settings.repository.SecureSettingsForUserRepository
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Single owner for background recognition. All capture and network work runs off the UI thread. */
internal class NearbySongController(
    private val context: Context,
    private val settings: SecureSettingsForUserRepository,
    private val media: MediaPipelineRepository,
    private val users: SelectedUserInteractor,
    private val keyguard: KeyguardInteractor,
    private val power: PowerInteractor,
) {
    private val audio = context.getSystemService(AudioManager::class.java)!!
    private val pm = context.getSystemService(PowerManager::class.java)!!
    private val network = context.getSystemService(ConnectivityManager::class.java)!!
    private val sampler = NearbySongSampler(context, audio)
    private val main = Handler(Looper.getMainLooper())
    private var lastAttempt = -60_000L

    private fun setting(key: String, default: Boolean = false) =
        settings.boolSettingForUser(UserHandle.USER_SYSTEM, key, default)

    private val privacy = combine(
        setting(Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS, true),
        setting(Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS),
        setting(Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, true),
    ) { notifications, privateAllowed, controls -> notifications && privateAllowed && controls }

    private val visible = combine(
        keyguard.isKeyguardVisible,
        keyguard.primaryBouncerShowing,
        keyguard.alternateBouncerShowing,
        users.selectedUser,
    ) { showing, primary, alternate, user ->
        user == UserHandle.USER_SYSTEM && showing && !primary && !alternate
    }

    private fun playing() = media.currentUserEntries.value.values.any {
        it.active && !it.resumption && it.isPlaying == true && it.isLocalSession()
    }

    suspend fun observe(update: (String?) -> Unit) {
        setting(ENABLED).distinctUntilChanged().collectLatest { enabled ->
            if (enabled) observeLockScreen(update) else update(null)
        }
    }

    private suspend fun observeLockScreen(update: (String?) -> Unit) {
        val playback = media.currentUserEntries.map { playing() }.distinctUntilChanged()
        combine(privacy, setting(SCREEN_OFF), visible, power.isInteractive, playback) {
                canDisplay, screenOff, showing, interactive, active ->
                NearbySongPolicy.mode(screenOff, canDisplay, showing, interactive, active)
            }
            .distinctUntilChanged()
            .collectLatest { mode ->
                if (mode == Mode.DISABLED) {
                    update(null)
                    return@collectLatest
                }
                // Keep a fresh match when waking from an opted-in screen-off check.
                val off = mode == Mode.SCREEN_OFF
                var misses = 0
                var wait = if (off) 30_000L else 1_000L
                while (currentCoroutineContext().isActive) {
                    val cooldown = lastAttempt + 60_000L - SystemClock.elapsedRealtime()
                    waitForCheck(maxOf(wait, cooldown), off)
                    val result = attempt(off)
                    if (result != null && currentCoroutineContext().isActive) {
                        update(result)
                        misses = 0
                    } else {
                        update(null)
                        misses++
                    }
                    wait = NearbySongPolicy.nextDelayMs(off, misses) ?: break
                }
            }
    }

    private fun eligible(off: Boolean): Boolean {
        if (users.getSelectedUserId() != UserHandle.USER_SYSTEM ||
            !keyguard.isKeyguardShowing.value || keyguard.isKeyguardOccluded.value ||
            keyguard.primaryBouncerShowing.value || keyguard.alternateBouncerShowing.value ||
            pm.isInteractive == off || pm.isPowerSaveMode || playing() || audio.isMusicActive ||
            audio.mode != AudioManager.MODE_NORMAL || audio.isMicrophoneMute) return false
        val caps = network.getNetworkCapabilities(network.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private suspend fun attempt(off: Boolean): String? {
        val job = currentCoroutineContext()
        try {
            if (!eligible(off) || !context.getSystemService(UserManager::class.java)!!.isUserUnlocked)
                return null
            val lock = if (off) {
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SystemUI:NearbyMusic").apply {
                    acquire(20_000L)
                }
            } else null
            try {
                if (off && !uncovered()) return null
                lastAttempt = SystemClock.elapsedRealtime()
                val song = sampler.recognize { job.isActive && eligible(off) }
                return song?.takeIf { job.isActive && eligible(off) }
            } finally {
                if (lock?.isHeld == true) lock.release()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The microphone, network and provider can disappear during any phase.
            return null
        }
    }

    private suspend fun waitForCheck(ms: Long, off: Boolean) {
        if (!off) {
            delay(ms)
            return
        }
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return delay(ms)
        suspendCancellableCoroutine<Unit> { next ->
            val listener = AlarmManager.OnAlarmListener { if (next.isActive) next.resume(Unit) }
            // Allow batching and Doze deferral. Never schedule through idle restrictions.
            alarms.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + ms,
                "SystemUI:NearbyMusic",
                listener,
                main,
            )
            next.invokeOnCancellation { alarms.cancel(listener) }
        }
    }

    private suspend fun uncovered(): Boolean {
        val sensors = context.getSystemService(SensorManager::class.java) ?: return false
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY) ?: return false
        return withTimeoutOrNull(600L) {
            suspendCancellableCoroutine<Boolean> { next ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        sensors.unregisterListener(this)
                        if (next.isActive) next.resume(event.values[0] >= minOf(sensor.maximumRange, 5f))
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                }
                if (!sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, main)) {
                    next.resume(false)
                }
                next.invokeOnCancellation { sensors.unregisterListener(listener) }
            }
        } ?: false
    }

    private companion object {
        const val ENABLED = "arc_nearby_songs"
        const val SCREEN_OFF = "arc_nearby_songs_screen_off"
    }
}
