/*
 * Copyright (C) 2019 The Android Open Source Project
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

package com.android.settingslib.net;

import android.content.Context;
import android.net.NetworkStats;
import android.net.NetworkTemplate;
import android.telephony.TelephonyManager;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Network filters used by the Quick Settings footer. */
public final class DataUsageUtils {
    private DataUsageUtils() {}

    public static NetworkTemplate getMobileTemplate(Context context, int subId) {
        TelephonyManager manager = context.getSystemService(TelephonyManager.class);
        if (manager == null) return null;
        TelephonyManager phone = manager.createForSubscriptionId(subId);
        String id = phone.getSubscriberId();
        // Do not attribute all mobile traffic to one SIM while it is being initialized.
        if (id == null || id.isEmpty()) return null;
        Set<String> ids = new HashSet<>();
        ids.add(id);
        String[] merged = phone.getMergedImsisFromGroup();
        if (merged != null && Arrays.asList(merged).contains(id)) {
            for (String value : merged) {
                if (value != null && !value.isEmpty()) ids.add(value);
            }
        }
        return new NetworkTemplate.Builder(NetworkTemplate.MATCH_CARRIER)
                .setSubscriberIds(ids)
                .setMeteredness(NetworkStats.METERED_YES)
                .build();
    }

    public static NetworkTemplate getWifiTemplate(String key) {
        NetworkTemplate.Builder builder = new NetworkTemplate.Builder(NetworkTemplate.MATCH_WIFI);
        if (key != null) builder.setWifiNetworkKeys(Set.of(key));
        return builder.build();
    }
}
