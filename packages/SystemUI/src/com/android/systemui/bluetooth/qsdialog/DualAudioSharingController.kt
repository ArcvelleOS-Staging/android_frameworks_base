/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.bluetooth.qsdialog

import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import com.android.settingslib.bluetooth.DualAudioSharing
import com.android.settingslib.bluetooth.LocalBluetoothManager
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.phone.SystemUIDialog
import com.android.systemui.util.settings.SecureSettings
import javax.inject.Inject
import org.json.JSONObject

/** A2DP service state. A single-device transfer isn't a sharing session. */
internal data class DualAudioState(
    val devices: List<String>,
    val sharing: Boolean,
    val connecting: Boolean,
    val waiting: Boolean,
    val failed: Boolean,
    val codec: String?,
) {
    companion object {
        fun parse(value: String): DualAudioState? {
            val state = runCatching { JSONObject(value) }.getOrNull() ?: return null
            val status = state.optString("status")
            if (status !in setOf("ready", "idle", "connecting", "failed")) return null
            fun addresses(key: String): List<String> {
                val array = state.optJSONArray(key) ?: return emptyList()
                return (0 until array.length()).map { array.optString(it) }
                    .filter { BluetoothAdapter.checkBluetoothAddress(it) }.distinct()
            }
            val current = addresses("devices")
            val requested = addresses("requested")
            val inSession = state.optBoolean("sharing")
            val sharing = inSession && current.size == 2
            val waiting = inSession && current.size == 1 && status == "ready"
            val connecting = status == "connecting" && requested.size == 2
            return DualAudioState(
                devices = when {
                    connecting -> requested
                    sharing || waiting -> current
                    else -> emptyList()
                },
                sharing = sharing,
                connecting = connecting,
                waiting = waiting,
                failed = status == "failed",
                codec = state.optString("codec").takeIf { sharing && it in setOf("AAC", "SBC") },
            )
        }
    }
}

/** One per Bluetooth panel. The platform's LE broadcast flow remains separate. */
class DualAudioSharingController
@Inject
constructor(
    private val manager: LocalBluetoothManager?,
    private val dialogFactory: SystemUIDialog.Factory,
    private val activityStarter: ActivityStarter,
    private val userTracker: UserTracker,
    private val secureSettings: SecureSettings,
) {
    private var picker: SystemUIDialog? = null

    fun isEnabled(): Boolean =
        manager != null &&
            secureSettings.getIntForUser("qs_dual_audio_sharing", 1, userTracker.userId) != 0 &&
            DualAudioSharing.isAllowed(userTracker.userContext, userTracker.userId)

    internal fun show(state: DualAudioState) {
        val user = userTracker.userId
        val open = Runnable {
            if (user != userTracker.userId || !isEnabled() || picker?.isShowing == true) {
                return@Runnable
            }
            val dialog = dialogFactory.create()
            picker = dialog
            DualAudioSharing.show(
                dialog,
                manager,
                state.devices,
                canStop = state.sharing || state.connecting || state.waiting,
            )
        }
        val keyguard = userTracker.userContext.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            activityStarter.postQSRunnableDismissingKeyguard(open)
        } else {
            open.run()
        }
    }

    fun dismiss() {
        picker?.dismiss()
        picker = null
    }
}
