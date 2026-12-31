/*
 * Copyright (C) 2026 VoltageOS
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

package com.android.systemui.voltage;

/**
 * Observed charging time and positive charge deltas. All calls run on the background handler.
 * Only completed charging intervals count. A pause breaks the baseline for both counters.
 */
final class BatteryChargeSession {
    static final class Bucket {
        long durationMs;
        int percent;
        long chargeUah;
    }

    final Bucket screenOn = new Bucket();
    final Bucket screenOff = new Bucket();
    private boolean mCharging;
    private long mLastTime;
    private int mLastLevel = -1;
    private long mLastCharge = -1;
    private boolean mHasLevel = true;
    private boolean mHasCounter = true;

    void update(long now, boolean screenWasOn, boolean charging, int level, long chargeUah) {
        if (mCharging) {
            final Bucket bucket = screenWasOn ? screenOn : screenOff;
            bucket.durationMs += Math.max(0, now - mLastTime);
            if (level < 0 || mLastLevel < 0) {
                mHasLevel = false;
            } else if (level > mLastLevel) {
                bucket.percent += level - mLastLevel;
                mLastLevel = level;
            }
            if (chargeUah <= 0 || mLastCharge <= 0) {
                mHasCounter = false;
            } else if (chargeUah > mLastCharge) {
                bucket.chargeUah += chargeUah - mLastCharge;
                mLastCharge = chargeUah;
            }
        } else if (charging) {
            mLastLevel = level;
            mLastCharge = chargeUah;
        }
        mLastTime = now;
        mCharging = charging;
    }

    boolean hasLevel() {
        return mHasLevel && mLastLevel >= 0;
    }

    boolean hasCounter() {
        return mHasCounter && mLastCharge > 0;
    }
}
