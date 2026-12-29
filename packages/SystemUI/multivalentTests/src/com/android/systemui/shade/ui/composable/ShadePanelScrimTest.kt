/*
 * Copyright (C) 2026 The ArcvelleOS Project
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

package com.android.systemui.shade.ui.composable

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import com.android.compose.animation.scene.HoistedSceneTransitionLayoutState
import com.android.compose.animation.scene.SceneKey
import com.android.compose.animation.scene.SceneTransitionLayout
import com.android.compose.animation.scene.transitions
import com.android.systemui.SysuiTestCase
import com.android.systemui.scene.shared.model.Scenes
import com.android.systemui.scene.ui.composable.transitions.goneToQuickSettingsTransition
import com.android.systemui.scene.ui.composable.transitions.goneToSingleShadeTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@SmallTest
@RunWith(AndroidJUnit4::class)
class ShadePanelScrimTest : SysuiTestCase() {
    @get:Rule val rule = createComposeRule()

    @Test
    fun collapsedShade_noBlur_keepsBackgroundAtStartOfDismissal() {
        checkDismissal(Scenes.Shade)
    }

    @Test
    fun expandedQs_noBlur_keepsBackgroundAtStartOfDismissal() {
        checkDismissal(Scenes.QuickSettings)
    }

    private fun checkDismissal(start: SceneKey) {
        val state = HoistedSceneTransitionLayoutState(initialScene = start)
        val specs =
            transitions {
                from(start, to = Scenes.Gone) {
                    reversed {
                        if (start == Scenes.Shade) {
                            goneToSingleShadeTransition(
                                singleShadeMarginHorizontalPx = 0f,
                                shortScrimFade = true,
                            )
                        } else {
                            goneToQuickSettingsTransition(shortScrimFade = true)
                        }
                    }
                }
            }

        lateinit var backgroundAlpha: () -> Float?
        rule.setContent {
            SceneTransitionLayout(state, transitions = specs) {
                scene(Scenes.Gone) {}
                scene(start) {
                    ShadePanelScrim(isTransparencyEnabled = false)
                    SideEffect { backgroundAlpha = { Shade.Elements.BackgroundScrim.currentAlpha() } }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { checkNotNull(state.uiBoundState).setTargetScene(Scenes.Gone) }
        repeat(3) {
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle {
                assertTrue(state.isTransitioning(from = start, to = Scenes.Gone))
                assertEquals(1f, checkNotNull(backgroundAlpha()), 0.001f)
            }
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.runOnIdle {
            assertTrue(state.isIdle())
            assertEquals(Scenes.Gone, state.currentScene)
        }
    }
}
