/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.domain.interactor

import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import android.provider.Settings
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.media.controls.shared.model.MediaData
import com.android.systemui.media.remedia.data.repository.MediaPipelineRepository
import com.android.systemui.user.data.model.SelectionStatus
import com.android.systemui.user.data.repository.UserRepository
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest

private const val ARTWORK_HANDOFF_MS = 500L
private const val MEDIA_ART = "lockscreen_media_art"
private const val MEDIA_ART_FILTER = "lockscreen_media_art_filter"
private const val MEDIA_ART_BLUR = "lockscreen_media_art_blur"
private const val MEDIA_ART_DIM = "lockscreen_media_art_dim"

data class LockscreenMediaArtwork(
    val bitmap: Bitmap,
    val filter: Int,
    val blurDp: Int,
    val dimPercent: Int,
)

private data class ArtworkStyle(val filter: Int, val blurDp: Int, val dimPercent: Int)

/** Borrow already-loaded artwork from the lock screen media pipeline. */
@OptIn(ExperimentalCoroutinesApi::class)
class LockscreenMediaArtInteractor
@Inject
constructor(
    private val media: MediaPipelineRepository,
    private val settings: SecureSettings,
    @Background private val background: CoroutineDispatcher,
    users: UserRepository,
    keyguard: KeyguardInteractor,
) {
    private val visible =
        combine(
                keyguard.isKeyguardVisible,
                keyguard.isDozing,
                keyguard.isDreaming,
                keyguard.primaryBouncerShowing,
                keyguard.alternateBouncerShowing,
            ) { showing, dozing, dreaming, primary, alternate ->
                showing && !dozing && !dreaming && !primary && !alternate
            }
            .distinctUntilChanged()

    val artwork: Flow<LockscreenMediaArtwork?> =
        combine(users.selectedUser, visible) { user, showing ->
                if (showing && user.selectionStatus == SelectionStatus.SELECTION_COMPLETE) {
                    user.userInfo.id
                } else {
                    null
                }
            }
            .distinctUntilChanged()
            .flatMapLatest { userId ->
                if (userId == null) return@flatMapLatest flowOf(null)
                style(userId)
                    .flatMapLatest styleChanged@{ style ->
                        if (style == null) return@styleChanged flowOf(null)
                        artworkForUser(userId, style)
                }
                .onStart { emit(null) }
            }
            .distinctUntilChanged()

    private fun style(userId: Int): Flow<ArtworkStyle?> =
        settings
            .observerFlow(
                userId,
                MEDIA_ART,
                Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN,
                MEDIA_ART_FILTER,
                MEDIA_ART_BLUR,
                MEDIA_ART_DIM,
            )
            .onStart { emit(Unit) }
            .map {
                if (
                    !settings.getBoolForUser(MEDIA_ART, false, userId) ||
                        !settings.getBoolForUser(Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, true, userId)
                ) {
                    return@map null
                }
                ArtworkStyle(
                    filter = settings.getIntForUser(MEDIA_ART_FILTER, 0, userId)
                        .takeIf { it in 0..3 } ?: 0,
                    blurDp = settings.getIntForUser(MEDIA_ART_BLUR, 0, userId).coerceIn(0, 40),
                    dimPercent = settings.getIntForUser(MEDIA_ART_DIM, 60, userId).coerceIn(0, 100),
                )
            }
            .distinctUntilChanged()
            .flowOn(background)

    private fun artworkForUser(userId: Int, style: ArtworkStyle): Flow<LockscreenMediaArtwork?> {
        // Keep the pending handoff inside this user's visibility and settings scope.
        var displayedToken: MediaSession.Token? = null
        return media.currentUserEntries
            .map { entries ->
                val local = entries.values.filter {
                    it.userId == userId && it.active && !it.resumption && it.isLocalSession()
                }
                val player = local.filter { it.isPlaying == true }.maxByOrNull { it.lastActive }
                val icon = player?.artwork
                val bitmap =
                    when (icon?.type) {
                        Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP ->
                            icon.bitmap?.takeUnless { it.isRecycled }
                        else -> null
                    }
                // A skip may publish a buffering state before the next cover arrives.
                val buffering = if (player == null) local.mapNotNull { it.token } else emptyList()
                Triple(player?.token, bitmap, buffering)
            }
            .distinctUntilChanged()
            .transformLatest { (token, bitmap, buffering) ->
                val previous = displayedToken
                if (bitmap == null && previous != null &&
                    (token == previous || previous in buffering)
                ) {
                    delay(ARTWORK_HANDOFF_MS)
                }
                displayedToken = if (bitmap != null) token else null
                emit(bitmap?.let { LockscreenMediaArtwork(it, style.filter, style.blurDp, style.dimPercent) })
            }
    }
}
