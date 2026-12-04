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

package com.android.systemui.scene.ui.composable.transitions

import androidx.compose.animation.core.tween
import com.android.compose.animation.scene.Edge
import com.android.compose.animation.scene.TransitionBuilder
import com.android.systemui.notifications.ui.composable.Notifications
import com.android.systemui.notifications.ui.composable.NotificationsShade
import com.android.systemui.qs.ui.composable.QuickSettingsShade

/** The scene engine drives both panels from one swipe and reverses it for the return trip. */
fun TransitionBuilder.notificationsToQuickSettingsShadeTransition() {
    spec = tween(durationMillis = 300)

    translate(NotificationsShade.Elements.Panel, Edge.Start)
    translate(QuickSettingsShade.Elements.Panel, Edge.End)

    // Notification rows live in a separate View. Fade them before QS passes over them.
    fractionRange(end = 0.4f) { fade(Notifications.Elements.StackPlaceholder) }
}
