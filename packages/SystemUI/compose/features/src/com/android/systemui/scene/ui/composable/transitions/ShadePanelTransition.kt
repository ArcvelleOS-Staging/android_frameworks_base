/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.scene.ui.composable.transitions

import androidx.compose.animation.core.tween
import com.android.compose.animation.scene.Edge
import com.android.compose.animation.scene.ElementKey
import com.android.compose.animation.scene.TransitionBuilder
import com.android.compose.animation.scene.UserActionDistance
import com.android.compose.animation.scene.reveal.ContainerRevealHaptics
import com.android.compose.animation.scene.reveal.verticalContainerReveal
import com.android.mechanics.behavior.VerticalExpandContainerSpec
import com.android.systemui.scene.shared.model.Scenes
import com.android.systemui.shade.ui.composable.OverlayShade
import com.android.systemui.shade.ui.composable.Shade
import kotlin.time.Duration.Companion.milliseconds

internal fun TransitionBuilder.fadeShadeBackground(shortScrimFade: Boolean) {
    if (shortScrimFade) {
        fractionRange(end = .14f) { fade(Shade.Elements.BackgroundScrim) }
    } else {
        fade(Shade.Elements.BackgroundScrim)
    }
}

internal fun TransitionBuilder.shadePanelTransition(
    panel: ElementKey,
    durationScale: Double,
    motionSpec: VerticalExpandContainerSpec,
    haptics: ContainerRevealHaptics,
    useMechanics: Boolean,
) {
    val dismissing = !motionSpec.isFloating && transition.toContent == Scenes.Gone
    val duration = if (dismissing) DismissDuration else RevealDuration
    spec = tween(durationMillis = (duration * durationScale).inWholeMilliseconds.toInt())

    if (dismissing) {
        // Move the entire sheet. Shrinking its bounds clips stationary rows and the clock.
        // Keep the same drag distance as the reveal, even for panels shorter than the screen.
        distance = UserActionDistance { fromContent, _, _ ->
            panel.targetSize(fromContent)?.height?.toFloat() ?: 0f
        }
        translate(panel, Edge.Top)
        fade(OverlayShade.Elements.Scrim)
    } else {
        verticalContainerReveal(panel, motionSpec, haptics, useMechanics)
        fractionRange(end = .5f) { fade(OverlayShade.Elements.Scrim) }
    }
}

private val RevealDuration = 300.milliseconds
private val DismissDuration = 500.milliseconds
