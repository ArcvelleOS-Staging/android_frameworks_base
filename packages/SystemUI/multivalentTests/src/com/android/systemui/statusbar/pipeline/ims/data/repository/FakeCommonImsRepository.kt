/*
 * SPDX-FileCopyrightText: 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.statusbar.pipeline.ims.data.repository

import com.android.systemui.statusbar.pipeline.ims.data.model.ImsIconModel
import com.android.systemui.statusbar.pipeline.ims.data.model.ImsStateModel
import kotlinx.coroutines.flow.MutableStateFlow

/** Disconnected by default. Repeated lookups preserve each subscription's state. */
class FakeCommonImsRepository : CommonImsRepository {
    private val repositories = mutableMapOf<Int, ImsRepository>()
    override val imsStates = MutableStateFlow<List<ImsStateModel>>(emptyList())
    override val imsIconState = MutableStateFlow(ImsIconModel())

    override fun getRepoForSubId(subId: Int): ImsRepository =
        repositories.getOrPut(subId) { FakeImsRepository(subId) }

    private class FakeImsRepository(override val subId: Int) : ImsRepository {
        override val imsState = MutableStateFlow(ImsStateModel(subId = subId))
    }
}
