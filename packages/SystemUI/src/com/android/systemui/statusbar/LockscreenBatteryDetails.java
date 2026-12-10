/*
 * Copyright (C) 2026 The ArcvelleOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.statusbar;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Drawable;
import android.os.BatteryManager;
import android.os.IThermalService;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.Temperature;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;

import com.android.systemui.res.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Battery-side measurements. Read services only from the background executor. */
final class LockscreenBatteryDetails {
    private LockscreenBatteryDetails() {}

    static final class Ambient {
        final String battery;
        final String cpu;

        Ambient(String battery, String cpu) {
            this.battery = battery;
            this.cpu = cpu;
        }

        CharSequence format(Context context, String level, boolean icons) {
            SpannableStringBuilder text = new SpannableStringBuilder();
            append(context, text, level, icons, R.drawable.ic_ambient_battery);
            if (!battery.isEmpty()) {
                text.append(" · ");
                append(context, text, battery, icons, R.drawable.ic_ambient_temperature);
            }
            if (!cpu.isEmpty()) {
                text.append(" · ");
                append(context, text, icons ? cpu : "CPU " + cpu, icons,
                        R.drawable.ic_ambient_cpu);
            }
            return text;
        }

        private static void append(Context context, SpannableStringBuilder text, String value,
                boolean icons, int drawable) {
            if (icons) {
                Drawable icon = context.getDrawable(drawable);
                if (icon != null) {
                    icon.setBounds(0, 0, icon.getIntrinsicWidth(), icon.getIntrinsicHeight());
                    int start = text.length();
                    text.append(" ");
                    text.setSpan(new ImageSpan(icon), start, start + 1,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            text.append(value);
        }
    }

    static Ambient ambient(Context context, boolean includeCpu) {
        String battery = "";
        try {
            Intent intent = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent != null && intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) {
                int value = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (value != Integer.MIN_VALUE) battery = degrees(value / 10f);
            }
        } catch (RuntimeException unavailable) {
            // The battery level is still usable.
        }
        return new Ambient(battery, includeCpu ? cpuTemperature() : "");
    }

    private static String degrees(float value) {
        return String.format(Locale.getDefault(), "%.0f °C", value);
    }

    private static String cpuTemperature() {
        try {
            IThermalService thermal = IThermalService.Stub.asInterface(
                    ServiceManager.checkService(Context.THERMAL_SERVICE));
            if (thermal == null) return "";
            Temperature[] values = thermal.getCurrentTemperaturesWithType(Temperature.TYPE_CPU);
            float max = Float.NEGATIVE_INFINITY;
            if (values != null) {
                for (Temperature t : values) {
                    if (t != null && t.getType() == Temperature.TYPE_CPU
                            && Float.isFinite(t.getValue())) max = Math.max(max, t.getValue());
                }
            }
            if (Float.isFinite(max)) return degrees(max);
        } catch (RemoteException | RuntimeException unavailable) {
            // The thermal HAL can omit CPU sensors or be unavailable during startup.
        }
        return "";
    }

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
