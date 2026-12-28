/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.internal.util.lunaris;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.PatternMatcher;
import android.os.SystemProperties;

/** Weather choices shared by the lock screen and Launcher. @hide */
public final class SmartspaceWeather {
    public static final String LOCK_SETTING = "lock_screen_weather_provider";
    // Preserve the value used by existing Launcher installations.
    public static final String GOOGLE = "seraphix";
    public static final String OMNI = "omnijaws";
    private static final String GOOGLE_APP = "com.google.android.googlequicksearchbox";
    private static final ComponentName WIDGET = new ComponentName(GOOGLE_APP,
            "com.google.android.apps.gsa.staticplugins.smartspace.widget.SmartspaceWidgetProvider");

    public final boolean google;
    public final boolean omni;

    public SmartspaceWeather(Context context) {
        omni = OmniJawsClient.get().isOmniJawsServiceInstalled(context)
                && context.getPackageManager().resolveContentProvider(
                        OmniJawsClient.WEATHER_URI.getAuthority(), 0) != null;
        google = hasWidget(context);
    }

    private static boolean hasWidget(Context context) {
        try {
            AppWidgetManager widgets = context.getSystemService(AppWidgetManager.class);
            return widgets != null && widgets.getInstalledProvidersForPackage(
                    GOOGLE_APP, context.getUser()).stream()
                    .anyMatch(info -> WIDGET.equals(info.provider));
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            return false;
        }
    }

    public String resolve(String saved) {
        if (google && omni) {
            if (GOOGLE.equals(saved) || OMNI.equals(saved)) return saved;
            return "gapps".equals(SystemProperties.get("ro.aospa.build.flavor"))
                    ? GOOGLE : OMNI;
        }
        return google ? GOOGLE : omni ? OMNI : "";
    }

    public static IntentFilter packageFilter() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addDataScheme("package");
        filter.addDataSchemeSpecificPart(GOOGLE_APP, PatternMatcher.PATTERN_LITERAL);
        filter.addDataSchemeSpecificPart(OmniJawsClient.SERVICE_PACKAGE, PatternMatcher.PATTERN_LITERAL);
        return filter;
    }
}
