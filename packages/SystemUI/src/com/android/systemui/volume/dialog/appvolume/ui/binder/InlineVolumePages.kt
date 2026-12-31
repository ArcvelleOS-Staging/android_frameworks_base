// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.volume.dialog.appvolume.ui.binder

internal object InlineVolumePages {
    data class Page<T>(val items: List<T>, val index: Int, val count: Int)

    fun slots(available: Int, reserve: Int, pitch: Int): Int =
        ((available - reserve).coerceAtLeast(0) / pitch.coerceAtLeast(1)).coerceIn(1, 3)

    fun <T> select(items: List<T>, slots: Int, requested: Int): Page<T> {
        val size = slots.coerceIn(1, 3)
        val count = ((items.size + size - 1) / size).coerceAtLeast(1)
        val index = requested.coerceIn(0, count - 1)
        return Page(items.drop(index * size).take(size), index, count)
    }
}
