/*
 * Copyright (C) 2025 The Android Open Source Project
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

package com.android.systemui.qs.ui.composable

import android.content.Context
import android.database.ContentObserver
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import com.android.compose.lifecycle.LaunchedEffectWithLifecycle
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalCircularQsTileSize
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalUseCircularQsTileShapes
import com.android.systemui.shade.ui.viewmodel.ShadeHeaderViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal data class SceneQsOptions(
    val brightness: Int = 1,
    val atBottom: Boolean = false,
    val rounded: Boolean = false,
    val showAuto: Boolean = true,
    val circular: Boolean = false,
    val tileSize: Int = 72,
)

private fun optionsForUser(context: Context, user: Int) = callbackFlow<Unit> {
    val resolver = context.contentResolver
    val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            trySend(Unit)
        }
    }
    try {
        listOf(
            Settings.System.QS_SHOW_BRIGHTNESS,
            Settings.System.QS_BRIGHTNESS_POSITION_BOTTOM,
            Settings.System.QS_BRIGHTNESS_SLIDER_ROUND,
            Settings.System.QS_TILES_CIRCULAR,
            Settings.System.QS_TILES_CIRCULAR_SIZE,
        ).forEach {
            resolver.registerContentObserver(Settings.System.getUriFor(it), false, observer, user)
        }
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.QS_SHOW_AUTO_BRIGHTNESS),
            false, observer, user,
        )
        trySend(Unit)
        awaitClose()
    } finally {
        resolver.unregisterContentObserver(observer)
    }
}.conflate().map {
    // Read on the IO dispatcher, never synchronously in a binder callback.
    val resolver = context.contentResolver
    fun system(key: String, fallback: Int = 0) =
        Settings.System.getIntForUser(resolver, key, fallback, user)
    SceneQsOptions(
        brightness = system(Settings.System.QS_SHOW_BRIGHTNESS, 1).coerceIn(0, 2),
        atBottom = system(Settings.System.QS_BRIGHTNESS_POSITION_BOTTOM) != 0,
        rounded = system(Settings.System.QS_BRIGHTNESS_SLIDER_ROUND) != 0,
        showAuto = Settings.Secure.getIntForUser(
            resolver, Settings.Secure.QS_SHOW_AUTO_BRIGHTNESS, 1, user
        ) != 0,
        circular = system(Settings.System.QS_TILES_CIRCULAR) != 0,
        tileSize = system(Settings.System.QS_TILES_CIRCULAR_SIZE, 72).coerceIn(72, 80),
    )
}.catch { error ->
    if (error !is SecurityException) throw error
    emit(SceneQsOptions())
}.flowOn(Dispatchers.IO)

@Composable
internal fun rememberSceneQsOptions(header: ShadeHeaderViewModel): SceneQsOptions {
    val context = LocalContext.current
    var options by remember(header, context) { mutableStateOf(SceneQsOptions()) }
    LaunchedEffectWithLifecycle(header, context, minActiveState = Lifecycle.State.STARTED) {
        header.selectedUserInteractor.selectedUser.collectLatest { user ->
            options = SceneQsOptions()
            optionsForUser(context, user).collectLatest { options = it }
        }
    }
    return options
}

@Composable
internal fun SceneTileOptions(options: SceneQsOptions, content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalUseCircularQsTileShapes provides options.circular,
        LocalCircularQsTileSize provides options.tileSize,
        content = content,
    )
}
