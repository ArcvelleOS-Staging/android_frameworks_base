/*
 * SPDX-FileCopyrightText: 2026 Paranoid Android
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.panels.ui.compose.infinitegrid

import android.graphics.Matrix
import android.graphics.Path
import android.util.PathParser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

internal const val QS_USE_SYSTEM_ICON_SHAPE = "qs_use_system_icon_shape"
internal val LocalQsIconShape = compositionLocalOf<Shape?> { null }

/** Parse the 100 x 100 adaptive icon mask once per panel and overlay change. */
@Composable
internal fun rememberQsIconShape(enabled: Boolean): Shape? {
    if (!enabled) return null
    val data = stringResource(com.android.internal.R.string.config_icon_mask)
    return remember(data) {
        try {
            PathParser.createPathFromPathData(data)?.takeUnless { it.isEmpty }?.let(::QsIconShape)
        } catch (_: RuntimeException) {
            null
        }
    }
}

private class QsIconShape(private val mask: Path) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val scale = Matrix().apply { setScale(size.width / 100f, size.height / 100f) }
        val scaled = Path()
        mask.transform(scale, scaled)
        return Outline.Generic(scaled.asComposePath())
    }
}
