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
import com.android.settingslib.bluetooth.DualAudioSharing
import com.android.settingslib.bluetooth.DualAudioState
import com.android.settingslib.bluetooth.LocalBluetoothManager
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.phone.SystemUIDialog
import com.android.systemui.util.settings.SecureSettings
import javax.inject.Inject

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
    private var generation = 0

    fun isEnabled(): Boolean =
        manager != null &&
            secureSettings.getIntForUser("qs_dual_audio_sharing", 1, userTracker.userId) != 0 &&
            DualAudioSharing.isAllowed(userTracker.userContext, userTracker.userId)

    internal fun show(state: DualAudioState) {
        if (state.transferring) return
        val user = userTracker.userId
        val request = ++generation
        val open = Runnable {
            if (request != generation || user != userTracker.userId || !isEnabled() ||
                picker?.isShowing == true
            ) {
                return@Runnable
            }
            val dialog = dialogFactory.create()
            picker = dialog
            DualAudioSharing.show(
                dialog,
                manager,
                state.devices,
                canStop = state.canStop,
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
        generation++
        picker?.dismiss()
        picker = null
    }
}
