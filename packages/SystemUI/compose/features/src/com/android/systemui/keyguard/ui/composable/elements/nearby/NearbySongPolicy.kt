/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.keyguard.ui.composable.elements.nearby

/** Keep screen-off checks bounded even in a quiet room. */
internal object NearbySongPolicy {
    enum class Mode { DISABLED, LOCKED, SCREEN_OFF }

    fun mode(
        screenOffAllowed: Boolean,
        canDisplay: Boolean,
        lockVisible: Boolean,
        interactive: Boolean,
        playback: Boolean,
    ): Mode = when {
        !canDisplay || !lockVisible || playback -> Mode.DISABLED
        interactive -> Mode.LOCKED
        screenOffAllowed -> Mode.SCREEN_OFF
        else -> Mode.DISABLED
    }

    fun nextDelayMs(screenOff: Boolean, misses: Int): Long? = when {
        !screenOff -> 60_000L
        misses <= 2 -> 90_000L
        misses <= 4 -> 180_000L
        misses <= 6 -> 300_000L
        else -> null
    }
}
