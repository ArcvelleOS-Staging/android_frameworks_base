// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.volume.dialog.ui.binder

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import com.android.internal.graphics.ColorUtils
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.systemui.res.R
import com.android.systemui.shared.system.BlurUtils

internal val View.isInlineVolumePanel: Boolean
    get() = rootView.findViewById<View>(R.id.inline_volume_expand) != null

/** Only the surface behind the controls is translucent. Track and icon colors stay opaque. */
internal object VolumeBackdrop {
    // Test the two extremes of the backdrop, without sampling the user's wallpaper.
    private fun tint(surface: Int, foreground: Int): Int {
        var alpha = 176
        while (alpha < 255) {
            val color = ColorUtils.setAlphaComponent(surface, alpha)
            val light = ColorUtils.compositeColors(color, Color.WHITE)
            val dark = ColorUtils.compositeColors(color, Color.BLACK)
            if (ColorUtils.calculateContrast(foreground, light) >= 4.5 &&
                ColorUtils.calculateContrast(foreground, dark) >= 4.5) {
                return color
            }
            alpha += 8
        }
        return surface
    }

    /** Install once per holder, including holders created after the app or page changes. */
    fun install(view: View, supported: Boolean, slider: Boolean = false) {
        val width = if (slider) R.dimen.volume_inline_slider_width else R.dimen.volume_inline_width
        val radius = view.resources.getDimension(width) / 2f
        view.background = GradientDrawable().apply { cornerRadius = radius }
        update(view, supported, slider)
    }

    // Unregister the old blur region before its cell is detached on a page change.
    fun release(view: View) {
        val layers = view.background as? LayerDrawable ?: return
        if (layers.numberOfLayers < 2) return
        (layers.getDrawable(0) as? BackgroundBlurDrawable)?.setBlurRadius(0)
    }

    /** Reuse the ringer binder's existing corner animations and layer ordering. */
    fun update(view: View, supported: Boolean, slider: Boolean = false) {
        val canBlur = supported && view.isHardwareAccelerated &&
            BlurUtils.isVolumeAndPowerBlurEnabled() && BlurUtils.supportsBlursOnWindows()
        // The window may have been created while blur was temporarily unavailable.
        // Create the effect lazily and reuse it across subsequent changes.
        val base = view.background
        if (canBlur && base is GradientDrawable) {
            view.viewRootImpl?.let { root ->
                val effect = root.createBackgroundBlurDrawable()
                effect.setCornerRadius(base.cornerRadius)
                effect.setBlurRadius(0)
                view.background = LayerDrawable(arrayOf<Drawable>(effect, base))
            }
        }
        val layers = view.background as? LayerDrawable
        if (layers != null && layers.numberOfLayers < 2) return
        val blur = layers?.getDrawable(0) as? BackgroundBlurDrawable
        val fill = (layers?.getDrawable(1) ?: view.background) as? GradientDrawable ?: return
        val surface = ColorUtils.setAlphaComponent(
            view.context.getColor(com.android.internal.R.color.materialColorSurface), 255
        )
        // Sliders have an opaque track under every glyph. Only their outer rim
        // can use a lighter tint. Buttons still need contrast against any wallpaper.
        val inlinePanel = view.isInlineVolumePanel
        val color = when {
            !canBlur || blur == null -> surface
            slider -> ColorUtils.setAlphaComponent(surface, if (inlinePanel) 112 else 92)
            else -> tint(
                surface,
                view.context.getColor(com.android.internal.R.color.materialColorPrimary),
            )
        }
        val radius =
            if (inlinePanel) R.dimen.volume_inline_blur else R.dimen.volume_classic_backdrop_blur
        blur?.setBlurRadius(
            if (Color.alpha(color) == 255) 0 else view.resources.getDimensionPixelSize(radius)
        )
        fill.setColor(color)
    }
}
