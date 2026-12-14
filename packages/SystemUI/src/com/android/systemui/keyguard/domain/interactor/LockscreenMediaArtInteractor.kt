/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.domain.interactor

import android.graphics.Bitmap
import android.graphics.drawable.Icon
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private const val MEDIA_ART = "lockscreen_media_art"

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

    val artwork: Flow<Bitmap?> =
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
                enabled(userId)
                    .flatMapLatest { showArt ->
                        if (showArt) {
                            media.currentUserEntries.map { selectArtwork(it.values, userId) }
                        } else {
                            flowOf(null)
                        }
                    }
                    // Drop the previous user's bitmap before reading the new user's settings.
                    .onStart { emit(null) }
            }
            .distinctUntilChanged()

    private fun enabled(userId: Int): Flow<Boolean> =
        settings
            .observerFlow(userId, MEDIA_ART, Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN)
            .onStart { emit(Unit) }
            .map {
                settings.getBoolForUser(MEDIA_ART, false, userId) &&
                    settings.getBoolForUser(Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, true, userId)
            }
            .distinctUntilChanged()
            .flowOn(background)

    private fun selectArtwork(entries: Collection<MediaData>, userId: Int): Bitmap? {
        val playing =
            entries
                .asSequence()
                .filter {
                    it.userId == userId && it.active && !it.resumption &&
                        it.isPlaying == true && it.isLocalSession()
                }
                .maxByOrNull { it.lastActive }
        val icon = playing?.artwork ?: return null
        // Never open a URI, decode resources or fall back to a different session.
        if (icon.type != Icon.TYPE_BITMAP && icon.type != Icon.TYPE_ADAPTIVE_BITMAP) return null
        return icon.bitmap?.takeUnless { it.isRecycled }
    }
}
