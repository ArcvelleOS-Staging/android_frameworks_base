/*
 * Copyright (C) 2023-2025 Paranoid Android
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

package com.android.internal.util;

import android.content.ContentResolver;
import android.content.Context;
import android.os.UserHandle;
import android.provider.Settings;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * @hide
 */
public class HideDeveloperStatusUtils {

    private Context mContext;
    private Set<String> mApps;
    private static final Set<String> SETTINGS_TO_HIDE = Set.of(
        Settings.Global.ADB_ENABLED,
        Settings.Global.ADB_WIFI_ENABLED,
        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    );

    public HideDeveloperStatusUtils(Context context) {
        mContext = context;
        mApps = getApps(context.getContentResolver());
    }

    public static boolean isTargetSetting(String name) {
        return name != null && SETTINGS_TO_HIDE.contains(name);
    }

    public static boolean isPackageHidden(String hiddenApps, String packageName) {
        if (hiddenApps == null || hiddenApps.isEmpty() || packageName == null || packageName.isEmpty()) {
            return false;
        }
        return parseApps(hiddenApps).contains(packageName);
    }

    public static boolean shouldHideDevStatus(ContentResolver cr, String packageName, String name) {
        if (cr == null || packageName == null || !isTargetSetting(name)) {
            return false;
        }
        return getApps(cr).contains(packageName);
    }

    private static Set<String> parseApps(String apps) {
        Set<String> result = new HashSet<>();
        if (apps == null || apps.isEmpty()) {
            return result;
        }
        for (String pkg : apps.split(",")) {
            if (!pkg.isEmpty()) {
                result.add(pkg);
            }
        }
        return result;
    }

    private static Set<String> getApps(ContentResolver cr) {
        String apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_DEVELOPER_STATUS);
        return parseApps(apps);
    }

    public void addApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        mApps.add(packageName);
        Settings.Secure.putString(mContext.getContentResolver(),
                Settings.Secure.HIDE_DEVELOPER_STATUS, String.join(",", mApps));
    }

    public void removeApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        mApps.remove(packageName);
        Settings.Secure.putString(mContext.getContentResolver(),
                Settings.Secure.HIDE_DEVELOPER_STATUS, String.join(",", mApps));
    }

    public Set<String> getApps() {
        return mApps;
    }

    public void setApps(Set<String> apps) {
        mApps = apps;
    }
}
