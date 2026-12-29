/*
 * SPDX-FileCopyrightText: 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.navigationbar.gestural

import org.junit.Test

class EdgeLongSwipeTest {
    @Test
    fun onlyDeliberateSwipesRunOnce() {
        val swipe = EdgeLongSwipe()
        for ((width, density) in listOf(720 to 2f, 1080 to 3f, 1440 to 4f, 2560 to 2f)) {
            val distance = minOf(width * 0.46f, 180f * density)
            for (direction in listOf(-1f, 1f)) {
                val dx = direction * distance
                swipe.start(true, width, density, density * 60f)
                check(!swipe.update(true, -direction * dx, 0f))
                check(!swipe.update(false, distance, 0f))
                check(!swipe.update(true, distance - 1f, 0f))
                check(swipe.update(true, direction * dx, 0f))
                check(swipe.update(true, distance - density, 0f))
                check(swipe.release(distance - density, 0f))
                check(!swipe.release(distance, 0f))
            }
        }
    }

    @Test
    fun disallowedOrInterruptedSwipesDoNotFire() {
        val swipe = EdgeLongSwipe()
        for (i in 0..7) {
            swipe.start(i != 0, 1080, 3f, 160f)
            if (i != 1) check(swipe.update(true, 600f, 0f) == (i != 0))
            when (i) {
                2 -> swipe.cancel()
                3 -> check(!swipe.update(false, 600f, 0f))
                4 -> check(!swipe.update(true, 280f, 0f))
                5 -> check(!swipe.update(true, 610f, 640f))
            }
            check(!swipe.release(if (i == 6) 10f else 600f, if (i == 7) 720f else 0f))
        }
    }
}
