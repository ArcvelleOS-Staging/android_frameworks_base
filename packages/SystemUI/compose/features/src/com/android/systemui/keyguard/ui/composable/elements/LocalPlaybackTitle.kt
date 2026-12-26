/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.keyguard.ui.composable.elements

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.android.systemui.media.remedia.data.repository.MediaPipelineRepository
import com.android.systemui.util.settings.repository.SecureSettingsForUserRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart

/** Use the lock screen's existing local player. A change of output does not imply a new session. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun localPlaybackTitle(
    context: Context,
    user: Int,
    settings: SecureSettingsForUserRepository,
    media: MediaPipelineRepository,
    background: CoroutineDispatcher,
): Flow<String?> =
    combine(
            settings.boolSettingForUser(user, Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, true),
            settings.boolSettingForUser(user, Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS, true),
            settings.boolSettingForUser(user, Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS),
            media.currentUserEntries,
        ) { controls, show, privateAllowed, entries ->
            if (!controls || !show || !privateAllowed) null
            else entries.values
                .filter {
                    it.userId == user && it.active && !it.resumption && it.isLocalSession() &&
                        it.isPlaying == true && it.token != null
                }
                .maxByOrNull { it.lastActive }
                ?.token
        }
        .distinctUntilChanged()
        .flatMapLatest { token ->
            if (token == null) flowOf(null)
            else sessionTitle(context, token).onStart { emit(null) }
        }
        .distinctUntilChanged()
        .flowOn(background)

// Next and Previous usually keep the same token. Read the latest snapshot on each callback,
// including metadata-only updates. Never replay a cached title from a notification.
private fun sessionTitle(context: Context, token: MediaSession.Token): Flow<String?> =
    callbackFlow<MediaController> {
            val controller = MediaController(context, token)
            val callback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    trySend(controller)
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    trySend(controller)
                }

                override fun onSessionDestroyed() {
                    close()
                }
            }
            controller.registerCallback(callback, Handler(Looper.getMainLooper()))
            trySend(controller)
            awaitClose { controller.unregisterCallback(callback) }
        }
        .conflate()
        .map { controller ->
            if (controller.playbackState?.state != PlaybackState.STATE_PLAYING) return@map null
            val metadata = controller.metadata ?: return@map null
            fun field(key: String) = metadata.getText(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val title =
                field(MediaMetadata.METADATA_KEY_TITLE)
                    ?: field(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?: return@map null
            val artist =
                field(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: field(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            if (artist == null || title.equals(artist, ignoreCase = true)) title.take(256)
            else "$title – $artist".take(256)
        }
        .catch { error ->
            if (error !is SecurityException && error !is IllegalArgumentException &&
                error !is IllegalStateException) throw error
        }
        .onCompletion { error -> if (error == null) emit(null) }
