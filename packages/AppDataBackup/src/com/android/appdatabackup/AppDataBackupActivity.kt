/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.android.appdatabackup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import android.app.admin.DevicePolicyManager
import android.os.UserHandle
import android.os.UserManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme

class AppDataBackupActivity : ComponentActivity() {
    private val viewModel: BackupViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (UserHandle.myUserId() != UserHandle.USER_SYSTEM ||
            !getSystemService(UserManager::class.java).isUserUnlocked ||
            getSystemService(DevicePolicyManager::class.java).isDeviceManaged ||
            getSystemService(APP_DATA_BACKUP_SERVICE) == null) {
            finish()
            return
        }
        val restore = intent.getBooleanExtra("open_backups", false)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this)
                else dynamicLightColorScheme(this)
            androidx.compose.material3.MaterialExpressiveTheme(
                colorScheme = colors,
                motionScheme = androidx.compose.material3.MotionScheme.expressive(),
            ) {
                BackupScreen(viewModel, openBackups = restore, onBack = { finish() })
            }
        }
    }
}
