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

package com.android.settingslib.bluetooth

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile.CONNECTION_POLICY_FORBIDDEN
import android.bluetooth.BluetoothUuid
import android.content.Context
import android.content.DialogInterface.BUTTON_NEGATIVE
import android.content.DialogInterface.BUTTON_NEUTRAL
import android.content.DialogInterface.BUTTON_POSITIVE
import android.content.DialogInterface.OnClickListener
import android.content.Intent
import android.os.SystemProperties
import android.os.UserHandle
import android.os.UserManager
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.android.settingslib.R
import com.android.settingslib.utils.ThreadUtils
import org.json.JSONObject

/** A2DP service state. A single-device transfer isn't a sharing session. */
data class DualAudioState(
    val devices: List<String>,
    val sharing: Boolean,
    val connecting: Boolean,
    val waiting: Boolean,
    val failed: Boolean,
    val codec: String?,
    val canStop: Boolean,
    val transferring: Boolean,
) {
    companion object {
        @JvmStatic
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
            val busy = status == "connecting"
            val sharing = inSession && !busy && current.size == 2
            val waiting = inSession && current.size == 1 && status == "ready"
            val connecting = busy && requested.size == 2
            return DualAudioState(
                devices = when {
                    connecting -> requested
                    inSession && !busy -> current
                    else -> emptyList()
                },
                sharing = sharing,
                connecting = connecting,
                waiting = waiting,
                failed = status == "failed",
                canStop = connecting || (inSession && !busy),
                transferring = busy && !connecting,
                codec = state.optString("codec").takeIf { sharing && it in setOf("AAC", "SBC") },
            )
        }
    }
}

/** The classic A2DP picker shared by Sound settings and the Bluetooth tile. */
object DualAudioSharing {
    const val QUERY = "com.android.bluetooth.action.QUERY_AUDIO_SHARING"
    const val STATE = "com.android.bluetooth.action.AUDIO_SHARING_STATE"
    private const val REQUEST = "com.android.bluetooth.action.REQUEST_AUDIO_SHARING"

    private data class Sink(val address: String, val label: String, val active: Boolean)

    @JvmStatic
    fun isAllowed(context: Context, user: Int): Boolean {
        val manager = context.getSystemService(UserManager::class.java) ?: return false
        val handle = UserHandle.of(user)
        return !manager.hasUserRestrictionForUser(UserManager.DISALLOW_BLUETOOTH, handle) &&
            !manager.hasUserRestrictionForUser(UserManager.DISALLOW_CONFIG_BLUETOOTH, handle)
    }

    private fun available(context: Context, manager: LocalBluetoothManager?, user: Int): Boolean =
        user == ActivityManager.getCurrentUser() &&
            manager?.bluetoothAdapter?.isEnabled == true &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
            isAllowed(context, user)

    // Match A2dpService.handleAudioSharingRequest. Never change a profile's connection policy.
    private fun sinks(manager: LocalBluetoothManager): List<Sink> {
        val profile = manager.profileManager.a2dpProfile ?: return emptyList()
        if (!profile.isProfileReady) return emptyList()
        val le = manager.profileManager.leAudioProfile
        val dualMode = SystemProperties.getBoolean("persist.bluetooth.enable_dual_mode_audio", false)
        val active = profile.activeDevice
        return manager.cachedDeviceManager.cachedDevicesCopy.mapNotNull { cached ->
            val device = cached.device
            if (device.bondState != BluetoothDevice.BOND_BONDED) return@mapNotNull null
            val uuids = device.uuids ?: return@mapNotNull null
            if (BluetoothUuid.A2DP_SINK !in uuids ||
                profile.getConnectionPolicy(device) == CONNECTION_POLICY_FORBIDDEN ||
                (dualMode && BluetoothUuid.COORDINATED_SET in uuids && le?.isProfileReady == true &&
                    le.getConnectionPolicy(device) != CONNECTION_POLICY_FORBIDDEN)
            ) return@mapNotNull null
            val name = cached.name.takeUnless { it == device.address }.orEmpty()
            Sink(device.address, name, device == active)
        }.distinctBy { it.address }.sortedByDescending { it.active }
    }

    @JvmStatic
    fun show(
        dialog: AlertDialog,
        manager: LocalBluetoothManager?,
        preferred: List<String>,
        canStop: Boolean,
    ) {
        val context = dialog.context
        val user = ActivityManager.getCurrentUser()
        if (manager == null || !available(context, manager, user)) {
            Toast.makeText(context, R.string.dual_audio_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val list = ListView(context).apply { choiceMode = ListView.CHOICE_MODE_MULTIPLE }
        val empty = TextView(context).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, padding / 2)
            gravity = Gravity.CENTER
            setText(R.string.dual_audio_loading)
        }
        dialog.setTitle(R.string.dual_audio_select)
        dialog.setView(FrameLayout(context).apply {
            addView(list, MATCH_PARENT, WRAP_CONTENT)
            addView(empty, MATCH_PARENT, WRAP_CONTENT)
            list.emptyView = empty
        })
        dialog.setButton(BUTTON_NEGATIVE, context.getString(android.R.string.cancel),
            null as OnClickListener?)
        if (canStop) {
            dialog.setButton(BUTTON_NEUTRAL, context.getString(R.string.dual_audio_stop)) { _, _ ->
                request(context, manager, user, emptyList())
            }
        }

        var devices = emptyList<Sink>()
        val selected = linkedSetOf<String>()
        fun canStart(): Boolean =
            selected.size == 2 && (preferred.size != 2 || !selected.containsAll(preferred))

        dialog.setButton(BUTTON_POSITIVE, context.getString(R.string.dual_audio_start)) { _, _ ->
            if (canStart()) request(context, manager, user, selected.toList())
        }
        dialog.show()
        val start = dialog.getButton(BUTTON_POSITIVE)
        start.isEnabled = false
        list.setOnItemClickListener { _, _, index, _ ->
            val address = devices[index].address
            if (!list.isItemChecked(index)) {
                selected.remove(address)
            } else if (selected.size < 2) {
                selected.add(address)
            } else {
                list.setItemChecked(index, false)
                Toast.makeText(context, R.string.dual_audio_limit, Toast.LENGTH_SHORT).show()
            }
            start.isEnabled = canStart()
        }

        // Query profile policies off the UI thread. Ignore results from a closed picker.
        ThreadUtils.postOnBackgroundThread(Runnable {
            val result = try {
                sinks(manager)
            } catch (_: SecurityException) {
                null
            }
            context.mainExecutor.execute {
                if (!dialog.isShowing) return@execute
                if (result == null || !available(context, manager, user)) {
                    empty.setText(R.string.dual_audio_unavailable)
                    return@execute
                }
                if (result.size < 2) {
                    empty.setText(R.string.dual_audio_pair)
                    return@execute
                }
                devices = result
                val labels = devices.mapIndexed { index, sink ->
                    sink.label.ifBlank { context.getString(R.string.dual_audio_device, index + 1) }
                }
                list.adapter = ArrayAdapter(context,
                    android.R.layout.simple_list_item_multiple_choice, labels)
                selected.addAll(initialSelection(devices.map { it.address }, preferred,
                    devices.firstOrNull { it.active }?.address))
                devices.forEachIndexed { index, sink ->
                    list.setItemChecked(index, sink.address in selected)
                }
                start.isEnabled = canStart()
            }
        })
    }

    internal fun initialSelection(
        devices: List<String>,
        preferred: List<String>,
        active: String?,
    ): List<String> {
        val current = preferred.distinct().filter { it in devices }
        return when {
            current.isNotEmpty() -> current.take(2)
            devices.size == 2 -> devices
            active in devices -> listOfNotNull(active)
            else -> emptyList()
        }
    }

    private fun request(
        context: Context,
        manager: LocalBluetoothManager,
        user: Int,
        addresses: List<String>,
    ) {
        // The Bluetooth service treats a one-item request as a transfer and an empty one as
        // Stop. Never filter a stale selection down to either of those operations.
        ThreadUtils.postOnBackgroundThread(Runnable {
            val sent = try {
                val valid = addresses.isEmpty() ||
                    (addresses.size == 2 && addresses[0] != addresses[1] &&
                        sinks(manager).map { it.address }.containsAll(addresses))
                if (valid && available(context, manager, user)) {
                    val intent = Intent(REQUEST).setPackage("com.android.bluetooth")
                if (addresses.isEmpty()) {
                    intent.putExtra("stopSharing", true)
                    // Legacy stacks use a single address to return to ordinary playback.
                    manager.profileManager.a2dpProfile?.activeDevice?.let { active ->
                        intent.putStringArrayListExtra("devices", arrayListOf(active.address))
                    }
                } else {
                    intent.putStringArrayListExtra("devices", ArrayList(addresses))
                }
                context.sendBroadcastAsUser(intent, UserHandle.SYSTEM, Manifest.permission.BLUETOOTH_PRIVILEGED)
                true
                } else false
            } catch (_: SecurityException) {
                false
            }
            if (!sent) {
                context.mainExecutor.execute {
                    Toast.makeText(context, R.string.dual_audio_changed, Toast.LENGTH_LONG).show()
                }
            }
        })
    }
}
