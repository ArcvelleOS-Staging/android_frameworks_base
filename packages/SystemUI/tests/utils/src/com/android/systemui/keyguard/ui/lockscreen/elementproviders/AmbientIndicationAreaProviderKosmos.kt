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

package com.android.systemui.keyguard.ui.lockscreen.elementproviders

import android.content.testableContext
import com.android.systemui.broadcast.broadcastDispatcher
import com.android.systemui.keyguard.domain.interactor.keyguardInteractor
import com.android.systemui.keyguard.ui.composable.elements.AmbientIndicationAreaProvider
import com.android.systemui.kosmos.Kosmos
import com.android.systemui.kosmos.applicationCoroutineScope
import com.android.systemui.kosmos.testDispatcher
import com.android.systemui.media.remedia.data.repository.mediaPipelineRepository
import com.android.systemui.plugins.activityStarter
import com.android.systemui.power.domain.interactor.powerInteractor
import com.android.systemui.user.domain.interactor.selectedUserInteractor
import com.android.systemui.util.settings.data.repository.secureSettingsForUserRepository

val Kosmos.ambientIndicationAreaProvider by
    Kosmos.Fixture {
        AmbientIndicationAreaProvider(
            testableContext,
            broadcastDispatcher,
            selectedUserInteractor,
            keyguardInteractor,
            activityStarter,
            applicationCoroutineScope,
            mediaPipelineRepository,
            secureSettingsForUserRepository,
            testDispatcher,
            powerInteractor,
        )
    }
