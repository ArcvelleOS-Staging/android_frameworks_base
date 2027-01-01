/*
 * SPDX-FileCopyrightText: 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.panels.ui.compose.infinitegrid

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.settingslib.volume.shared.model.AudioStream
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.AudioStreamSliderViewModel
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.SliderState
import java.text.NumberFormat
import kotlin.math.roundToInt

@Composable
internal fun rememberTileMediaSlider(
    factory: AudioStreamSliderViewModel.Factory,
    userId: Int,
): AudioStreamSliderViewModel =
    key(factory, userId) {
        val scope = rememberCoroutineScope()
        remember(scope) {
            factory.create(
                AudioStreamSliderViewModel.FactoryAudioStreamWrapper(
                    AudioStream(AudioManager.STREAM_MUSIC)
                ),
                scope,
            )
        }
    }

internal const val MediaTileScale = 0.94f
internal val MediaTileInset = 19.dp

/** The normal tile owns tap and long press. Take over only after horizontal drag slop. */
@Composable
internal fun TileMediaVolume(
    media: AudioStreamSliderViewModel,
    level: SliderState,
    iconProvider: Context.() -> Icon,
    active: TileColors,
    inactive: TileColors,
    modifier: Modifier = Modifier,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val range = level.valueRange
    val span = range.endInclusive - range.start
    key(media, range, rtl) {
        val interactions = remember { MutableInteractionSource() }
        val dragging by interactions.collectIsDraggedAsState()
        var width by remember { mutableIntStateOf(0) }
        var pointer by remember { mutableFloatStateOf(0f) }
        val value = level.value.coerceIn(range)
        val fraction = (value - range.start) / span

        fun request(target: Float): Boolean {
            if (!target.isFinite()) return false
            val step = target.coerceIn(range).roundToInt().toFloat()
            media.onValueChanged(level, step)
            return true
        }

        val drag = rememberDraggableState { delta ->
            if (width > 0) {
                pointer = (pointer + delta).coerceIn(0f, width.toFloat())
                // Invert the centered drawing transform. Both outer margins reach the end stops.
                val position = ((pointer / width - 0.5f) / MediaTileScale + 0.5f).coerceIn(0f, 1f)
                val logical = if (rtl) 1f - position else position
                request(range.start + span * logical)
            }
        }
        Box(
            modifier =
                modifier
                    .fillMaxSize()
                    .onSizeChanged { width = it.width }
                    .semantics {
                        contentDescription = level.a11yContentDescription
                        progressBarRangeInfo =
                            ProgressBarRangeInfo(value, range, (span.roundToInt() - 1).coerceAtLeast(0))
                        setProgress { target ->
                            request(target).also { if (it) media.onValueChangeFinished() }
                        }
                    }
                    .draggable(
                        state = drag,
                        orientation = Orientation.Horizontal,
                        interactionSource = interactions,
                        onDragStarted = { pointer = it.x },
                        onDragStopped = { media.onValueChangeFinished() },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            // The parent clips the fill to the same shape as the tile background.
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .drawBehind {
                            val painted = size.width * fraction
                            drawRect(
                                color = active.background,
                                topLeft = Offset(if (rtl) size.width - painted else 0f, 0f),
                                size = Size(painted, size.height),
                            )
                        }
                        .padding(horizontal = MediaTileInset),
                contentAlignment = Alignment.CenterStart,
            ) {
                // Tint just the part over the fill instead of moving the icon at half volume.
                Box(
                    Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val filled =
                                (width * fraction - MediaTileInset.roundToPx()).coerceIn(0f, size.width)
                            if (filled > 0f) {
                                drawRect(
                                    color = active.icon,
                                    topLeft = Offset(if (rtl) size.width - filled else 0f, 0f),
                                    size = Size(filled, size.height),
                                    blendMode = BlendMode.SrcIn,
                                )
                            }
                        }
                ) {
                    if (dragging) {
                        val locale = LocalConfiguration.current.locales[0]
                        val formatter = remember(locale) { NumberFormat.getPercentInstance(locale) }
                        BasicText(
                            text = formatter.format(fraction.toDouble()),
                            style = MaterialTheme.typography.labelLarge.merge(color = inactive.icon),
                            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 15.sp),
                            maxLines = 1,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    } else {
                        SmallTileContent(iconProvider = iconProvider, color = inactive.icon)
                    }
                }
            }
        }
    }
}
