/*
 * Copyright (C) 2021 Yet Another AOSP Project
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
package com.android.server.display;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.display.AmbientDisplayConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings.Secure;

import com.android.server.SystemService;
import com.android.server.twilight.TwilightListener;
import com.android.server.twilight.TwilightManager;
import com.android.server.twilight.TwilightState;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** Runs the foreground user's display schedule on the system server main thread. */
public final class AutoAODService extends SystemService {
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ContentResolver mResolver;
    private final AlarmManager mAlarm;
    private final AmbientDisplayConfiguration mConfig;
    private TwilightManager mTwilight;
    private boolean mWatchingTwilight;
    private boolean mReady;
    private int mUser = -1;
    private Boolean mPreviousState;

    private final TwilightListener mListener = state -> refresh(false);
    private final AlarmManager.OnAlarmListener mBoundary = () -> refresh(false);
    private final ContentObserver mObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange) {
            refresh(true);
        }
    };

    public AutoAODService(Context context) {
        super(context);
        mResolver = context.getContentResolver();
        mAlarm = context.getSystemService(AlarmManager.class);
        mConfig = new AmbientDisplayConfiguration(context);
    }

    @Override
    public void onStart() {}

    @Override
    public void onBootPhase(int phase) {
        if (phase != PHASE_BOOT_COMPLETED) return;
        mTwilight = getLocalService(TwilightManager.class);
        mReady = true;
        IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        getContext().registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                refresh(false);
            }
        }, filter);
        selectUser(ActivityManager.getCurrentUser());
    }

    @Override
    public void onUserSwitching(TargetUser from, TargetUser to) {
        mHandler.post(() -> {
            if (mReady) selectUser(to.getUserIdentifier());
        });
    }

    private void selectUser(int user) {
        if (mUser == user) return;
        if (mUser >= 0) mResolver.unregisterContentObserver(mObserver);
        mUser = user;
        mResolver.registerContentObserver(Secure.getUriFor(Secure.DOZE_ALWAYS_ON_AUTO_MODE),
                false, mObserver, user);
        mResolver.registerContentObserver(Secure.getUriFor(Secure.DOZE_ALWAYS_ON_AUTO_TIME),
                false, mObserver, user);
        refresh(true);
    }


    private void refresh(boolean scheduleChanged) {
        mAlarm.cancel(mBoundary);
        int mode = Secure.getIntForUser(mResolver, Secure.DOZE_ALWAYS_ON_AUTO_MODE, 0, mUser);
        boolean enabled = mode >= 1 && mode <= 4 && mConfig.alwaysOnAvailableForUser(mUser);
        boolean useTwilight = enabled && mode != 2 && mTwilight != null;
        if (useTwilight != mWatchingTwilight) {
            if (useTwilight) {
                mTwilight.registerListener(mListener, mHandler);
            } else {
                mTwilight.unregisterListener(mListener);
            }
            mWatchingTwilight = useTwilight;
        }
        if (!enabled) {
            mPreviousState = null;
            return;
        }

        ZonedDateTime now = ZonedDateTime.now();
        ZoneId zone = now.getZone();
        TwilightState state = useTwilight ? mTwilight.getLastTwilightState() : null;
        if (mode != 2 && state == null) {
            mPreviousState = null;
            return;
        }
        String times = Secure.getStringForUser(mResolver, Secure.DOZE_ALWAYS_ON_AUTO_TIME, mUser);
        AodScheduleWindow window = AodScheduleWindow.resolve(now, mode, times,
                state == null ? null : localTime(state.sunsetTimeMillis(), zone),
                state == null ? null : localTime(state.sunriseTimeMillis(), zone));
        if (window == null) {
            mPreviousState = null;
            return;
        }

        // TwilightManager already wakes for sunrise and sunset.
        if (mode == 2 || (mode == 3 && window.active) || (mode == 4 && !window.active)) {
            mAlarm.setExact(AlarmManager.RTC_WAKEUP, window.nextChange,
                    "AutoAODService", mBoundary, mHandler);
        }
        // Keep manual changes until the next boundary. SystemUI observes DOZE_ALWAYS_ON.
        if (!scheduleChanged && mPreviousState != null && mPreviousState == window.active) return;
        int value = window.active ? 1 : 0;
        if (Secure.getIntForUser(mResolver, Secure.DOZE_ALWAYS_ON, -1, mUser) == value
                || Secure.putIntForUser(mResolver, Secure.DOZE_ALWAYS_ON, value, mUser)) {
            mPreviousState = window.active;
        }
    }

    private static LocalTime localTime(long millis, ZoneId zone) {
        return Instant.ofEpochMilli(millis).atZone(zone).toLocalTime();
    }
}
