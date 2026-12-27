/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.systemui.ambientmusic

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import com.android.settingslib.PixelNowPlaying
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.res.R
import com.android.systemui.shared.settings.data.repository.SecureSettingsRepository
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in Now Playing song recognition controller for non-Pixel devices. Requires no root or
 * Shizuku: captures a short audio clip on-demand (or optionally on lock screen wake), identifies
 * the song, shows it via [AmbientIndicationRepository], and saves it to
 * [Settings.Secure.NOW_PLAYING_HISTORY].
 */
@SysUISingleton
class NowPlayingController
@Inject
constructor(
    @Application private val context: Context,
    @Application private val scope: CoroutineScope,
    @Main private val mainHandler: Handler,
    private val repository: AmbientIndicationRepository,
    private val activityStarter: com.android.systemui.plugins.ActivityStarter,
    private val keyguardStateController: KeyguardStateController,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val secureSettingsRepository: SecureSettingsRepository,
) : CoreStartable {

    private val telecomManager: TelecomManager? =
        context.getSystemService(TelecomManager::class.java)
    private val alarmManager: AlarmManager? =
        context.getSystemService(AlarmManager::class.java)
    private val powerManager: PowerManager? =
        context.getSystemService(PowerManager::class.java)
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)
    private val sensorManager: SensorManager? =
        context.getSystemService(SensorManager::class.java)
    private val mediaSessionManager: MediaSessionManager? =
        context.getSystemService(MediaSessionManager::class.java)

    private fun available(): Boolean =
        android.app.ActivityManager.getCurrentUser() == UserHandle.USER_SYSTEM &&
            PixelNowPlaying.launchIntent(context) != null

    private fun canRecord(): Boolean =
        available() && context.packageManager.checkPermission(
            android.Manifest.permission.RECORD_AUDIO, PixelNowPlaying.PACKAGE,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !context.getSystemService(android.media.AudioManager::class.java)!!.isMicrophoneMute

    private var enabled = false
    private var showLockScreenMedia = false
    private var autoDetect = false
    private var screenOffAutoDetect = false
    private var lockscreenButton = true
    private var isSleeping = false
    private var consecutiveScreenOffMisses = 0
    private var activeProximityListener: SensorEventListener? = null
    private var proximityTimeoutRunnable: Runnable? = null
    private var mediaListenerRegistered = false
    private val trackedControllers = mutableMapOf<MediaSession.Token, MediaController>()
    private var activeLocalTrackKey: String? = null
    private var displayedLocalDisplayKey: String? = null
    private var lastSavedLocalTrackKey: String? = null
    private var pendingLocalTrack: PendingLocalTrack? = null
    private var lastAutoDetectElapsedMs = 0L
    private val recognizing = AtomicBoolean(false)

    private val saveLocalTrackRunnable = Runnable {
        val pending = pendingLocalTrack ?: return@Runnable
        pendingLocalTrack = null
        if (
            !enabled ||
                !(autoDetect || screenOffAutoDetect) ||
                activeLocalTrackKey != pending.trackKey
        ) {
            return@Runnable
        }
        if (pending.trackKey == lastSavedLocalTrackKey) {
            return@Runnable
        }
        lastSavedLocalTrackKey = pending.trackKey
        val now = System.currentTimeMillis()
        scope.launch {
            val resolvedCover =
                pending.song.coverArtUrl
                    ?: withContext(Dispatchers.IO) {
                        ShazamRecognizer.fetchCoverArtUrl(pending.song.title, pending.song.artist)
                    }
            val finalSong =
                if (resolvedCover != null && resolvedCover != pending.song.coverArtUrl) {
                    pending.song.copy(coverArtUrl = resolvedCover)
                } else {
                    pending.song
                }
            saveToHistory(finalSong, pending.displayTitle, now)
            mainHandler.post {
                broadcastState(
                    state = STATE_FOUND,
                    title = pending.displayTitle,
                    rawTitle = finalSong.title,
                    artist = finalSong.artist,
                    album = finalSong.album,
                    coverArtUrl = finalSong.coverArtUrl,
                    url = pending.openUrl,
                    timestamp = now,
                )
            }
        }
    }

    private val restoreIdleRunnable = Runnable {
        if (activeLocalTrackKey != null) {
            displayedLocalDisplayKey = null
            refreshActiveMedia()
        } else {
            showIdleStateIfEnabled()
        }
    }
    private val autoDetectRunnable = Runnable {
        if (
            enabled &&
                autoDetect &&
                activeLocalTrackKey == null &&
                keyguardStateController.isShowing &&
                !isInCall()
        ) {
            triggerRecognition(isAuto = true)
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateTrackedControllers(controllers)
        }

    private val mediaCallback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                refreshActiveMedia()
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                refreshActiveMedia()
            }

            override fun onSessionDestroyed() {
                refreshActiveMedia()
            }
        }

    private val recognizeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (!available()) return
                when (intent.action) {
                    ACTION_QUERY_LOCAL_TRACK -> {
                        // available() above checks the installed companion and its signing cert.
                        if (!isOrderedBroadcast || sentFromPackage != PixelNowPlaying.PACKAGE) return
                        val uid = runCatching {
                            context.packageManager.getPackageUid(PixelNowPlaying.PACKAGE, 0)
                        }.getOrNull() ?: return
                        if (sentFromUid != uid) return
                        val importance = runCatching {
                            context.getSystemService(android.app.ActivityManager::class.java)
                                ?.getUidImportance(uid)
                        }.getOrNull()
                        if (importance != android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                            return
                        }
                        setResultExtras(currentLocalTrack())
                    }
                    ACTION_RECOGNIZE -> {
                        if (enabled) {
                            triggerRecognition(isAuto = false)
                        }
                    }
                    ACTION_SCREEN_OFF_POLL -> {
                        handleScreenOffPoll()
                    }
                    ACTION_UPDATE_SETTINGS -> {
                        val resolver = context.contentResolver
                        // The companion also sends auto_detect when toggling its master
                        // switch. Keep the user's separate microphone preference intact.
                        val masterChanged = intent.hasExtra(EXTRA_SETTING_ENABLED) &&
                            intent.getBooleanExtra(EXTRA_SETTING_ENABLED, true) !=
                                (Settings.Secure.getInt(
                                    resolver, Settings.Secure.NOW_PLAYING_ENABLED, 1,
                                ) == 1)
                        if (intent.hasExtra(EXTRA_SETTING_ENABLED)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_ENABLED, true)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                if (v) 1 else 0,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_LOCKSCREEN_BUTTON)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_LOCKSCREEN_BUTTON, true)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_LOCKSCREEN_BUTTON,
                                if (v) 1 else 0,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (!masterChanged && intent.hasExtra(EXTRA_SETTING_AUTO_DETECT)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_AUTO_DETECT, false)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_AUTO_DETECT,
                                if (v) 1 else 0,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT)) {
                            val v =
                                intent.getBooleanExtra(EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT, false)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_SCREEN_OFF_AUTO_DETECT,
                                if (v) 1 else 0,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_MUSIC_APP)) {
                            val app = intent.getStringExtra(EXTRA_SETTING_MUSIC_APP).orEmpty()
                            Settings.Secure.putStringForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_MUSIC_APP,
                                app,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_OFFSET_X)) {
                            val xDp =
                                intent
                                    .getIntExtra(EXTRA_SETTING_OFFSET_X, 0)
                                    .coerceIn(MIN_OFFSET_X_DP, MAX_OFFSET_X_DP)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_OFFSET_X,
                                xDp,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_OFFSET_Y)) {
                            val yDp =
                                intent
                                    .getIntExtra(EXTRA_SETTING_OFFSET_Y, 0)
                                    .coerceIn(MIN_OFFSET_Y_DP, MAX_OFFSET_Y_DP)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_OFFSET_Y,
                                yDp,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (intent.getBooleanExtra(EXTRA_CLEAR_HISTORY, false)) {
                            Settings.Secure.putStringForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_HISTORY,
                                "[]",
                                UserHandle.USER_SYSTEM,
                            )
                            repository.clear()
                        } else if (intent.hasExtra(EXTRA_REMOVE_TIMESTAMPS)) {
                            val removeTs = intent.getLongArrayExtra(EXTRA_REMOVE_TIMESTAMPS)
                            if (removeTs != null && removeTs.isNotEmpty()) {
                                removeHistoryTimestamps(removeTs)
                            }
                        }
                    }
                }
            }
        }

    private val wakefulnessObserver =
        object : WakefulnessLifecycle.Observer {
            override fun onFinishedWakingUp() {
                isSleeping = false
                consecutiveScreenOffMisses = 0
                cancelScreenOffPoll()
                cancelPendingProximityCheck()
                if (
                    !enabled ||
                        !autoDetect ||
                        activeLocalTrackKey != null ||
                        !keyguardStateController.isShowing ||
                        isInCall()
                ) {
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastAutoDetectElapsedMs < AUTO_DETECT_COOLDOWN_MS) {
                    return
                }
                mainHandler.removeCallbacks(autoDetectRunnable)
                mainHandler.postDelayed(autoDetectRunnable, AUTO_DETECT_DELAY_MS)
            }

            override fun onStartedGoingToSleep() {
                isSleeping = true
                consecutiveScreenOffMisses = 0
                mainHandler.removeCallbacks(autoDetectRunnable)
                if (enabled && screenOffAutoDetect && !isInCall()) {
                    scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
                }
            }
        }

    private fun setEnabled(value: Boolean) {
        enabled = value && available()
        syncMediaSessionListener()
        if (!enabled) {
            mainHandler.removeCallbacks(restoreIdleRunnable)
            mainHandler.removeCallbacks(autoDetectRunnable)
            cancelScreenOffPoll()
            cancelPendingProximityCheck()
            consecutiveScreenOffMisses = 0
            repository.clear()
        } else {
            if (activeLocalTrackKey == null) {
                showIdleStateIfEnabled()
            }
            if (isSleeping && screenOffAutoDetect && !isInCall()) {
                consecutiveScreenOffMisses = 0
                scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
            }
        }
    }

    override fun start() {
        if (!PixelNowPlaying.isSupported(context)) return
        val lifecycle = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                setEnabled(Settings.Secure.getInt(
                    context.contentResolver, Settings.Secure.NOW_PLAYING_ENABLED, 1,
                ) == 1)
            }
        }
        val packages = IntentFilter(Intent.ACTION_PACKAGE_CHANGED).apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
            addDataSchemeSpecificPart(
                PixelNowPlaying.PACKAGE, android.os.PatternMatcher.PATTERN_LITERAL,
            )
        }
        context.registerReceiver(lifecycle, packages, Context.RECEIVER_NOT_EXPORTED)
        // The companion's launcher activity may be unavailable during Direct Boot.
        val users = IntentFilter(Intent.ACTION_USER_SWITCHED).apply {
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        context.registerReceiver(lifecycle, users, Context.RECEIVER_NOT_EXPORTED)
        val filter =
            IntentFilter().apply {
                addAction(ACTION_RECOGNIZE)
                addAction(ACTION_SCREEN_OFF_POLL)
            }
        context.registerReceiverAsUser(
            recognizeReceiver,
            UserHandle.SYSTEM,
            filter,
            null,
            mainHandler,
            Context.RECEIVER_NOT_EXPORTED,
        )
        // BroadcastSkipPolicy verifies the sending UID for both exported companion actions.
        context.registerReceiverAsUser(
            recognizeReceiver,
            UserHandle.SYSTEM,
            IntentFilter(ACTION_UPDATE_SETTINGS).apply { addAction(ACTION_QUERY_LOCAL_TRACK) },
            null,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )
        wakefulnessLifecycle.addObserver(wakefulnessObserver)
        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.MEDIA_CONTROLS_LOCK_SCREEN, defaultValue = true)
                .collect { value ->
                    mainHandler.post {
                        showLockScreenMedia = value
                        syncMediaSessionListener()
                    }
                }
        }

        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_ENABLED, defaultValue = true)
                .collect { value ->
                    mainHandler.post { setEnabled(value) }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_AUTO_DETECT, defaultValue = false)
                .collect { value ->
                    mainHandler.post {
                        autoDetect = value
                        if (initialized && value && !enabled && available()) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (!value) {
                            mainHandler.removeCallbacks(autoDetectRunnable)
                        }
                        syncMediaSessionListener()
                        if (!value && !screenOffAutoDetect && !recognizing.get() && activeLocalTrackKey == null) {
                            showIdleStateIfEnabled()
                        }
                        initialized = true
                    }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(
                    Settings.Secure.NOW_PLAYING_SCREEN_OFF_AUTO_DETECT,
                    defaultValue = false,
                )
                .collect { value ->
                    mainHandler.post {
                        screenOffAutoDetect = value
                        if (initialized && value && !enabled && available()) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        if (!value) {
                            cancelScreenOffPoll()
                            cancelPendingProximityCheck()
                            consecutiveScreenOffMisses = 0
                        } else if (isSleeping && enabled && !isInCall()) {
                            consecutiveScreenOffMisses = 0
                            scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
                        }
                        syncMediaSessionListener()
                        if (
                            !value &&
                                !autoDetect &&
                                !recognizing.get() &&
                                activeLocalTrackKey == null
                        ) {
                            showIdleStateIfEnabled()
                        }
                        initialized = true
                    }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_LOCKSCREEN_BUTTON, defaultValue = true)
                .collect { value ->
                    mainHandler.post {
                        lockscreenButton = value
                        if (initialized && value && !enabled && available()) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_SYSTEM,
                            )
                        }
                        initialized = true
                        if (!recognizing.get() && activeLocalTrackKey == null) {
                            showIdleStateIfEnabled()
                        }
                    }
                }
        }

        scope.launch {
            secureSettingsRepository
                .intSetting(Settings.Secure.NOW_PLAYING_OFFSET_X, defaultValue = 0)
                .collect { value ->
                    val clamped = value.coerceIn(MIN_OFFSET_X_DP, MAX_OFFSET_X_DP)
                    mainHandler.post { repository.setOffsetX(clamped) }
                }
        }

        scope.launch {
            secureSettingsRepository
                .intSetting(Settings.Secure.NOW_PLAYING_OFFSET_Y, defaultValue = 0)
                .collect { value ->
                    val clamped = value.coerceIn(MIN_OFFSET_Y_DP, MAX_OFFSET_Y_DP)
                    mainHandler.post { repository.setOffsetY(clamped) }
                }
        }
    }

    fun triggerRecognition(isAuto: Boolean, isScreenOff: Boolean = false) {
        // A manual request can arrive just as a player starts or changes tracks.
        // Prefer its current metadata before opening the microphone.
        if (!isAuto && enabled && showLockScreenMedia && available() && !isInCall()) {
            refreshActiveMedia()
            if (activeLocalTrackKey != null) return
        }
        if (!enabled || !canRecord()) {
            if (!isAuto && enabled && available()) {
                PixelNowPlaying.launchIntent(context)?.let { activityStarter.startActivity(it, true) }
            }
            return
        }
        if (isInCall() || !recognizing.compareAndSet(false, true)) {
            if (isScreenOff) {
                scheduleNextScreenOffPoll(matched = false)
            }
            return
        }
        if (isAuto && !isScreenOff) {
            lastAutoDetectElapsedMs = SystemClock.elapsedRealtime()
        }
        if (!isScreenOff) {
            mainHandler.removeCallbacks(restoreIdleRunnable)
            broadcastState(STATE_LISTENING)
            repository.setState(
                AmbientIndicationState(
                    text = context.getString(R.string.now_playing_listening),
                    openIntent = null,
                    favoritingIntent = null,
                    iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                    skipUnlock = true,
                    iconDescription = context.getString(R.string.now_playing_listening),
                )
            )
        }

        val wakeLock =
            if (isScreenOff) {
                try {
                    powerManager
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SystemUI:NowPlayingScreenOff")
                        ?.apply {
                            setReferenceCounted(false)
                            acquire(WAKELOCK_TIMEOUT_MS)
                        }
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }

        scope.launch {
            val song =
                try {
                    withContext(Dispatchers.IO) {
                        ShazamRecognizer.recordAndRecognize(earlySilenceExit = isScreenOff) {
                            canRecord() && !isInCall() && Settings.Secure.getInt(
                                context.contentResolver, Settings.Secure.NOW_PLAYING_ENABLED, 1,
                            ) == 1
                        }
                    }
                } finally {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                }
            recognizing.set(false)
            mainHandler.post {
                if (!enabled || !available()) {
                    repository.clear()
                    return@post
                }
                // A player may have started while the recognition request was in flight.
                if (!canRecord() || activeLocalTrackKey != null) {
                    restoreIdleRunnable.run()
                    broadcastState(STATE_IDLE)
                    if (isScreenOff) scheduleNextScreenOffPoll(matched = false)
                    return@post
                }
                if (song != null) {
                    val displayTitle = formatDisplayTitle(song.title, song.album)
                    val label =
                        context.getString(R.string.now_playing_song_format, displayTitle, song.artist)
                    val openUrl =
                        song.url
                            ?: ("https://www.google.com/search?q=" +
                                Uri.encode("${song.title} ${song.artist}"))
                    val viewIntent = buildOpenSongIntent(song.title, song.artist, openUrl)
                    val openPendingIntent =
                        PendingIntent.getActivity(
                            context,
                            REQUEST_CODE_OPEN_SONG,
                            viewIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    repository.setState(
                        AmbientIndicationState(
                            text = displayTitle,
                            subtitle = song.artist.takeIf { it.isNotBlank() },
                            openIntent = openPendingIntent,
                            favoritingIntent = null,
                            iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                            skipUnlock = false,
                            iconDescription = label,
                        )
                    )
                    val now = System.currentTimeMillis()
                    saveToHistory(song, displayTitle, now)
                    broadcastState(
                        state = STATE_FOUND,
                        title = displayTitle,
                        rawTitle = song.title,
                        artist = song.artist,
                        album = song.album,
                        coverArtUrl = song.coverArtUrl,
                        url = openUrl,
                        timestamp = now,
                    )
                    mainHandler.removeCallbacks(restoreIdleRunnable)
                    mainHandler.postDelayed(restoreIdleRunnable, RESULT_TTL_MS)
                    if (isScreenOff) {
                        scheduleNextScreenOffPoll(matched = true)
                    }
                } else {
                    broadcastState(STATE_NOT_FOUND)
                    if (!isAuto) {
                        repository.setState(
                            AmbientIndicationState(
                                text = context.getString(R.string.now_playing_no_song_found),
                                openIntent = createRecognizePendingIntent(),
                                favoritingIntent = null,
                                iconOverride = AmbientIndicationService.ICON_OVERRIDE_SEARCH,
                                skipUnlock = true,
                                iconDescription =
                                    context.getString(R.string.now_playing_no_song_found),
                            )
                        )
                        mainHandler.removeCallbacks(restoreIdleRunnable)
                        mainHandler.postDelayed(restoreIdleRunnable, NO_MATCH_TTL_MS)
                    } else if (isScreenOff) {
                        scheduleNextScreenOffPoll(matched = false)
                    } else if (activeLocalTrackKey != null) {
                        displayedLocalDisplayKey = null
                        refreshActiveMedia()
                    } else {
                        showIdleStateIfEnabled()
                    }
                }
            }
        }
    }

    private fun handleScreenOffPoll() {
        if (!enabled || !screenOffAutoDetect || !isSleeping) {
            return
        }
        if (
            isInCall() ||
                activeLocalTrackKey != null ||
                powerManager?.isPowerSaveMode == true ||
                !hasValidatedInternet()
        ) {
            scheduleNextScreenOffPoll(matched = false)
            return
        }
        checkProximityNotNear { isFar ->
            if (!enabled || !screenOffAutoDetect || !isSleeping) {
                return@checkProximityNotNear
            }
            if (
                !isFar ||
                    isInCall() ||
                    activeLocalTrackKey != null ||
                    powerManager?.isPowerSaveMode == true ||
                    !hasValidatedInternet()
            ) {
                scheduleNextScreenOffPoll(matched = false)
                return@checkProximityNotNear
            }
            triggerRecognition(isAuto = true, isScreenOff = true)
        }
    }

    private fun scheduleNextScreenOffPoll(matched: Boolean) {
        if (!enabled || !screenOffAutoDetect || !isSleeping) {
            cancelScreenOffPoll()
            return
        }
        if (matched) {
            consecutiveScreenOffMisses = 0
            scheduleScreenOffPoll(SCREEN_OFF_BACKOFF_STEPS_MS[0])
            return
        }
        consecutiveScreenOffMisses++
        if (consecutiveScreenOffMisses > SCREEN_OFF_BACKOFF_STEPS_MS.size) {
            Log.d(TAG, "Screen-off polling paused after quiet backoff; waiting for wake")
            cancelScreenOffPoll()
            return
        }
        scheduleScreenOffPoll(SCREEN_OFF_BACKOFF_STEPS_MS[consecutiveScreenOffMisses - 1])
    }

    private fun scheduleScreenOffPoll(delayMs: Long) {
        val am = alarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        try {
            // Use Doze-respecting set() instead of setAndAllowWhileIdle() to avoid waking deep sleep.
            am.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                createScreenOffPollPendingIntent(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule screen-off Now Playing poll", e)
        }
    }

    private fun cancelScreenOffPoll() {
        try {
            alarmManager?.cancel(createScreenOffPollPendingIntent())
        } catch (_: Exception) {}
    }

    private fun createScreenOffPollPendingIntent(): PendingIntent {
        val intent = Intent(ACTION_SCREEN_OFF_POLL).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_SCREEN_OFF_POLL,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun hasValidatedInternet(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelPendingProximityCheck() {
        proximityTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        proximityTimeoutRunnable = null
        activeProximityListener?.let { listener ->
            try {
                sensorManager?.unregisterListener(listener)
            } catch (_: Exception) {}
        }
        activeProximityListener = null
    }

    private fun checkProximityNotNear(onResult: (Boolean) -> Unit) {
        cancelPendingProximityCheck()
        val sm = sensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        if (sm == null || sensor == null) {
            onResult(true)
            return
        }
        val completed = AtomicBoolean(false)
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!completed.compareAndSet(false, true)) return
                    cancelPendingProximityCheck()
                    val isFar = event.values.isEmpty() || event.values[0] >= sensor.maximumRange
                    onResult(isFar)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
        val timeout = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            cancelPendingProximityCheck()
            onResult(true)
        }
        activeProximityListener = listener
        proximityTimeoutRunnable = timeout
        val registered =
            try {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, mainHandler)
            } catch (_: Exception) {
                false
            }
        if (!registered) {
            if (completed.compareAndSet(false, true)) {
                cancelPendingProximityCheck()
                onResult(true)
            }
            return
        }
        mainHandler.postDelayed(timeout, PROXIMITY_CHECK_TIMEOUT_MS)
    }

    private fun syncMediaSessionListener() {
        val msm = mediaSessionManager ?: return
        val shouldListen = enabled && showLockScreenMedia
        if (shouldListen && !mediaListenerRegistered) {
            try {
                msm.addOnActiveSessionsChangedListener(sessionsChangedListener, null, mainHandler)
                mediaListenerRegistered = true
                updateTrackedControllers(msm.getActiveSessions(null))
            } catch (e: SecurityException) {
                Log.w(TAG, "Unable to observe active media sessions", e)
                mediaListenerRegistered = false
            }
        } else if (!shouldListen && mediaListenerRegistered) {
            try {
                msm.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            } catch (_: Exception) {}
            mediaListenerRegistered = false
            if (activeLocalTrackKey != null) {
                mainHandler.removeCallbacks(restoreIdleRunnable)
                showIdleStateIfEnabled()
            }
            clearTrackedControllers()
            cancelPendingLocalTrackSave()
            activeLocalTrackKey = null
            displayedLocalDisplayKey = null
            lastSavedLocalTrackKey = null
        }
    }

    private fun updateTrackedControllers(controllers: List<MediaController>?) {
        if (!mediaListenerRegistered) return
        val incoming = controllers.orEmpty()
        val incomingTokens = incoming.mapTo(HashSet()) { it.sessionToken }
        val iterator = trackedControllers.entries.iterator()
        while (iterator.hasNext()) {
            val (token, controller) = iterator.next()
            if (token !in incomingTokens) {
                try {
                    controller.unregisterCallback(mediaCallback)
                } catch (_: Exception) {}
                iterator.remove()
            }
        }
        for (controller in incoming) {
            val token = controller.sessionToken
            if (!trackedControllers.containsKey(token)) {
                try {
                    controller.registerCallback(mediaCallback, mainHandler)
                    trackedControllers[token] = controller
                } catch (_: Exception) {}
            }
        }
        refreshActiveMedia()
    }

    private fun clearTrackedControllers() {
        for (controller in trackedControllers.values) {
            try {
                controller.unregisterCallback(mediaCallback)
            } catch (_: Exception) {}
        }
        trackedControllers.clear()
    }

    /** Answer one foreground Identify request without exposing session controls or history. */
    private fun currentLocalTrack(): Bundle? {
        if (!enabled || !showLockScreenMedia || keyguardStateController.isShowing || isInCall()) {
            return null
        }
        val sessions = runCatching { mediaSessionManager?.getActiveSessions(null) }.getOrNull()
        val data = localMusicMetadata(sessions.orEmpty()) ?: return null
        val artist = data.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?: data.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        return Bundle().apply {
            putString("title", data.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.take(512))
            putString("artist", artist?.trim()?.take(512))
            putString("album", data.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim()?.take(512))
        }
    }

    private fun localMusicMetadata(controllers: Collection<MediaController>): MediaMetadata? {
        for (controller in controllers) {
            // A player may disappear between fetching the session list and reading its state.
            val data = runCatching {
                if (UserHandle.getUserId(controller.sessionToken.uid) != UserHandle.USER_SYSTEM ||
                    controller.playbackInfo?.playbackType !=
                        MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL ||
                    controller.playbackState?.state != PlaybackState.STATE_PLAYING
                ) return@runCatching null
                controller.metadata?.takeIf { isMusicSession(controller, it) }
            }.getOrNull()
            if (data != null) return data
        }
        return null
    }

    private fun refreshActiveMedia() {
        if (!enabled || !showLockScreenMedia) {
            return
        }
        val playingMetadata = localMusicMetadata(trackedControllers.values)
        if (playingMetadata == null) {
            if (activeLocalTrackKey != null || pendingLocalTrack != null) {
                cancelPendingLocalTrackSave()
                activeLocalTrackKey = null
                displayedLocalDisplayKey = null
                if (!recognizing.get()) {
                    mainHandler.removeCallbacks(restoreIdleRunnable)
                    mainHandler.postDelayed(restoreIdleRunnable, RESULT_TTL_MS)
                }
            }
            return
        }

        val title = playingMetadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist =
            playingMetadata
                .getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: playingMetadata
                    .getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?.trim()
                    .orEmpty()
        val album =
            playingMetadata
                .getString(MediaMetadata.METADATA_KEY_ALBUM)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        val trackKey = "${title.lowercase()}|${artist.lowercase()}"
        val displayKey = "$trackKey|${album.orEmpty().lowercase()}"
        activeLocalTrackKey = trackKey
        mainHandler.removeCallbacks(autoDetectRunnable)
        if (recognizing.get() || displayKey == displayedLocalDisplayKey) {
            return
        }
        mainHandler.removeCallbacks(restoreIdleRunnable)
        displayedLocalDisplayKey = displayKey

        val displayTitle = formatDisplayTitle(title, album)
        val displayArtist = artist.ifBlank { "" }
        val label =
            if (displayArtist.isNotEmpty()) {
                context.getString(R.string.now_playing_song_format, displayTitle, displayArtist)
            } else {
                displayTitle
            }
        val openUrl = "https://www.google.com/search?q=" + Uri.encode("$title $displayArtist".trim())
        val viewIntent = buildOpenSongIntent(title, displayArtist, openUrl)
        val openPendingIntent =
            PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_SONG,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        repository.setState(
            AmbientIndicationState(
                text = displayTitle,
                subtitle = displayArtist.takeIf { it.isNotBlank() },
                openIntent = openPendingIntent,
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                skipUnlock = false,
                iconDescription = label,
            )
        )

        // With automatic identification off, keep playback local and ephemeral.
        if ((autoDetect || screenOffAutoDetect) && trackKey != lastSavedLocalTrackKey) {
            val metaCover =
                ShazamRecognizer.normalizeCoverUrl(
                    playingMetadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                        ?: playingMetadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
                        ?: playingMetadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
                )
            val song =
                RecognizedSong(
                    title = title,
                    artist = displayArtist.ifBlank { "Unknown Artist" },
                    album = album,
                    coverArtUrl = metaCover,
                    url = openUrl,
                )
            cancelPendingLocalTrackSave()
            pendingLocalTrack = PendingLocalTrack(trackKey, song, displayTitle, openUrl)
            mainHandler.postDelayed(saveLocalTrackRunnable, MEDIA_HISTORY_DEBOUNCE_MS)
        } else {
            cancelPendingLocalTrackSave()
        }
    }

    private fun isMusicSession(controller: MediaController, metadata: MediaMetadata): Boolean {
        val pkg = controller.packageName?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg in NON_MUSIC_EXACT_PACKAGES || NON_MUSIC_PREFIXES.any { pkg.startsWith(it) }) {
            return false
        }

        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist =
            metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim().orEmpty()
        if (title.isEmpty() || artist.isEmpty()) return false
        if (looksLikeUrlOrDomain(title) || looksLikeUrlOrDomain(artist)) return false

        val isKnownMusic =
            pkg in KNOWN_MUSIC_EXACT_PACKAGES || KNOWN_MUSIC_KEYWORDS.any { pkg.contains(it) }
        val appCategory =
            try {
                context.packageManager.getApplicationInfo(controller.packageName, 0).category
            } catch (_: Exception) {
                ApplicationInfo.CATEGORY_UNDEFINED
            }
        if (
            !isKnownMusic &&
                (appCategory == ApplicationInfo.CATEGORY_VIDEO ||
                    appCategory == ApplicationInfo.CATEGORY_SOCIAL ||
                    appCategory == ApplicationInfo.CATEGORY_GAME ||
                    appCategory == ApplicationInfo.CATEGORY_NEWS ||
                    appCategory == ApplicationInfo.CATEGORY_MAPS ||
                    appCategory == ApplicationInfo.CATEGORY_PRODUCTIVITY)
        ) {
            return false
        }
        return isKnownMusic || appCategory == ApplicationInfo.CATEGORY_AUDIO
    }

    private fun looksLikeUrlOrDomain(value: String): Boolean {
        val lower = value.lowercase()
        return lower.contains("http://") ||
            lower.contains("https://") ||
            lower.contains("www.") ||
            lower.contains("x.com") ||
            lower.contains("twitter.com") ||
            lower.contains("youtu.be") ||
            lower.contains(".com/") ||
            lower.contains(".org/") ||
            lower.contains(".net/") ||
            lower.contains(".io/")
    }

    private fun cancelPendingLocalTrackSave() {
        mainHandler.removeCallbacks(saveLocalTrackRunnable)
        pendingLocalTrack = null
    }

    private data class PendingLocalTrack(
        val trackKey: String,
        val song: RecognizedSong,
        val displayTitle: String,
        val openUrl: String,
    )

    private fun showIdleStateIfEnabled() {
        if (!enabled || !lockscreenButton) {
            repository.clear()
            return
        }
        val prompt = context.getString(R.string.now_playing_tap_to_identify)
        repository.setState(
            AmbientIndicationState(
                text = "",
                openIntent = createRecognizePendingIntent(),
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                skipUnlock = true,
                iconDescription = prompt,
            )
        )
    }

    private fun createRecognizePendingIntent(): PendingIntent {
        val intent = Intent(ACTION_RECOGNIZE).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_RECOGNIZE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun formatDisplayTitle(title: String, album: String?): String {
        val cleanAlbum = album?.trim().orEmpty()
        if (cleanAlbum.isEmpty()) return title
        if (title.contains("(From ", ignoreCase = true) || cleanAlbum.equals(title, ignoreCase = true)) {
            return title
        }
        return "$title (From \"$cleanAlbum\")"
    }

    private fun buildOpenSongIntent(title: String, artist: String, fallbackUrl: String): Intent {
        PixelNowPlaying.launchIntent(context)?.let { launcher ->
            val historyIntent =
                Intent(ACTION_PIXEL_NOW_PLAYING_HISTORY).apply {
                    setPackage(PixelNowPlaying.PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (historyIntent.resolveActivity(context.packageManager) != null) {
                return historyIntent
            }
            return launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val searchTerm = "$title $artist".trim()
        val query = Uri.encode(searchTerm)
        val rawPreferred =
            Settings.Secure.getStringForUser(
                    context.contentResolver,
                    Settings.Secure.NOW_PLAYING_MUSIC_APP,
                    UserHandle.USER_SYSTEM,
                )
                .orEmpty()
                .trim()

        val targetPkg =
            when (rawPreferred.lowercase()) {
                "spotify" -> "com.spotify.music"
                "ytmusic" -> "com.google.android.apps.youtube.music"
                "applemusic" -> "com.apple.android.music"
                "youtube" -> "com.google.android.youtube"
                "" ->
                    when {
                        isPackageInstalled("com.spotify.music") -> "com.spotify.music"
                        isPackageInstalled("com.google.android.apps.youtube.music") ->
                            "com.google.android.apps.youtube.music"
                        isPackageInstalled("com.apple.android.music") -> "com.apple.android.music"
                        else -> ""
                    }
                else -> rawPreferred
            }

        if (targetPkg.isNotEmpty()) {
            buildIntentForPackage(targetPkg, title, artist, searchTerm, query)?.let { return it }
        }

        return Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun buildIntentForPackage(
        pkg: String,
        title: String,
        artist: String,
        searchTerm: String,
        encodedQuery: String,
    ): Intent? {
        val pm = context.packageManager
        val knownUri =
            when (pkg) {
                "com.spotify.music" -> Uri.parse("https://open.spotify.com/search/$encodedQuery")
                "com.google.android.apps.youtube.music" ->
                    Uri.parse("https://music.youtube.com/search?q=$encodedQuery")
                "com.apple.android.music" ->
                    Uri.parse("https://music.apple.com/search?term=$encodedQuery")
                "com.google.android.youtube" ->
                    Uri.parse("https://www.youtube.com/results?search_query=$encodedQuery")
                "com.soundcloud.android" ->
                    Uri.parse("https://soundcloud.com/search?q=$encodedQuery")
                "deezer.android.app" -> Uri.parse("https://www.deezer.com/search/$encodedQuery")
                "com.amazon.mp3" -> Uri.parse("https://music.amazon.com/search/$encodedQuery")
                "com.aspiro.tidal" -> Uri.parse("https://listen.tidal.com/search?q=$encodedQuery")
                else -> null
            }

        if (knownUri != null) {
            val viewIntent =
                Intent(Intent.ACTION_VIEW, knownUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (isPackageInstalled(pkg) && viewIntent.resolveActivity(pm) != null) {
                return viewIntent
            }
        }

        if (isPackageInstalled(pkg)) {
            // 1. Standard Android music search intent (supported by most music players)
            val mediaSearch =
                Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(
                        MediaStore.EXTRA_MEDIA_FOCUS,
                        MediaStore.Audio.Media.ENTRY_CONTENT_TYPE,
                    )
                    putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                    putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                    putExtra(SearchManager.QUERY, searchTerm)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (mediaSearch.resolveActivity(pm) != null) return mediaSearch

            // 2. Standard ACTION_SEARCH intent
            val actionSearch =
                Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(SearchManager.QUERY, searchTerm)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (actionSearch.resolveActivity(pm) != null) return actionSearch

            // 3. YouTube Music URL handler (for YTM clients like RiMusic/Metrolist/OuterTune/RVX)
            val ytmView =
                Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://music.youtube.com/search?q=$encodedQuery"),
                    )
                    .apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
            if (ytmView.resolveActivity(pm) != null) return ytmView

            // 4. Fallback: launch the selected app directly
            pm.getLaunchIntentForPackage(pkg)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch.putExtra(SearchManager.QUERY, searchTerm)
                return launch
            }
        }

        if (knownUri != null) {
            return Intent(Intent.ACTION_VIEW, knownUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return null
    }

    private fun isPackageInstalled(packageName: String): Boolean =
        try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }

    private fun broadcastState(
        state: String,
        title: String? = null,
        rawTitle: String? = null,
        artist: String? = null,
        album: String? = null,
        coverArtUrl: String? = null,
        url: String? = null,
        timestamp: Long = 0L,
    ) {
        val intent =
            Intent(ACTION_STATE_CHANGED).apply {
                setPackage("com.android.settings")
                putExtra(EXTRA_STATE, state)
                if (title != null) putExtra(EXTRA_TITLE, title)
                if (rawTitle != null) putExtra(EXTRA_RAW_TITLE, rawTitle)
                if (artist != null) putExtra(EXTRA_ARTIST, artist)
                if (album != null) putExtra(EXTRA_ALBUM, album)
                if (coverArtUrl != null) putExtra(EXTRA_COVER_ART, coverArtUrl)
                if (url != null) putExtra(EXTRA_URL, url)
                if (timestamp > 0L) putExtra(EXTRA_TIMESTAMP, timestamp)
            }
        context.sendBroadcastAsUser(intent, UserHandle.SYSTEM)
    }

    private fun saveToHistory(song: RecognizedSong, displayTitle: String, timestamp: Long) {
        scope.launch(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val existing =
                    Settings.Secure.getStringForUser(
                        resolver,
                        Settings.Secure.NOW_PLAYING_HISTORY,
                        UserHandle.USER_SYSTEM,
                    )
                val oldArray =
                    if (!existing.isNullOrBlank()) {
                        try {
                            JSONArray(existing)
                        } catch (_: Exception) {
                            JSONArray()
                        }
                    } else {
                        JSONArray()
                    }

                var wasFavorite = false
                for (i in 0 until oldArray.length()) {
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (
                        (item.optString("title") == displayTitle ||
                            item.optString("title") == song.title) &&
                            item.optString("artist") == song.artist
                    ) {
                        wasFavorite = item.optBoolean("favorite", false)
                        break
                    }
                }

                val newArray = JSONArray()
                val newEntry =
                    JSONObject()
                        .put("title", displayTitle)
                        .put("rawTitle", song.title)
                        .put("artist", song.artist)
                        .put("album", song.album ?: "")
                        .put("coverArt", song.coverArtUrl ?: "")
                        .put("url", song.url ?: "")
                        .put("favorite", wasFavorite)
                        .put("timestamp", timestamp)
                newArray.put(newEntry)

                for (i in 0 until oldArray.length()) {
                    if (newArray.length() >= MAX_HISTORY_ITEMS) break
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (
                        i == 0 &&
                            (item.optString("title") == displayTitle ||
                                item.optString("title") == song.title) &&
                            item.optString("artist") == song.artist
                    ) {
                        continue
                    }
                    newArray.put(item)
                }

                Settings.Secure.putStringForUser(
                    resolver,
                    Settings.Secure.NOW_PLAYING_HISTORY,
                    newArray.toString(),
                    UserHandle.USER_SYSTEM,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save Now Playing history", e)
            }
        }
    }

    private fun isInCall(): Boolean =
        try {
            telecomManager?.isInCall == true
        } catch (_: SecurityException) {
            false
        }

    private fun removeHistoryTimestamps(timestamps: LongArray) {
        val tsSet = timestamps.toHashSet()
        scope.launch(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val existing =
                    Settings.Secure.getStringForUser(
                        resolver,
                        Settings.Secure.NOW_PLAYING_HISTORY,
                        UserHandle.USER_SYSTEM,
                    )
                if (existing.isNullOrBlank()) return@launch
                val oldArray = JSONArray(existing)
                val newArray = JSONArray()
                for (i in 0 until oldArray.length()) {
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (item.optLong("timestamp", -1L) !in tsSet) {
                        newArray.put(item)
                    }
                }
                Settings.Secure.putStringForUser(
                    resolver,
                    Settings.Secure.NOW_PLAYING_HISTORY,
                    newArray.toString(),
                    UserHandle.USER_SYSTEM,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to prune Now Playing history", e)
            }
        }
    }

    companion object {
        private const val TAG = "NowPlayingController"
        private const val ACTION_PIXEL_NOW_PLAYING_HISTORY =
            "com.google.android.apps.pixel.nowplaying.NOW_PLAYING_HISTORY"
        private const val ACTION_QUERY_LOCAL_TRACK =
            "com.android.systemui.nowplaying.QUERY_LOCAL_TRACK"
        const val ACTION_RECOGNIZE = "com.android.systemui.nowplaying.ACTION_RECOGNIZE"
        const val ACTION_SCREEN_OFF_POLL = "com.android.systemui.nowplaying.ACTION_SCREEN_OFF_POLL"
        const val ACTION_UPDATE_SETTINGS = "com.android.systemui.nowplaying.ACTION_UPDATE_SETTINGS"
        const val ACTION_STATE_CHANGED = "com.android.systemui.nowplaying.ACTION_STATE_CHANGED"

        const val EXTRA_CLEAR_HISTORY = "clear_history"
        const val EXTRA_REMOVE_TIMESTAMPS = "remove_timestamps"
        const val EXTRA_SETTING_ENABLED = "enabled"
        const val EXTRA_SETTING_LOCKSCREEN_BUTTON = "lockscreen_button"
        const val EXTRA_SETTING_AUTO_DETECT = "auto_detect"
        const val EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT = "screen_off_auto_detect"
        const val EXTRA_SETTING_MUSIC_APP = "music_app"
        const val EXTRA_SETTING_OFFSET_X = "offset_x"
        const val EXTRA_SETTING_OFFSET_Y = "offset_y"

        private const val MIN_OFFSET_X_DP = -120
        private const val MAX_OFFSET_X_DP = 120
        private const val MIN_OFFSET_Y_DP = -240
        private const val MAX_OFFSET_Y_DP = 160

        const val EXTRA_STATE = "state"
        const val EXTRA_TITLE = "title"
        const val EXTRA_RAW_TITLE = "raw_title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_COVER_ART = "cover_art"
        const val EXTRA_URL = "url"
        const val EXTRA_TIMESTAMP = "timestamp"

        const val STATE_IDLE = "idle"
        const val STATE_LISTENING = "listening"
        const val STATE_FOUND = "found"
        const val STATE_NOT_FOUND = "not_found"

        private const val REQUEST_CODE_RECOGNIZE = 9101
        private const val REQUEST_CODE_OPEN_SONG = 9102
        private const val REQUEST_CODE_SCREEN_OFF_POLL = 9103
        private const val RESULT_TTL_MS = 7_000L
        private const val NO_MATCH_TTL_MS = 3_500L
        private const val AUTO_DETECT_DELAY_MS = 800L
        private const val AUTO_DETECT_COOLDOWN_MS = 60_000L
        private const val MEDIA_HISTORY_DEBOUNCE_MS = 1_500L
        private const val SCREEN_OFF_INITIAL_DELAY_MS = 30_000L
        private const val WAKELOCK_TIMEOUT_MS = 10_000L
        private const val PROXIMITY_CHECK_TIMEOUT_MS = 400L
        private val SCREEN_OFF_BACKOFF_STEPS_MS =
            longArrayOf(90_000L, 90_000L, 180_000L, 180_000L, 300_000L, 300_000L)
        private const val MAX_HISTORY_ITEMS = 50
        private val NON_MUSIC_EXACT_PACKAGES =
            setOf(
                "com.twitter.android",
                "com.x.android",
                "com.google.android.youtube",
                "app.revanced.android.youtube",
                "app.rvx.android.youtube",
                "com.android.chrome",
                "com.sec.android.app.sbrowser",
                "org.videolan.vlc",
                "com.whatsapp",
                "com.whatsapp.w4b",
            )
        private val NON_MUSIC_PREFIXES =
            listOf(
                "com.chrome.",
                "com.brave.",
                "org.mozilla.",
                "com.microsoft.emmx",
                "com.opera.",
                "com.kiwibrowser.",
                "com.vivaldi.",
                "com.duckduckgo.",
                "com.ucmobile.",
                "com.instagram.",
                "com.zhiliaoapp.musically",
                "com.ss.android.ugc.",
                "com.facebook.",
                "com.reddit.",
                "org.telegram.",
                "tw.nekomimi.nekogram",
                "xyz.nextalone.nagram",
                "com.netflix.",
                "com.mxtech.",
                "com.bilibili.",
                "tv.twitch.",
                "com.disney.",
                "com.amazon.avod.",
            )
        private val KNOWN_MUSIC_EXACT_PACKAGES =
            setOf(
                "com.spotify.music",
                "com.spotify.lite",
                "com.google.android.apps.youtube.music",
                "app.revanced.android.apps.youtube.music",
                "app.rvx.android.apps.youtube.music",
                "com.apple.android.music",
                "com.soundcloud.android",
                "deezer.android.app",
                "com.amazon.mp3",
                "com.aspiro.tidal",
                "com.maxmpz.audioplayer",
                "in.krosbits.musicolet",
                "com.miui.player",
                "com.sec.android.app.music",
                "com.sonyericsson.music",
                "com.foobar2000.foobar2000",
                "com.aimp.player",
                "org.oxycblt.auxio",
                "com.netease.cloudmusic",
                "com.tencent.qqmusic",
                "com.qobuz.music",
                "com.bandcamp.android",
                "com.plexapp.plexamp",
            )
        private val KNOWN_MUSIC_KEYWORDS =
            listOf(
                "rimusic",
                "metrolist",
                "outertune",
                "innertune",
                "symfonium",
                "gramophone",
                "blackplayer",
                "hibymusic",
                "saltplayer",
                "namida",
                "poweramp",
                "joox",
                "resso",
                "anghami",
                "audiomack",
            )
    }
}
