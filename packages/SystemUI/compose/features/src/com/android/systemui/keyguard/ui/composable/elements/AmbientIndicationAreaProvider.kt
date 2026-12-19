/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */

package com.android.systemui.keyguard.ui.composable.elements

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.compose.animation.scene.ElementContentScope
import com.android.compose.animation.scene.ElementKey
import com.android.settingslib.Utils
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.ui.composable.elements.nearby.NearbySongController
import com.android.systemui.media.remedia.data.repository.MediaPipelineRepository
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.keyguard.ui.composable.elements.BaseLockscreenElement.ElementSource
import com.android.systemui.plugins.keyguard.ui.composable.elements.LockscreenElement
import com.android.systemui.plugins.keyguard.ui.composable.elements.LockscreenElementKeys
import com.android.systemui.plugins.keyguard.ui.composable.elements.LockscreenElementProvider
import com.android.systemui.plugins.keyguard.ui.composable.elements.LockscreenScope
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import com.android.systemui.util.settings.repository.SecureSettingsForUserRepository
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

private const val PREFIX = "com.google.android.ambientindication."
private const val SHOW = PREFIX + "action.AMBIENT_INDICATION_SHOW"
private const val HIDE = PREFIX + "action.AMBIENT_INDICATION_HIDE"
private const val EXTRA = PREFIX + "extra."
private const val MAX_TTL = 180_000L

private const val ICON_FAVORITE = 5
private const val ICON_FAVORITE_BORDER = 6

private data class Song(
    val text: String,
    val ttl: Long,
    val openIntent: PendingIntent?,
    val favoriteIntent: PendingIntent?,
    val favorite: Boolean?,
)

private fun Intent.song(): Song? {
    if (action != SHOW || getIntExtra(EXTRA + "VERSION", 0) != 1) return null
    val ttl = getLongExtra(EXTRA + "TTL_MILLIS", MAX_TTL).coerceIn(0L, MAX_TTL)
    if (ttl == 0L) return null
    fun field(name: String) = getCharSequenceExtra(EXTRA + name)?.toString()?.trim().orEmpty()
    val label = field("TEXT").ifBlank {
        listOf(field("SONG_TITLE"), field("ARTIST_NAME")).filter { it.isNotBlank() }
            .joinToString(" – ")
    }
    if (label.isBlank()) return null
    val favorite =
        when (getIntExtra(EXTRA + "ICON_OVERRIDE", 0)) {
            ICON_FAVORITE -> true
            ICON_FAVORITE_BORDER -> false
            else ->
                if (hasExtra(EXTRA + "IS_FAVORITE")) getBooleanExtra(EXTRA + "IS_FAVORITE", false)
                else null
        }
    return Song(
        label.take(256),
        ttl,
        getParcelableExtra(EXTRA + "OPEN_INTENT", PendingIntent::class.java),
        getParcelableExtra(EXTRA + "FAVORITING_INTENT", PendingIntent::class.java),
        favorite,
    )
}

@SysUISingleton
class AmbientIndicationAreaProvider
@Inject
constructor(
    @param:ShadeDisplayAware private val context: Context,
    private val dispatcher: BroadcastDispatcher,
    private val users: SelectedUserInteractor,
    private val keyguardInteractor: KeyguardInteractor,
    private val activityStarter: ActivityStarter,
    @Application applicationScope: CoroutineScope,
    media: MediaPipelineRepository,
    settings: SecureSettingsForUserRepository,
    @Background background: CoroutineDispatcher,
    power: PowerInteractor,
) : LockscreenElementProvider {
    private data class Indication(val user: Int, val song: Song, val expiresAt: Long)

    private val gapps = SystemProperties.get("ro.com.google.gmsversion").isNotBlank()
    private val supported =
        gapps || context.packageManager.hasSystemFeature("co.aospa.feature.NOW_PLAYING")

    @OptIn(ExperimentalCoroutinesApi::class)
    private val playback =
        users.selectedUser.flatMapLatest { user ->
            localPlaybackTitle(context, user, settings, media, background)
                .map { label ->
                    label?.let {
                        Indication(user, Song(it, 0L, null, null, null), Long.MAX_VALUE)
                    }
                }
                .onStart { emit(null) }
        }

    // A missing title or a privacy change must not reveal an older ambient song.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ambientUser =
        users.selectedUser.flatMapLatest { user ->
            combine(
                settings.boolSettingForUser(user, Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, true),
                settings.boolSettingForUser(user, Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS, true),
                settings.boolSettingForUser(user, Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS),
                media.currentUserEntries,
            ) { controls, show, privateAllowed, entries ->
                val playing = entries.values.any {
                    it.userId == user && it.active && !it.resumption &&
                        it.isPlaying == true && it.isLocalSession()
                }
                user.takeIf { controls && show && privateAllowed && !playing }
            }.onStart { emit(null) }
        }.distinctUntilChanged()

    private val indication = MutableStateFlow<Indication?>(null)
    private val nearby = MutableStateFlow<Indication?>(null)

    init {
        if (gapps && UserHandle.myUserId() == UserHandle.USER_SYSTEM) {
            applicationScope.launch(background) {
                launch {
                    nearby.collectLatest { item ->
                        if (item != null) {
                            delay(item.expiresAt - SystemClock.elapsedRealtime())
                            nearby.compareAndSet(item, null)
                        }
                    }
                }
                val listener =
                    NearbySongController(context, settings, media, users, keyguardInteractor, power)
                listener.observe { text ->
                    nearby.value = text?.let {
                        Indication(
                            UserHandle.USER_SYSTEM,
                            Song(it, 0L, null, null, null),
                            SystemClock.elapsedRealtime() + MAX_TTL,
                        )
                    }
                }
            }
        }
        // SHOW is not sticky. Keep the current result across lock screen transitions.
        if (supported) {
            applicationScope.launch {
                val filter = IntentFilter(SHOW).apply { addAction(HIDE) }
                users.selectedUser.collectLatest { user ->
                    indication.value = null
                    dispatcher.broadcastFlow(
                        filter = filter,
                        user = UserHandle.of(user),
                        permission = PREFIX + "permission.AMBIENT_INDICATION",
                    ) { intent, _ -> intent.song() }.collectLatest { song ->
                        indication.value = song?.let {
                            Indication(user, it, SystemClock.elapsedRealtime() + it.ttl)
                        }
                        if (song != null) {
                            delay(song.ttl)
                            indication.value = null
                        }
                    }
                }
            }
        }
    }

    private fun Indication.isCurrent(): Boolean =
        user == users.getSelectedUserId() && SystemClock.elapsedRealtime() < expiresAt

    override val elements: List<LockscreenElement> by lazy {
        listOf(AmbientIndicationAreaElement())
    }

    private inner class AmbientIndicationAreaElement : LockscreenElement {

        override val key: ElementKey = LockscreenElementKeys.AmbientIndicationArea

        @Composable
        override fun LockscreenScope<ElementContentScope>.LockscreenElement() {
            if (!supported) return
            val current by indication.collectAsState()
            // Only collect while the lock screen is composed. Local playback takes precedence
            // over an ambient match and never inherits the other song's favorite or open action.
            val local = if (gapps) playback.collectAsState(initial = null).value else null
            val around by nearby.collectAsState()
            val item = local ?: around?.takeIf { it.isCurrent() } ?: current ?: return
            if (!item.isCurrent()) return
            if (gapps && local == null &&
                ambientUser.collectAsState(initial = null).value != item.user) return
            val visible by keyguardInteractor.isKeyguardVisible.collectAsState(initial = false)
            val primary by keyguardInteractor.primaryBouncerShowing.collectAsState()
            val alternate by keyguardInteractor.alternateBouncerShowing.collectAsState()
            if (!visible || primary || alternate) return

            val dozing by keyguardInteractor.isDozing.collectAsState()
            val color =
                if (dozing) Color.White
                else Color(
                    Utils.getColorAttrDefaultColor(
                        LocalContext.current,
                        R.attr.wallpaperTextColor,
                        android.graphics.Color.WHITE,
                    )
                )
            val user = UserHandle.of(item.user)
            val open = item.song.openIntent?.takeIf { !dozing && it.creatorUserHandle == user }
            val favorite = item.song.favoriteIntent?.takeIf {
                !dozing && it.isBroadcast && it.creatorUserHandle == user
            }
            fun launch(intent: PendingIntent) {
                if (indication.value !== item || !item.isCurrent() ||
                    keyguardInteractor.isDozing.value) return
                activityStarter.startPendingIntentDismissingKeyguard(intent)
            }
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .wrapContentWidth()
                        .then(
                            if (open == null) Modifier
                            else Modifier.clickable { launch(open) }
                        )
                        .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Only the recognizer can supply an action for the currently identified song.
                if (favorite != null || item.song.favorite != null) {
                    Icon(
                        imageVector =
                            if (item.song.favorite == true) Icons.Filled.Favorite
                            else Icons.Filled.FavoriteBorder,
                        contentDescription =
                            if (favorite != null) {
                                stringResource(R.string.accessibility_control_change_favorite)
                            } else null,
                        modifier =
                            Modifier.size(18.dp).then(
                                if (favorite == null) Modifier
                                else Modifier.clickable { launch(favorite) }
                            ),
                        tint = color,
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_music_note),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = color,
                    )
                }
                Text(
                    text = item.song.text,
                    color = color,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        shadow = Shadow(
                            color = colorResource(R.color.keyguard_shadow_color),
                            blurRadius = with(LocalDensity.current) { 2.dp.toPx() },
                        )
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        override val context = this@AmbientIndicationAreaProvider.context
        override val source = ElementSource.STANDARD
    }
}
