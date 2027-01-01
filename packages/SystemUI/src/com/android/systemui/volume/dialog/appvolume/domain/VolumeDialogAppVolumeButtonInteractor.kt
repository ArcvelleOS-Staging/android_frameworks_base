package com.android.systemui.volume.dialog.appvolume.domain

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.AudioSystem
import android.media.AudioPlaybackConfiguration.MUTED_BY_OP_CONTROL_AUDIO
import android.media.AudioPlaybackConfiguration.PLAYER_STATE_STARTED
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialog
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogVisibilityInteractor
import com.android.systemui.volume.dialog.shared.model.VolumeDialogVisibilityModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AppVolumeModel(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val volume: Float,
    val isMuted: Boolean
)

/** Exposes [VolumeDialogAppVolumeButtonViewModel]. */
@VolumeDialogScope
class VolumeDialogAppVolumeButtonInteractor
@Inject
constructor(
    @Application private val context: Context,
    @VolumeDialog private val coroutineScope: CoroutineScope,
    private val visibilityInteractor: VolumeDialogVisibilityInteractor,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val packageManager = context.packageManager

    private val _isExpanded = MutableStateFlow(false)
    val isExpanded: StateFlow<Boolean> = _isExpanded.asStateFlow()

    private val _activeAppVolumes = MutableStateFlow<List<AppVolumeModel>>(emptyList())
    val activeAppVolumes: StateFlow<List<AppVolumeModel>> = _activeAppVolumes.asStateFlow()
    private val sessionActivePackages = mutableSetOf<String>()
    private val appInfoCache = mutableMapOf<String, Pair<String, Drawable?>>()
    private var isDialogVisible = false
    var isDismissing = false
        private set
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val owner = ActivityManager.getCurrentUser()

    private fun mayControlApps(): Boolean =
        isDialogVisible && owner == ActivityManager.getCurrentUser() &&
            keyguard?.isKeyguardLocked == false && isSettingEnabled()

    init {
        coroutineScope.launch {
            visibilityInteractor.dialogVisibility.collect { model ->
                isDismissing = model is VolumeDialogVisibilityModel.Dismissed
                val visible = model is VolumeDialogVisibilityModel.Visible &&
                    !model.keyguardLocked && model.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE
                isDialogVisible = visible
                refreshAppVolumes()
            }
        }
    }

    private fun isSettingEnabled(): Boolean {
        return Settings.System.getIntForUser(
            context.contentResolver,
            Settings.System.SHOW_APP_VOLUME,
            0,
            UserHandle.USER_CURRENT
        ) == 1
    }

    private fun loadLabelAndIcon(pkg: String): Pair<String, Drawable?>? {
        appInfoCache[pkg]?.let { return it }
        val appInfo =
            try {
                packageManager.getApplicationInfoAsUser(pkg, 0, owner)
            } catch (e: PackageManager.NameNotFoundException) {
                return null
            } catch (e: SecurityException) {
                return null
            }
        return Pair(
                packageManager.getApplicationLabel(appInfo).toString(),
                packageManager.getApplicationIcon(appInfo),
            )
            .also { appInfoCache[pkg] = it }
    }

    private fun getHardeningMutedPackages(): Set<String> {
        val startedPlayersByUid =
            audioManager.activePlaybackConfigurations
                .filter { it.playerState == PLAYER_STATE_STARTED }
                .groupBy { it.clientUid }
        val mutedPackages = mutableSetOf<String>()
        val otherPackages = mutableSetOf<String>()

        for ((uid, players) in startedPlayersByUid) {
            val packages = packageManager.getPackagesForUid(uid) ?: continue
            val mutedByHardening = players.all { (it.mutedBy and MUTED_BY_OP_CONTROL_AUDIO) != 0 }
            if (packages.size == 1 && mutedByHardening) {
                mutedPackages.add(packages[0])
            } else {
                // Shared UIDs are ambiguous, and a package can play from multiple profiles.
                otherPackages.addAll(packages)
            }
        }
        return mutedPackages - otherPackages
    }

    private fun clearSession() {
        sessionActivePackages.clear()
        appInfoCache.clear()
        _activeAppVolumes.value = emptyList()
        _isExpanded.value = false
    }

    fun refreshAppVolumes(): Boolean {
        if (!mayControlApps()) {
            clearSession()
            return false
        }
        val list = mutableListOf<AppVolumeModel>()
        val seenPackages = mutableSetOf<String>()
        val appVolumes = audioManager.listAppVolumes()
        // A package can have a paused track and a playing track in the same snapshot.
        // Prefer the playing track even when the package was seen on a previous refresh.
        val playing = appVolumes.filter { it.isActive }.mapTo(mutableSetOf()) { it.packageName }
        val mutedPackages =
            if (playing.isNotEmpty() || sessionActivePackages.isNotEmpty()) {
                getHardeningMutedPackages()
            } else {
                emptySet()
            }
        sessionActivePackages.removeAll(mutedPackages)

        for (av in appVolumes) {
            val pkg = av.packageName
            if (pkg.isNullOrBlank() || pkg in mutedPackages || (!av.isActive && pkg in playing)) continue
            if (av.isActive) sessionActivePackages.add(pkg)
            if (pkg in sessionActivePackages && seenPackages.add(pkg)) {
                val (label, icon) = loadLabelAndIcon(pkg) ?: continue
                list.add(
                    AppVolumeModel(
                        packageName = pkg,
                        label = label,
                        icon = icon,
                        volume = av.volume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
                        isMuted = av.isMuted
                    )
                )
            }
        }
        // AudioFlinger may enumerate players in a new order on a refresh.
        // Keep surviving controls in place and append newcomers after them.
        val prior = _activeAppVolumes.value.mapIndexed { index, app ->
            app.packageName to index
        }.toMap()
        _activeAppVolumes.value = list.sortedBy { prior[it.packageName] ?: Int.MAX_VALUE }
        if (list.isEmpty()) {
            _isExpanded.value = false
        }
        return list.isNotEmpty()
    }

    val isVisible: StateFlow<Boolean> =
        callbackFlow {
            val handler = Handler(Looper.getMainLooper())
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    trySend(refreshAppVolumes())
                }
            }
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SHOW_APP_VOLUME),
                false,
                observer,
                UserHandle.USER_CURRENT
            )
            val job = coroutineScope.launch {
                while (true) {
                    if (isDialogVisible) trySend(refreshAppVolumes())
                    delay(1000)
                }
            }
            awaitClose {
                job.cancel()
                context.contentResolver.unregisterContentObserver(observer)
            }
        }
            .stateIn(coroutineScope, SharingStarted.Eagerly, refreshAppVolumes())

    /** The arrow always expands the system streams. Refresh the Apps shortcut on entry. */
    fun showSystemStreams() {
        _isExpanded.value = false
        refreshAppVolumes()
    }

    fun onButtonClicked() {
        if (_isExpanded.value) {
            _isExpanded.value = false
            return
        }
        refreshAppVolumes()
        if (_activeAppVolumes.value.isNotEmpty()) {
            _isExpanded.value = !_isExpanded.value
        }
    }

    fun setAppVolume(packageName: String, volume: Float) {
        if (!volume.isFinite() || !_isExpanded.value) return
        if (!mayControlApps()) {
            clearSession()
            return
        }
        val current = _activeAppVolumes.value.firstOrNull { it.packageName == packageName } ?: return
        val clamped = volume.coerceIn(0f, 1f)
        if (current.volume == clamped && !current.isMuted) return
        // Persist the requested level before lifting a user mute. Never restore stale loud audio.
        if (audioManager.setAppVolume(packageName, clamped) != AudioSystem.SUCCESS) {
            refreshAppVolumes()
            return
        }
        val unmute = current.isMuted && clamped > 0f
        if (unmute && audioManager.setAppMute(packageName, false) != AudioSystem.SUCCESS) {
            refreshAppVolumes()
            return
        }
        _activeAppVolumes.update { list ->
            list.map {
                if (it.packageName == packageName) {
                    it.copy(volume = clamped, isMuted = current.isMuted && !unmute)
                } else it
            }
        }
    }

    fun onUserInteraction() {
        visibilityInteractor.resetDismissTimeout()
    }
}
