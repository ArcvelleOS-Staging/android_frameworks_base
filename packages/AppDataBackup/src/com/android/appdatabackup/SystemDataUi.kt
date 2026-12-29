/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.android.appdatabackup

import android.app.appbackup.AppDataBackupRestoreManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal val systemDataTypes = listOf(
    AppDataBackupRestoreManager.DATA_TYPE_CALL_LOGS,
    AppDataBackupRestoreManager.DATA_TYPE_MESSAGES,
    AppDataBackupRestoreManager.DATA_TYPE_WIFI,
)

internal fun systemDataLabel(type: Int): Int = when (type) {
    AppDataBackupRestoreManager.DATA_TYPE_CALL_LOGS -> R.string.system_calls
    AppDataBackupRestoreManager.DATA_TYPE_MESSAGES -> R.string.system_messages
    else -> R.string.system_wifi
}

internal fun systemDataHelp(type: Int): Int = when (type) {
    AppDataBackupRestoreManager.DATA_TYPE_CALL_LOGS -> R.string.system_calls_help
    AppDataBackupRestoreManager.DATA_TYPE_MESSAGES -> R.string.system_messages_help
    else -> R.string.system_wifi_help
}

internal fun systemDataIcon(type: Int) = when (type) {
    AppDataBackupRestoreManager.DATA_TYPE_CALL_LOGS -> Icons.Rounded.Call
    AppDataBackupRestoreManager.DATA_TYPE_MESSAGES -> Icons.AutoMirrored.Rounded.Message
    else -> Icons.Rounded.Wifi
}

@Composable
internal fun SystemDataCards(enabled: Boolean, onBackup: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 18.dp), Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.system_data),
            style = MaterialTheme.typography.titleMediumEmphasized)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 300.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    systemDataTypes.forEach { type ->
                        SystemAction(type, enabled, true, Modifier.fillMaxWidth(), onBackup)
                    }
                }
            } else {
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    systemDataTypes.forEach { type ->
                        SystemAction(type, enabled, false, Modifier.weight(1f).fillMaxHeight(), onBackup)
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemAction(type: Int, enabled: Boolean, compact: Boolean,
        modifier: Modifier, onBackup: (Int) -> Unit) {
    val label = stringResource(systemDataLabel(type))
    val colors = MaterialTheme.colorScheme
    Surface(onClick = { onBackup(type) }, enabled = enabled, modifier = modifier,
        shape = RoundedCornerShape(if (compact) 18.dp else 24.dp),
        color = colors.surfaceContainerHigh, contentColor = colors.onSurface) {
        if (compact) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(systemDataIcon(type), null, tint = colors.primary)
                Text(label, style = MaterialTheme.typography.titleMedium)
            }
        } else {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BackupEmblem(systemDataIcon(type), Modifier.size(42.dp),
                    colors.tertiaryContainer, colors.onTertiaryContainer)
                Text(label, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLargeEmphasized)
            }
        }
    }
}
