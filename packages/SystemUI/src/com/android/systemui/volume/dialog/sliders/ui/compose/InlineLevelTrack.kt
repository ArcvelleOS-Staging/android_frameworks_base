// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.volume.dialog.sliders.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/** Use a 36dp visual within the 48dp input surface. No synthetic minimum volume. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun InlineLevelTrack(
    slider: SliderState,
    enabled: Boolean,
    icon: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val span = slider.valueRange.endInclusive - slider.valueRange.start
    val level =
        if (span > 0f && slider.value.isFinite()) {
            ((slider.value - slider.valueRange.start) / span).coerceIn(0f, 1f)
        } else 0f
    BoxWithConstraints(
        modifier = Modifier.width(36.dp).fillMaxHeight().clip(CircleShape),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val diameter = minOf(maxHeight, maxWidth)
        // Arc reverses the vertical input axis. Up is louder and the fill grows from the bottom.
        val fill = maxHeight * level
        val rest = maxHeight - fill
        val halfGap = minOf(1.5.dp, fill / 2f, rest / 2f)
        val active = if (enabled) scheme.primary else scheme.onSurface.copy(alpha = 0.12f)
        val inactive = scheme.surfaceContainerHighest
        if (fill > 0.dp) {
            Box(
                Modifier.fillMaxWidth().height(fill - halfGap)
                    .background(active, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
            )
        }
        if (rest > 0.dp) {
            Box(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().height(rest - halfGap)
                    .background(inactive, RoundedCornerShape(bottomStart = 3.dp, bottomEnd = 3.dp))
            )
        }
        // Keep the glyph legible while the level passes through its bounds.
        val onFill = rest <= 0.dp
        val tint = when {
            !enabled -> scheme.onSurface.copy(alpha = 0.38f)
            onFill -> scheme.onPrimary
            else -> scheme.onSurface
        }
        CompositionLocalProvider(LocalContentColor provides tint) {
            Box(
                Modifier.align(Alignment.TopCenter).size(diameter),
                contentAlignment = Alignment.Center,
            ) {
                val plate = if (!onFill && rest - halfGap < diameter) Modifier.background(inactive, CircleShape)
                    else Modifier
                Box(plate.size(minOf(30.dp, diameter)), contentAlignment = Alignment.Center, content = icon)
            }
        }
    }
}
