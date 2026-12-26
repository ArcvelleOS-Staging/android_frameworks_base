/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.settingslib;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.UserHandle;
import android.util.Base64;

import androidx.annotation.Nullable;

/** The bundled companion uses a different protocol and signing key from the Play app. */
public final class PixelNowPlaying {
    public static final String PACKAGE = "com.google.android.apps.pixel.nowplaying";
    private static final String FEATURE = "co.arcvelle.feature.PIXEL_NOW_PLAYING";
    private static final byte[] CERT = Base64.decode(
            "m5nadwiD6QLg9NC8P0e8SrcdB5lzHVtv8ISuoc3lZ/M=", Base64.DEFAULT);

    private PixelNowPlaying() {}

    public static boolean isSupported(Context context) {
        return UserHandle.myUserId() == UserHandle.USER_SYSTEM
                && context.getPackageManager().hasSystemFeature(FEATURE);
    }

    @Nullable
    public static Intent launchIntent(Context context) {
        if (!isSupported(context)) return null;
        final PackageManager pm = context.getPackageManager();
        try {
            if (!pm.getApplicationInfo(PACKAGE, PackageManager.MATCH_SYSTEM_ONLY).enabled
                    || !pm.hasSigningCertificate(PACKAGE, CERT, PackageManager.CERT_INPUT_SHA256)) {
                return null;
            }
            final Intent intent = pm.getLaunchIntentForPackage(PACKAGE);
            return intent != null && intent.getComponent() != null
                    && PACKAGE.equals(intent.getComponent().getPackageName()) ? intent : null;
        } catch (PackageManager.NameNotFoundException | SecurityException e) {
            return null;
        }
    }
}
