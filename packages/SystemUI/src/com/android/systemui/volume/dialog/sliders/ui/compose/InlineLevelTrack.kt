// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.volume.dialog.sliders.ui.compose

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.dp
import com.android.systemui.res.R

/** Keep app identities stationary while the fill reflects the current volume. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun InlineLevelTrack(
    slider: SliderState,
    enabled: Boolean,
    pinAppIcon: Boolean = false,
    icon: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val span = slider.valueRange.endInclusive - slider.valueRange.start
    val level =
        if (span > 0f && slider.value.isFinite()) {
            ((slider.value - slider.valueRange.start) / span).coerceIn(0f, 1f)
        } else 0f
    val width = dimensionResource(R.dimen.volume_inline_track_width)
    val inactive =
        if (scheme.surface.luminance() < 0.5f) scheme.surfaceContainer
        else scheme.surfaceContainerHighest
    val active = if (enabled) scheme.primary
        else scheme.onSurface.copy(alpha = 0.12f).compositeOver(inactive)
    BoxWithConstraints(
        modifier = Modifier.width(width).fillMaxHeight().clip(CircleShape).background(inactive),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val diameter = minOf(maxHeight, maxWidth)
        val fill = maxHeight * level
        if (fill > 0.dp) {
            Box(Modifier.fillMaxWidth().height(fill).background(active, CircleShape))
        }

        if (pinAppIcon) {
            // Animate only the backing as the fill reaches the icon. The audio level,
            // hit target and identity of the app stay independent of the animation.
            val contact = animateFloatAsState(
                targetValue = if (fill > 0.dp && maxHeight - fill < diameter) 1f else 0f,
                animationSpec = tween(150),
                label = "appVolumeIconBackdrop",
            )
            CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
                Box(
                    modifier = Modifier.align(Alignment.TopCenter).size(diameter).drawBehind {
                        val radius = (14.dp.toPx() + 3.dp.toPx() * contact.value)
                            .coerceAtMost(size.minDimension / 2f)
                        drawCircle(inactive, radius)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier.size(minOf(28.dp, diameter)),
                        contentAlignment = Alignment.Center,
                        content = icon,
                    )
                }
            }
            return@BoxWithConstraints
        }

        // Never inflate a quiet stream just to fit its icon. Give the glyph a small
        // opaque backing only while the edge of the fill passes underneath it.
        val onFill = fill >= diameter
        val glyph = minOf(28.dp, diameter)
        val tint = when {
            !enabled -> scheme.onSurface.copy(alpha = 0.38f)
            onFill -> scheme.onPrimary
            else -> scheme.onSurface
        }
        CompositionLocalProvider(LocalContentColor provides tint) {
            Box(
                Modifier.align(Alignment.TopCenter)
                    .offset(y = maxHeight - maxOf(fill, diameter))
                    .size(diameter),
                contentAlignment = Alignment.Center,
            ) {
                val plate =
                    if (!onFill && fill > 0.dp) Modifier.background(inactive, CircleShape)
                    else Modifier
                Box(plate.size(glyph), contentAlignment = Alignment.Center, content = icon)
            }
        }
    }
}
