/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.footer.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.text.format.Formatter
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import com.android.compose.lifecycle.LaunchedEffectWithLifecycle
import com.android.settingslib.net.DataUsageController
import com.android.settingslib.net.DataUsageUtils
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** Both QS layouts own their collection. No network listener survives the visible footer. */
class FooterActionsDataUsageViewModel @Inject constructor(
    private val users: SelectedUserInteractor,
    private val activityStarter: ActivityStarter,
) {
    private data class Usage(val text: String, val next: Int)

    private fun changes(context: Context, user: Int) = callbackFlow<Unit> {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        try {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.QS_SHOW_DATA_USAGE), false, observer, user
            )
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.QS_DATA_USAGE_CYCLE_TYPE),
                false, observer, user
            )
            trySend(Unit)
            awaitClose()
        } finally {
            resolver.unregisterContentObserver(observer)
        }
    }.conflate()

    private fun networks(context: Context) = callbackFlow<Unit> {
        val cm = context.getSystemService(ConnectivityManager::class.java)!!
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(Unit) }
            override fun onLost(network: Network) { trySend(Unit) }
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        cm.registerDefaultNetworkCallback(callback)
        try {
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor("multi_sim_data_call_subscription"), false, observer
            )
            trySend(Unit)
            awaitClose()
        } finally {
            cm.unregisterNetworkCallback(callback)
            context.contentResolver.unregisterContentObserver(observer)
        }
    }.conflate()

    private fun read(context: Context, controller: DataUsageController, index: Int, weekly: Boolean): Usage? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = cm.activeNetwork
        val wifi = network?.let { cm.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val suffix: String
        val count: Int
        val bytes: Long
        if (wifi) {
            val info = context.getSystemService(WifiManager::class.java)?.connectionInfo
            val key = info?.networkKey
            val current = controller.getPeriodUsage(DataUsageUtils.getWifiTemplate(key), weekly)
            val allWifi = key == null || current < 0
            bytes = if (key != null && current < 0) {
                controller.getPeriodUsage(DataUsageUtils.getWifiTemplate(null), weekly)
            } else current
            suffix = info?.ssid?.trim('"')?.takeUnless {
                allWifi || it.isBlank() || it == WifiManager.UNKNOWN_SSID
            } ?: context.getString(R.string.usage_wifi_default_suffix)
            count = 1
        } else {
            val subId = SubscriptionManager.getDefaultDataSubscriptionId()
            if (!SubscriptionManager.isValidSubscriptionId(subId)) return null
            val subs = context.getSystemService(SubscriptionManager::class.java)
                ?.activeSubscriptionInfoList.orEmpty().sortedBy { it.subscriptionId != subId }
            if (subs.firstOrNull()?.subscriptionId != subId) return null
            val sub = subs.getOrNull(index - 1) ?: subs.first()
            val template = DataUsageUtils.getMobileTemplate(context, sub.subscriptionId) ?: return null
            bytes = controller.getPeriodUsage(template, weekly)
            if (SubscriptionManager.getDefaultDataSubscriptionId() != subId) return null
            suffix = sub.displayName?.toString()?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.usage_data_default_suffix)
            count = subs.size
        }
        if (bytes < 0 || network != cm.activeNetwork) return null
        val size = Formatter.formatFileSize(context, bytes, Formatter.FLAG_IEC_UNITS)
        val label = context.getString(if (weekly) R.string.usage_data_weekly else R.string.usage_data, size)
        return Usage(if (index == 0) label else "$label ($suffix)", if (index >= count) 0 else index + 1)
    }

    @Composable
    fun Content(modifier: Modifier = Modifier, fallback: @Composable () -> Unit) {
        val context = LocalContext.current
        val haptics = LocalHapticFeedback.current
        var usage by remember(this, context) { mutableStateOf<Usage?>(null) }
        val selection = remember(this, context) { MutableStateFlow(0) }
        LaunchedEffectWithLifecycle(this, context, minActiveState = Lifecycle.State.STARTED) {
            try {
                users.selectedUser.collectLatest { user ->
                    usage = null
                    changes(context, user).collectLatest settings@{
                        usage = null
                        selection.value = 0
                        val resolver = context.contentResolver
                        if (Settings.Secure.getIntForUser(
                                resolver, Settings.Secure.QS_SHOW_DATA_USAGE, 0, user
                            ) != 1) return@settings
                        val weekly = Settings.Secure.getIntForUser(
                            resolver, Settings.Secure.QS_DATA_USAGE_CYCLE_TYPE, 0, user
                        ) == 1
                        val controller = withContext(Dispatchers.IO) { DataUsageController(context) }
                        combine(networks(context), selection) { _, index -> index }
                            .collectLatest { index ->
                                while (true) {
                                    usage = withContext(Dispatchers.IO) {
                                        try {
                                            read(context, controller, index, weekly)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: RuntimeException) {
                                            // Telephony and network statistics can lag during a SIM change.
                                            null
                                        }
                                    }
                                    delay(60_000)
                                }
                            }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                // A missing service must not bring down the shade.
            } finally {
                usage = null
            }
        }
        val current = usage
        if (current == null) {
            fallback()
        } else {
            Text(
                text = current.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                modifier = modifier.padding(start = 8.dp)
                    .combinedClickable(
                        onClick = { selection.value = current.next },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            activityStarter.startActivity(Intent(Settings.ACTION_DATA_USAGE_SETTINGS), true)
                        },
                    )
                    .basicMarquee(iterations = 1, initialDelayMillis = 2000)
                    .minimumInteractiveComponentSize(),
            )
        }
    }
}
