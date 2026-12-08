/* SPDX-License-Identifier: Apache-2.0 */

package com.android.systemui.statusbar.pipeline.ims.ui

import android.content.Context
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_LTE
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_NR
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.res.R
import com.android.systemui.statusbar.pipeline.airplane.domain.interactor.AirplaneModeInteractor
import com.android.systemui.statusbar.pipeline.ims.data.model.ImsIconModel
import com.android.systemui.statusbar.pipeline.ims.data.model.ImsStateModel
import com.android.systemui.statusbar.pipeline.ims.data.repository.CommonImsRepository
import com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MobileIconsInteractor
import com.android.systemui.statusbar.pipeline.shared.data.model.ConnectivitySlot
import com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepository
import com.android.systemui.statusbar.systemstatusicons.SystemStatusIconsInCompose
import dagger.Lazy
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Shared by the view and Compose status bars. Keep the existing per-SIM HD badge in classic mode.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class ImsStatusBarIcons
@Inject
constructor(
    context: Context,
    ims: CommonImsRepository,
    mobile: Lazy<MobileIconsInteractor>,
    connectivity: ConnectivityRepository,
    airplane: AirplaneModeInteractor,
    @Application scope: CoroutineScope,
) {
    private val sharing = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)
    private val useVo5g = context.resources.getBoolean(R.bool.config_useVo5gIcon)
    private val icons =
        ims.imsIconState
            .flatMapLatest { prefs ->
                val compose = SystemStatusIconsInCompose.isEnabled
                val separateIcons = prefs.detailed || compose
                if (!prefs.showHdIcon && !(separateIcons && prefs.showVowifiIcon)) {
                    flowOf(CallingIcons())
                } else {
                    combine(
                        ims.imsStates,
                        if (separateIcons) flowOf(false) else mobile.get().isStackable,
                        connectivity.forceHiddenSlots,
                        airplane.isAirplaneMode,
                    ) { states, stacked, hidden, airplaneMode ->
                        callingIcons(
                            context,
                            states,
                            prefs,
                            stacked,
                            compose,
                            !airplaneMode && ConnectivitySlot.MOBILE !in hidden,
                            ConnectivitySlot.WIFI !in hidden,
                            useVo5g,
                        )
                    }
                }
            }
            .stateIn(scope, sharing, CallingIcons())

    val slots =
        listOf(
            context.getString(com.android.internal.R.string.status_bar_volte) to
                icons.map { it.lte }.stateIn(scope, sharing, null),
            context.getString(com.android.internal.R.string.status_bar_vonr) to
                icons.map { it.nr }.stateIn(scope, sharing, null),
            context.getString(com.android.internal.R.string.status_bar_vowifi) to
                icons.map { it.wifi }.stateIn(scope, sharing, null),
        )
}

internal data class CallingIcons(
    val lte: Icon.Resource? = null,
    val nr: Icon.Resource? = null,
    val wifi: Icon.Resource? = null,
)

internal fun callingIcons(
    context: Context,
    states: List<ImsStateModel>,
    prefs: ImsIconModel,
    stacked: Boolean,
    compose: Boolean,
    mobileVisible: Boolean,
    wifiVisible: Boolean,
    useVo5g: Boolean,
): CallingIcons {
    val voice = states.filter { it.slotIndex >= 0 && it.isHdVoiceCapable() }
    val cellular = mobileVisible && prefs.showHdIcon
    val wifi = wifiVisible && prefs.showVowifiIcon

    fun badge(tech: Int, label: Int, single: Int, sim1: Int, sim2: Int, dual: Int): Icon.Resource? {
        val slots = voice.filter { it.registrationTech == tech }.map { it.slotIndex }.toSet()
        if (slots.isEmpty()) return null
        if (states.size != 2 || slots.any { it > 1 }) {
            return Icon.Resource(single, ContentDescription.Resource(label))
        }
        val name = context.getString(label)
        if (slots.size == 2) {
            return Icon.Resource(
                dual,
                ContentDescription.Loaded(
                    context.getString(R.string.status_bar_calling_dual_sim, name)
                ),
            )
        }
        val slot = slots.single()
        return Icon.Resource(
            if (slot == 0) sim1 else sim2,
            ContentDescription.Loaded(
                context.getString(R.string.status_bar_calling_sim, name, slot + 1)
            ),
        )
    }

    if (!prefs.detailed) {
        // Stacking removes the individual mobile views. Compose also lacks the inline HD badge.
        val showHd =
            cellular &&
                (stacked || compose) &&
                voice.any { !it.isVoWifiAvailable() || !prefs.showVowifiIcon }
        return CallingIcons(
            lte =
                if (showHd)
                    Icon.Resource(
                        R.drawable.ic_hd_calling,
                        ContentDescription.Resource(R.string.status_bar_hd_calling),
                    )
                else null,
            wifi =
                if (wifi && compose)
                    badge(
                        REGISTRATION_TECH_IWLAN,
                        R.string.status_bar_vowifi,
                        R.drawable.ic_vowifi,
                        R.drawable.ic_vowifi_one,
                        R.drawable.ic_vowifi_two,
                        R.drawable.ic_vowifi_dual,
                    )
                else null,
        )
    }

    return CallingIcons(
        lte =
            if (cellular)
                badge(
                    REGISTRATION_TECH_LTE,
                    R.string.status_bar_volte,
                    R.drawable.ic_nk_volte,
                    R.drawable.ic_nk_volte1,
                    R.drawable.ic_nk_volte2,
                    R.drawable.ic_nk_volte12,
                )
            else null,
        nr =
            when {
                !cellular -> null
                useVo5g ->
                    badge(
                        REGISTRATION_TECH_NR,
                        R.string.status_bar_vo5g,
                        R.drawable.ic_nk_vo5g,
                        R.drawable.ic_nk_vo5g1,
                        R.drawable.ic_nk_vo5g2,
                        R.drawable.ic_nk_vo5g12,
                    )
                else ->
                    badge(
                        REGISTRATION_TECH_NR,
                        R.string.status_bar_vonr,
                        R.drawable.ic_nk_vonr,
                        R.drawable.ic_nk_vonr1,
                        R.drawable.ic_nk_vonr2,
                        R.drawable.ic_nk_vonr12,
                    )
            },
        wifi =
            if (wifi)
                badge(
                    REGISTRATION_TECH_IWLAN,
                    R.string.status_bar_vowifi,
                    R.drawable.ic_nk_vowifi,
                    R.drawable.ic_nk_vowifi1,
                    R.drawable.ic_nk_vowifi2,
                    R.drawable.ic_nk_vowifi12,
                )
            else null,
    )
}
