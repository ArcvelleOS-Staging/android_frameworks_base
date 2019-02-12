/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.statusbar;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Battery-side measurements. Read services only from the background executor. */
final class LockscreenBatteryDetails {
    private LockscreenBatteryDetails() {}

    static String charging(Context context) {
        try {
            BatteryManager battery = context.getSystemService(BatteryManager.class);
            Intent state = context.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (state == null || battery == null) return "";
            return formatCharging(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
                    state.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
                    state.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE));
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    static String formatCharging(int currentUa, int voltageMv, int tenthsC) {
        List<String> readings = new ArrayList<>();
        boolean current = currentUa != Integer.MIN_VALUE && currentUa != 0;
        // Some fuel gauges invert the sign. The controller checks charging state first.
        double amps = Math.abs((double) currentUa) / 1_000_000;
        double volts = voltageMv / 1000.0;
        Locale locale = Locale.getDefault();
        if (current && voltageMv > 0) {
            readings.add(String.format(locale, "%.1f W", amps * volts));
        }
        if (current) readings.add(String.format(locale, "%.0f mA", amps * 1000));
        if (voltageMv > 0) readings.add(String.format(locale, "%.2f V", volts));
        if (tenthsC != Integer.MIN_VALUE) {
            readings.add(String.format(locale, "%.1f °C", tenthsC / 10.0));
        }
        return String.join(" · ", readings);
    }
}
