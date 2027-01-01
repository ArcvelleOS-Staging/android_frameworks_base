package com.android.systemui.volume.dialog.appvolume.ui.binder

import android.media.AudioManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.isVisible
import com.android.compose.theme.PlatformTheme
import com.android.systemui.res.R
import com.android.systemui.statusbar.policy.DeviceProvisionedController
import com.android.systemui.volume.Events
import com.android.systemui.volume.VolumeDialogControllerImpl
import com.android.systemui.volume.dialog.appvolume.domain.AppVolumeModel
import com.android.systemui.volume.dialog.appvolume.ui.viewmodel.VolumeDialogAppVolumeButtonViewModel
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogCallbacksInteractor
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogStateInteractor
import com.android.systemui.volume.dialog.domain.model.VolumeDialogEventModel
import com.android.systemui.volume.dialog.shared.model.VolumeDialogStateModel
import com.android.systemui.volume.dialog.sliders.dagger.VolumeDialogSliderComponent
import com.android.systemui.volume.dialog.sliders.domain.model.VolumeDialogSliderType
import com.android.systemui.volume.dialog.sliders.ui.VolumeSliderDimensions
import com.android.systemui.volume.dialog.sliders.ui.compose.InlineLevelTrack
import com.android.systemui.volume.dialog.sliders.ui.compose.SliderTrack
import com.android.systemui.volume.dialog.ui.binder.ViewBinder
import com.android.systemui.volume.dialog.ui.binder.VolumeBackdrop
import com.android.systemui.volume.dialog.ui.viewmodel.VolumeDialogViewModel
import com.android.systemui.volume.ui.compose.slider.AccessibilityParams
import com.android.systemui.volume.ui.compose.slider.Haptics
import com.android.systemui.volume.ui.compose.slider.Slider
import com.android.systemui.volume.ui.compose.slider.SliderIcon
import com.android.systemui.window.domain.interactor.WindowRootViewBlurInteractor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

private const val APP_ICON_SIZE_DP = 26f
private const val APP_ICON_BITMAP_PX = 64

/** Each shortcut owns its page. Tapping the selected shortcut returns to the main slider. */
internal class InlineVolumeControls(
    view: View,
    private val model: VolumeDialogAppVolumeButtonViewModel,
    private val provisioned: DeviceProvisionedController,
) {
    val actions = view.requireViewById<View>(R.id.inline_volume_actions)
    val nextApps = view.requireViewById<Button>(R.id.inline_volume_page)
    val nextStreams = view.requireViewById<Button>(R.id.inline_volume_more_streams)
    val appRow = view.requireViewById<View>(R.id.inline_volume_app_row)
    val pageSurface = view.requireViewById<View>(R.id.inline_volume_page_surface)
    val appSurface = view.requireViewById<View>(R.id.inline_volume_app_surface)
    val stack = view.requireViewById<LinearLayout>(R.id.inline_volume_stack)
    val arrow = view.requireViewById<View>(R.id.inline_volume_arrow_surface)
    val expand = view.requireViewById<ImageButton>(R.id.inline_volume_expand)
    val appButton = view.requireViewById<ImageButton>(R.id.app_volume_icon)
    private var systemOpen = false
    val expanded: Boolean
        get() = systemOpen || showingApps
    var showingApps = false
        private set

    /** Align the actions with the arrow. Use one row when insets leave too little height. */
    fun fit(availableBelowSlider: Int) {
        val res = stack.resources
        val gap = res.getDimensionPixelSize(R.dimen.volume_inline_gap)
        val needed = 2 * res.getDimensionPixelSize(R.dimen.volume_inline_width) + gap +
            res.getDimensionPixelSize(R.dimen.volume_inline_separation)
        val vertical = availableBelowSlider >= needed
        val direction = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (stack.orientation == direction) return
        stack.orientation = direction
        val lp = appRow.layoutParams as LinearLayout.LayoutParams
        lp.marginEnd = if (vertical) 0 else gap
        lp.bottomMargin = if (vertical) gap else 0
        appRow.layoutParams = lp
    }

    fun bind(onNavigate: () -> Unit) {
        expand.setOnClickListener {
            if (model.isDismissing) return@setOnClickListener
            systemOpen = !systemOpen
            if (systemOpen && provisioned.isCurrentUserSetup()) {
                model.showSystemStreams()
            }
            onNavigate()
        }
        appButton.setOnClickListener {
            if (model.isDismissing || !appRow.isVisible || !provisioned.isCurrentUserSetup()) {
                return@setOnClickListener
            }
            // The interactor rechecks playback, the current user and keyguard on entry.
            // A stale tap or the last player going away must never open the system mixer.
            systemOpen = false
            model.onButtonClicked()
            onNavigate()
        }
    }

    /** The fraction belongs only to the app switch, never to Settings or a single page. */
    fun renderPage(index: Int, total: Int) {
        val overflow = expanded && total > 1
        pageSurface.isVisible = overflow && showingApps
        nextApps.isVisible = pageSurface.isVisible
        nextStreams.isVisible = overflow && !showingApps
        if (!nextApps.isVisible && nextApps.text.isNotEmpty()) {
            nextApps.text = null
            nextApps.contentDescription = null
        }
        if (!overflow) return
        val target = if (showingApps) nextApps else nextStreams
        val context = target.context
        if (showingApps) {
            val label = context.getString(R.string.volume_inline_position, index + 1, total)
            if (target.text.toString() != label) target.text = label
        }
        val description = context.getString(R.string.volume_inline_page, index + 1, total)
        if (target.contentDescription != description) target.contentDescription = description
    }

    fun render(hasApps: Boolean) {
        val available = hasApps && provisioned.isCurrentUserSetup()
        appRow.visibility = when {
            available -> View.VISIBLE
            // Keep the arrow in place while the window exits. Hide the shortcut immediately.
            model.isDismissing && appRow.visibility != View.GONE -> View.INVISIBLE
            else -> View.GONE
        }
        val open = !systemOpen && available && model.isExpanded.value
        if (actions.isVisible != systemOpen || showingApps != open) {
            actions.isVisible = systemOpen
            expand.contentDescription = expand.context.getString(
                when {
                    systemOpen -> R.string.volume_inline_less
                    open -> R.string.volume_inline_streams
                    else -> R.string.volume_inline_more
                }
            )
            expand.setImageResource(
                if (systemOpen) R.drawable.volume_inline_collapse else R.drawable.volume_inline_chevron
            )
        }
        if (showingApps != open) {
            showingApps = open
            appButton.contentDescription = appButton.context.getString(
                if (open) R.string.volume_inline_less else R.string.volume_inline_apps
            )
            appButton.isSelected = open
        }
    }
}

/** The main slider keeps its identity while the side slots page through streams or apps. */
@VolumeDialogScope
class VolumeDialogAppVolumeButtonViewBinder
@Inject
constructor(
    private val viewModel: VolumeDialogAppVolumeButtonViewModel,
    private val dialogViewModel: VolumeDialogViewModel,
    private val states: VolumeDialogStateInteractor,
    private val callbacks: VolumeDialogCallbacksInteractor,
    private val factory: VolumeDialogSliderComponent.Factory,
    private val provisioned: DeviceProvisionedController,
    private val blurInteractor: WindowRootViewBlurInteractor,
) : ViewBinder {
    private sealed interface Item {
        data class Stream(val type: VolumeDialogSliderType) : Item
        data class App(val pkg: String) : Item
    }

    private fun type(id: Int): VolumeDialogSliderType =
        when {
            id == VolumeDialogControllerImpl.DYNAMIC_STREAM_BROADCAST ->
                VolumeDialogSliderType.AudioSharingStream(id)
            id >= VolumeDialogControllerImpl.DYNAMIC_STREAM_REMOTE_START_INDEX ->
                VolumeDialogSliderType.RemoteMediaStream(id)
            else -> VolumeDialogSliderType.Stream(id)
        }

    internal fun CoroutineScope.bindClassic(view: View) {
        val button = view.requireViewById<ImageButton>(R.id.app_volume_icon)
        val scroll = view.requireViewById<View>(R.id.volume_classic_app_scroll)
        val row = view.requireViewById<LinearLayout>(R.id.volume_classic_app_sliders)
        val inflater = LayoutInflater.from(view.context)
        val models = linkedMapOf<String, MutableState<AppVolumeModel>>()
        val blur = blurInteractor.isBlurCurrentlySupported
        launch { dialogViewModel.addTouchableBounds(button, scroll) }
        button.setOnClickListener {
            if (viewModel.isDismissing || !provisioned.isCurrentUserSetup()) {
                return@setOnClickListener
            }
            viewModel.onUserInteraction()
            viewModel.onButtonClicked()
        }
        launch {
            blur.collect { supported ->
                for (i in 0 until row.childCount) {
                    VolumeBackdrop.update(row.getChildAt(i), supported, slider = true)
                }
            }
        }
        launch {
            combine(viewModel.activeAppVolumes, viewModel.isExpanded) { apps, expanded ->
                apps to expanded
            }.collect { (apps, expanded) ->
                button.isVisible = apps.isNotEmpty() && provisioned.isCurrentUserSetup()
                val visible = expanded && button.isVisible
                button.isSelected = visible
                button.contentDescription = view.context.getString(
                    if (visible) R.string.volume_inline_less else R.string.volume_inline_apps
                )
                val shown = if (visible) apps else emptyList()
                // Existing packages stay ordered by the interactor. Append only new players.
                val packages = shown.map { it.packageName }.toSet()
                val previous = models.keys.toList()
                for (i in previous.indices.reversed()) {
                    if (previous[i] !in packages) {
                        row.removeViewAt(i)
                        models.remove(previous[i])
                    }
                }
                shown.forEach { app ->
                    val pkg = app.packageName
                    val current = models[pkg]
                    if (current != null) {
                        current.value = app
                    } else {
                        val model = mutableStateOf(app)
                        models[pkg] = model
                        val cell = inflater.inflate(R.layout.volume_dialog_slider_floating, row, false)
                        cell.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
                        row.addView(cell)
                        VolumeBackdrop.update(cell, blur.value, slider = true)
                        cell.requireViewById<ComposeView>(R.id.volume_dialog_slider).setContent {
                            PlatformTheme {
                                AppVolumeSlider(
                                    app = model.value,
                                    onVolumeChanged = { viewModel.setAppVolume(pkg, it) },
                                    onInteraction = viewModel::onUserInteraction,
                                    classic = true,
                                )
                            }
                        }
                    }
                }
                scroll.isVisible = visible
            }
        }
    }

    override fun CoroutineScope.bind(view: View) {
        val host = view as ConstraintLayout
        val context = view.context
        val res = view.resources
        val main = view.requireViewById<View>(R.id.volume_dialog_main_slider_container)
        val row = view.requireViewById<LinearLayout>(R.id.volume_dialog_floating_sliders_container)
        val top = view.requireViewById<View>(R.id.volume_dialog_top_section_container)
        val bottom = view.requireViewById<View>(R.id.volume_dialog_bottom_section_container)
        val shell = view.requireViewById<View>(R.id.volume_dialog_background)
        val controls = InlineVolumeControls(view, viewModel, provisioned)
        val width = res.getDimensionPixelSize(R.dimen.volume_inline_slider_width)
        val gap = res.getDimensionPixelSize(R.dimen.volume_inline_gap)
        val inset = res.getDimensionPixelSize(R.dimen.volume_inline_track_inset)
        val reserve = width +
            2 * res.getDimensionPixelSize(R.dimen.volume_dialog_window_margin)
        fun slotCount(): Int {
            val available = res.displayMetrics.widthPixels - host.paddingLeft - host.paddingRight
            return InlineVolumePages.slots(available, reserve, width + gap)
        }
        var count = slotCount()
        val normalViews = arrayOf(main, shell, top, bottom)
        val blur = blurInteractor.isBlurCurrentlySupported
        val surfaces = listOf(
            controls.actions, controls.appSurface, controls.pageSurface, controls.arrow
        )
        surfaces.forEach { VolumeBackdrop.install(it, blur.value) }
        launch {
            blur.collect { supported ->
                surfaces.forEach { VolumeBackdrop.update(it, supported) }
                for (i in 0 until row.childCount) {
                    VolumeBackdrop.update(row.getChildAt(i), supported, slider = true)
                }
            }
        }
        launch {
            dialogViewModel.addTouchableBounds(
                main, row, controls.expand, controls.nextApps, controls.nextStreams, controls.appButton
            )
        }

        var state = VolumeDialogStateModel()
        var apps = emptyList<AppVolumeModel>()
        var page = 0
        var pages = 1
        var primary: Int? = null
        var pinned: List<Int> = emptyList()
        val components = mutableMapOf<Int, VolumeDialogSliderComponent>()
        var mainJob: Job? = null
        val sideJobs = mutableListOf<Job>()
        val appModels = mutableMapOf<String, MutableState<AppVolumeModel>>()
        var bound: List<Item> = emptyList()
        var mainBound: Int? = null

        fun attach(id: Int, holder: View, moving: Array<View>): Job {
            val component = components.getOrPut(id) { factory.create(type(id)) }
            component.sliderViewBinder().bind(holder, useInlineTrack = true)
            return launch {
                with(component.overscrollViewBinder()) { bind(holder, moving) }
                component.sliderViewModel().observeInlineVolumeGrace()
            }
        }

        fun useSlots(items: List<Item>) {
            if (items != bound) {
                sideJobs.forEach { it.cancel() }
                sideJobs.clear()
                appModels.clear()
                row.animate().cancel()
                row.translationX = 0f
                for (i in 0 until row.childCount) {
                    VolumeBackdrop.release(row.getChildAt(i))
                }
                row.removeAllViews()
                bound = items
                items.forEachIndexed { index, item ->
                    val cell = FrameLayout(context).apply {
                        setPadding(0, inset, 0, inset)
                    }
                    val params = LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT)
                    if (index != 0) params.marginStart = gap
                    row.addView(cell, params)
                    VolumeBackdrop.install(cell, blur.value, slider = true)
                    val compose = ComposeView(context).apply { id = R.id.volume_dialog_slider }
                    cell.addView(compose, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    ))
                    when (item) {
                        is Item.Stream -> sideJobs.add(attach(item.type.audioStream, cell, arrayOf(cell)))
                        is Item.App -> {
                            val model = mutableStateOf(apps.first { it.packageName == item.pkg })
                            appModels[item.pkg] = model
                            compose.setContent {
                                PlatformTheme {
                                    AppVolumeSlider(
                                        app = model.value,
                                        onVolumeChanged = { viewModel.setAppVolume(item.pkg, it) },
                                        onInteraction = viewModel::onUserInteraction,
                                    )
                                }
                            }
                        }
                    }
                }
                if (items.isNotEmpty()) {
                    // Window blur is composited separately and ignores parent alpha.
                    // Move the opaque tracks and their rims together inside the gap.
                    val direction = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
                    row.translationX = direction * gap * 0.5f
                    row.animate().translationX(0f).setDuration(170).start()
                }
            }
            apps.forEach { app -> appModels[app.packageName]?.value = app }
            row.isVisible = items.isNotEmpty()
        }

        fun render() {
            // Read one current snapshot, including changes made by the click itself.
            apps = viewModel.activeAppVolumes.value
            val previouslyShowingApps = controls.showingApps
            controls.render(apps.isNotEmpty())
            if (previouslyShowingApps != controls.showingApps) page = 0
            val expanded = controls.expanded
            val streams = state.streamModels
            if (streams.isEmpty()) {
                normalViews.forEach { it.visibility = View.INVISIBLE }
                useSlots(emptyList())
                return
            }
            val active = streams.values.firstOrNull { it.isActive }?.stream
            val music = AudioManager.STREAM_MUSIC
            val call = AudioManager.STREAM_VOICE_CALL
            val accessibility = AudioManager.STREAM_ACCESSIBILITY
            val activeId = active ?: state.activeStream.takeIf { it in streams }
            val initial = activeId ?: music.takeIf { it in streams } ?: return
            // Keep a drag on a secondary slider from swapping it with the main slider.
            val previous = primary
            val id: Int = when {
                previous == null || previous !in streams -> initial
                previous == accessibility && !state.shouldShowA11ySlider && activeId != previous -> initial
                activeId == call && previous != call && !expanded -> call
                previous == call && activeId != null && activeId != call && !expanded -> activeId
                else -> previous
            }
            if (previous != id) {
                primary = id
                page = 0
            }
            if (mainBound != id) {
                mainJob?.cancel()
                normalViews.forEach { it.translationY = 0f }
                mainJob = attach(id, main, normalViews)
                mainBound = id
            }
            val standard = listOf(music, AudioManager.STREAM_ALARM,
                AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_RING)
            val required = buildList<Int> {
                if (state.shouldShowA11ySlider) add(accessibility)
                if (activeId != null && (!expanded || activeId !in standard)) add(activeId)
                if (activeId == null && !expanded) add(initial)
                add(music)
                streams.values.filter { it.isDynamic ||
                    it.stream == VolumeDialogControllerImpl.DYNAMIC_STREAM_BROADCAST
                }.forEach { add(it.stream) }
            }.distinct().filter { it != id && it in streams }
            if (!expanded) pinned = required
            val more = if (expanded) {
                (pinned + required + standard).distinct().filter { it != id && it in streams }
                    .filter { it != accessibility || state.shouldShowA11ySlider || activeId == it }
            } else required
            normalViews.forEach { it.visibility = View.VISIBLE }
            val slots: List<Item> =
                if (controls.showingApps) apps.map { Item.App(it.packageName) }
                else more.map { Item.Stream(type(it)) }
            val selected = InlineVolumePages.select(slots, count, page)
            page = selected.index
            pages = selected.count
            controls.renderPage(page, pages)
            useSlots(selected.items.reversed())
        }

        launch {
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val updated = slotCount()
                controls.fit(host.height - host.paddingBottom - main.bottom)
                if (updated != count) {
                    count = updated
                    render()
                }
            }
            host.addOnLayoutChangeListener(listener)
            main.addOnLayoutChangeListener(listener)
            if (main.isLaidOut) controls.fit(host.height - host.paddingBottom - main.bottom)
            try {
                awaitCancellation()
            } finally {
                host.removeOnLayoutChangeListener(listener)
                main.removeOnLayoutChangeListener(listener)
            }
        }
        controls.bind {
            dialogViewModel.resetDialogTimeout()
            page = 0
            render()
        }
        val advance = View.OnClickListener { source ->
            if (controls.expanded && source.isVisible && pages > 1) {
                dialogViewModel.resetDialogTimeout()
                page = (page + 1) % pages
                render()
            }
        }
        controls.nextApps.setOnClickListener(advance)
        controls.nextStreams.setOnClickListener(advance)
        launch {
            states.volumeDialogState.collect {
                state = it
                render()
            }
        }
        launch {
            combine(viewModel.activeAppVolumes, viewModel.isExpanded) { _, _ -> Unit }
                .collect { render() }
        }
        launch {
            callbacks.event.collect { event ->
                val keyShow = event is VolumeDialogEventModel.ShowRequested &&
                    event.reason == Events.SHOW_REASON_VOLUME_CHANGED
                if (keyShow || event is VolumeDialogEventModel.VolumeChangedFromKey) {
                    components.values.forEach { it.sliderViewModel().onInlineVolumeKey() }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AppVolumeSlider(
    app: AppVolumeModel,
    onVolumeChanged: (Float) -> Unit,
    onInteraction: () -> Unit,
    classic: Boolean = false,
) {
    val colors =
        SliderDefaults.colors(
            activeTickColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledActiveTickColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledInactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect {
            if (it is DragInteraction.Start) onInteraction()
        }
    }

    val isMutedOrZero = app.isMuted || app.volume <= 0f
    val appIcon: @Composable () -> Unit = {
        val icon = app.icon
        if (icon != null) {
            val bitmap = remember(icon) { icon.toBitmap(APP_ICON_BITMAP_PX, APP_ICON_BITMAP_PX).asImageBitmap() }
            val filter =
                remember(isMutedOrZero) {
                    if (isMutedOrZero) {
                        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
                    } else {
                        null
                    }
                }
            Image(
                bitmap = bitmap,
                contentDescription = null,
                colorFilter = filter,
                modifier = Modifier.size(if (classic) 24.dp else APP_ICON_SIZE_DP.dp).clip(CircleShape),
            )
        } else {
            Text(app.label.take(1), color = LocalContentColor.current)
        }
    }

    Slider(
        value = if (app.isMuted) 0f else app.volume.coerceIn(0f, 1f),
        valueRange = 0f..1f,
        onValueChanged = {
            onInteraction()
            onVolumeChanged(it)
        },
        onValueChangeFinished = null,
        isEnabled = true,
        isReverseDirection = true,
        isVertical = true,
        colors = colors,
        interactionSource = interactionSource,
        haptics = Haptics.Disabled,
        stepDistance = 0.05f,
        track = { sliderState ->
            if (classic) {
                SliderTrack(
                    sliderState,
                    colors = colors,
                    isEnabled = true,
                    isVertical = true,
                    activeTrackEndIcon = { icons ->
                        SliderIcon(icon = { appIcon() }, isVisible = !icons.isInactiveTrackEndIconVisible)
                    },
                    inactiveTrackEndIcon = { icons ->
                        SliderIcon(icon = { appIcon() }, isVisible = icons.isInactiveTrackEndIconVisible)
                    },
                    trackSize = VolumeSliderDimensions.Vertical.trackSize,
                )
            } else {
                InlineLevelTrack(sliderState, enabled = true, pinAppIcon = true) { appIcon() }
            }
        },
        thumb = { sliderState, interactions ->
            if (classic) {
                val dimensions = VolumeSliderDimensions.Vertical
                SliderDefaults.Thumb(
                    sliderState = sliderState,
                    interactionSource = interactions,
                    enabled = true,
                    colors = colors,
                    thumbSize = DpSize(dimensions.thumbWidth, dimensions.thumbHeight),
                )
            } else {
                Spacer(Modifier.size(dimensionResource(R.dimen.volume_inline_track_width), 0.dp))
            }
        },
        accessibilityParams = AccessibilityParams(contentDescription = app.label),
        modifier = Modifier.fillMaxSize(),
    )
}
