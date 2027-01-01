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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalCircularQsTileSize
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalQsAlternateColor
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalQsIconShape
import com.android.systemui.qs.panels.ui.compose.infinitegrid.LocalUseCircularQsTileShapes
import com.android.systemui.qs.panels.ui.compose.infinitegrid.QS_USE_SYSTEM_ICON_SHAPE
import com.android.systemui.qs.panels.ui.compose.infinitegrid.rememberQsIconShape
import com.android.systemui.shade.ui.viewmodel.ShadeHeaderViewModel
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// The old fade preference must not opt users into motion on upgrade.
private const val QS_PANEL_BOUNCE = "qs_panel_bounce"
private const val QS_COMPACT_PREVIEW = "qs_four_tiles_first"

internal data class SceneQsOptions(
    val userId: Int = -1,
    val compactPreview: Boolean = false,
    val brightness: Int = 1,
    val atBottom: Boolean = false,
    val rounded: Boolean = false,
    val showAuto: Boolean = true,
    val circular: Boolean = false,
    val tileSize: Int = 72,
    val singleTone: Boolean = false,
    val alternateColor: Boolean = false,
    val useSystemIconShape: Boolean = false,
    val panelBounce: Boolean = false,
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
            Settings.System.SINGLE_QS_TONE_ENABLED,
            Settings.System.QS_TILE_ALTERNATE_COLOR,
            QS_USE_SYSTEM_ICON_SHAPE,
            QS_PANEL_BOUNCE,
            QS_COMPACT_PREVIEW,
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
        singleTone = system(Settings.System.SINGLE_QS_TONE_ENABLED) == 1,
        alternateColor = system(Settings.System.QS_TILE_ALTERNATE_COLOR) == 1,
        useSystemIconShape = system(QS_USE_SYSTEM_ICON_SHAPE) == 1,
        userId = user,
        compactPreview = system(QS_COMPACT_PREVIEW, 0) == 1,
        panelBounce = system(QS_PANEL_BOUNCE) == 1,
    )
}.catch { error ->
    if (error !is SecurityException) throw error
    emit(SceneQsOptions())
}

// The overlay is disposed on every close. Keep the last snapshot for the next opening,
// and share one set of observers across the shade, editor and overlapping transitions.
@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class SceneQsPreferences
@Inject
constructor(
    context: Context,
    @Application scope: CoroutineScope,
    @Background dispatcher: CoroutineDispatcher,
    users: SelectedUserInteractor,
) {
    internal val options: StateFlow<SceneQsOptions> =
        users.selectedUser
            .flatMapLatest { user -> optionsForUser(context, user) }
            .flowOn(dispatcher)
            .stateIn(scope, SharingStarted.Eagerly, SceneQsOptions())

    val isPanelBounceEnabled: Boolean
        get() = options.value.panelBounce
}

internal val LocalSceneQsOptions = compositionLocalOf { SceneQsOptions() }

@Composable
internal fun SceneTileOptions(header: ShadeHeaderViewModel, content: @Composable () -> Unit) {
    val options by header.sceneQsPreferences.options.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalSceneQsOptions provides options,
        LocalUseCircularQsTileShapes provides options.circular,
        LocalCircularQsTileSize provides options.tileSize,
        LocalQsAlternateColor provides options.alternateColor,
        LocalQsIconShape provides rememberQsIconShape(options.useSystemIconShape),
        content = content,
    )
}
