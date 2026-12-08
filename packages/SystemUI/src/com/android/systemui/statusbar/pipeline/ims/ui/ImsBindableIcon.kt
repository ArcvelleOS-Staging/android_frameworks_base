/* SPDX-License-Identifier: Apache-2.0 */

package com.android.systemui.statusbar.pipeline.ims.ui

import android.animation.ValueAnimator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.common.ui.binder.IconViewBinder
import com.android.systemui.statusbar.pipeline.icons.shared.model.BindableIcon
import com.android.systemui.statusbar.pipeline.icons.shared.model.ModernStatusBarViewCreator
import com.android.systemui.statusbar.pipeline.shared.ui.view.SingleBindableStatusBarIconView
import kotlinx.coroutines.flow.StateFlow

internal class ImsBindableIcon(
    override val slot: String,
    private val icon: StateFlow<Icon.Resource?>,
) : BindableIcon {
    override val shouldBindIcon = true
    override val initializer = ModernStatusBarViewCreator { context ->
        SingleBindableStatusBarIconView.createView(context).also { view ->
            view.initView(slot) {
                SingleBindableStatusBarIconView.withDefaultBinding(
                    view = view,
                    shouldBeVisible = { icon.value != null },
                ) {
                    lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            val image = view.iconView
                            var previous: Icon.Resource? = null
                            try {
                                icon.collect { current ->
                                    image.animate().cancel()
                                    image.alpha = 1f
                                    if (current == null) {
                                        image.setImageDrawable(null)
                                        image.contentDescription = null
                                    } else {
                                        IconViewBinder.bind(current, image)
                                        if (
                                            previous != null &&
                                                previous != current &&
                                                image.isShown &&
                                                ValueAnimator.areAnimatorsEnabled()
                                        ) {
                                            image.alpha = 0f
                                            image.animate().alpha(1f).setDuration(150L).start()
                                        }
                                    }
                                    previous = current
                                }
                            } finally {
                                image.animate().cancel()
                                image.alpha = 1f
                            }
                        }
                    }
                }
            }
        }
    }
}
