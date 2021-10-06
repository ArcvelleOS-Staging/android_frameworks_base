// SPDX-License-Identifier: Apache-2.0

package com.android.systemui.qs.tileimpl;

import android.app.KeyguardManager;
import android.content.Context;
import android.provider.Settings;

import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.qs.QSHost;

import java.util.Set;

/** Shared by QSTileImpl and the new tile adapter, including the dual shade. */
public final class QsTileLockscreenPolicy {
    private static final Set<String> SENSITIVE = Set.of(
            "airplane", "battery", "bt", "cell", "saver", "hotspot",
            "internet", "nfc", "rotation", "wifi", "work");

    private QsTileLockscreenPolicy() {}

    public static boolean needsUnlock(Context context, String spec, int user) {
        if (spec == null || !SENSITIVE.contains(spec)) return false;
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceLocked(user)
                && Settings.Secure.getIntForUser(context.getContentResolver(),
                        "qstile_requires_unlocking", 0, user) != 0;
    }

    /** Never replay a deferred action for a different user or after relocking. */
    public static boolean defer(QSHost host, ActivityStarter starter, String spec,
            int user, Runnable action) {
        Context context = host.getContext();
        if (!needsUnlock(context, spec, user)) return false;
        starter.postQSRunnableDismissingKeyguard(() -> {
            KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
            if (host.getUserId() == user && keyguard != null && !keyguard.isDeviceLocked(user)) {
                action.run();
            }
        });
        return true;
    }
}
