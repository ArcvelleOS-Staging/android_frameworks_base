// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.keyguard.data.quickaffordance

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.UserHandle
import com.android.systemui.ActivityIntentHelper
import com.android.systemui.animation.Expandable
import com.android.systemui.common.domain.interactor.PackageChangeInteractor
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.data.quickaffordance.KeyguardQuickAffordanceConfig.LockScreenState
import com.android.systemui.keyguard.data.quickaffordance.KeyguardQuickAffordanceConfig.OnTriggeredResult
import com.android.systemui.keyguard.data.quickaffordance.KeyguardQuickAffordanceConfig.PickerScreenState
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

/** A user-initiated song lookup, independent of the ambient detector and its microphone. */
@SysUISingleton
class MusicSearchQuickAffordanceConfig
@Inject
constructor(
    @param:ShadeDisplayAware private val context: Context,
    private val activityIntentHelper: ActivityIntentHelper,
    private val users: SelectedUserInteractor,
    packageChanges: PackageChangeInteractor,
    @param:Background private val backgroundDispatcher: CoroutineDispatcher,
) : KeyguardQuickAffordanceConfig {
    override val key = BuiltInKeyguardQuickAffordanceKeys.MUSIC_SEARCH
    override val pickerIconResourceId = R.drawable.ic_music_note

    override fun pickerName() = context.getString(R.string.keyguard_identify_song)

    @OptIn(ExperimentalCoroutinesApi::class)
    override val lockScreenState: Flow<LockScreenState> =
        users.selectedUser
            .flatMapLatest { user ->
                packageChanges.packageChanged(UserHandle.of(user))
                    .map { Unit }
                    .onStart { emit(Unit) }
                    .map { searchIntent(user) != null }
            }
            .distinctUntilChanged()
            .map { available ->
                if (available) {
                    LockScreenState.Visible(
                        icon = Icon.Resource(
                            pickerIconResourceId,
                            ContentDescription.Resource(R.string.keyguard_identify_song),
                        )
                    )
                } else LockScreenState.Hidden
            }
            .flowOn(backgroundDispatcher)

    override suspend fun getPickerScreenState(): PickerScreenState =
        withContext(backgroundDispatcher) {
            if (searchIntent(users.getSelectedUserId()) != null) PickerScreenState.Default()
            else PickerScreenState.UnavailableOnDevice
        }

    override fun onTriggered(expandable: Expandable?): OnTriggeredResult {
        val intent =
            searchIntent(users.getSelectedUserId()) ?: return OnTriggeredResult.Handled(false)
        return OnTriggeredResult.StartActivity(intent, canShowWhileLocked = false)
    }

    private fun searchIntent(user: Int): Intent? {
        val intent = Intent("com.google.android.googlequicksearchbox.MUSIC_SEARCH")
        val target =
            try {
                activityIntentHelper.getTargetActivityInfo(intent, user, false)
            } catch (_: SecurityException) {
                null
            } ?: return null
        if (
            !target.exported || !target.enabled || !target.applicationInfo.enabled ||
                target.permission != null ||
                target.applicationInfo.flags and ApplicationInfo.FLAG_SUSPENDED != 0
        ) return null
        return intent.setClassName(target.packageName, target.name)
    }
}
