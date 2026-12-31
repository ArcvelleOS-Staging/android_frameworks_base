/*
 * SPDX-FileCopyrightText: 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.navigationbar.gestural

import androidx.annotation.VisibleForTesting
import kotlin.math.max
import kotlin.math.min

/** Per-panel distance gate. Distances are measured inward from the original touch. */
@VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
class EdgeLongSwipe {
    private var threshold = 0f
    private var slop = 0f
    private var armed = false

    val enabled: Boolean
        get() = threshold > 0f

    fun start(allowed: Boolean, width: Int, density: Float, backThreshold: Float) {
        cancel()
        if (!allowed || width <= 0 || density <= 0f) return
        // Keep the target reachable on a phone without making it span half a tablet.
        threshold = max(backThreshold * 1.5f, min(width * 0.46f, 180f * density))
        slop = min(threshold * 0.1f, 14f * density)
    }

    fun update(active: Boolean, inward: Float, vertical: Float): Boolean {
        val distance = if (armed) threshold - slop else threshold
        armed = enabled && active && inward >= distance && inward > vertical
        return armed
    }

    fun release(inward: Float, vertical: Float): Boolean {
        // A fast fling with no threshold feedback must remain an ordinary Back gesture.
        val run = armed && inward >= threshold - slop && inward > vertical
        cancel()
        return run
    }

    fun cancel() {
        armed = false
        threshold = 0f
    }
}
