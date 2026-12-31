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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.android.settingslib.fuelgauge.BatteryInfoFormatter;

import org.junit.Test;

import java.util.Locale;

public final class BatteryChargeSessionTest {
    @Test
    public void rateWaitsForAMinuteAndAValidCapacity() {
        assertEquals("–", BatteryInfoFormatter.formatDischargeRatePct(10, 59_999, 4000));
        assertEquals("–", BatteryInfoFormatter.formatDischargeRatePct(10, 60_000, 0));
        assertEquals("–", BatteryInfoFormatter.formatDischargeRate(1, 1000));
        assertEquals(String.format(Locale.getDefault(), "%.1f%%/h", 2.5),
                BatteryInfoFormatter.formatDischargeRatePct(100, 3_600_000, 4000));
    }

    @Test
    public void wattsUseTheMagnitudeOfBatteryCurrent() {
        assertEquals(String.format(Locale.getDefault(), "%.1f W", 2d),
                BatteryInfoFormatter.formatPower(-500, 4000));
        assertEquals(BatteryInfoFormatter.formatPower(-500, 4000),
                BatteryInfoFormatter.formatPower(500, 4000));
    }

    @Test
    public void repeatedReadingsDoNotDoubleCountCharge() {
        BatteryChargeSession session = new BatteryChargeSession();
        session.update(1000, true, true, 54, 1500000);
        session.update(2000, true, true, 55, 1501100);
        session.update(2000, true, true, 55, 1501100);
        session.update(3000, true, true, 54, 1500900);
        session.update(4000, true, true, 55, 1501100);
        assertEquals(1, session.screenOn.percent);
        assertEquals(1100L, session.screenOn.chargeUah);
        assertEquals(3000L, session.screenOn.durationMs);
    }

    @Test
    public void pausesAndFullTimeDoNotCount() {
        BatteryChargeSession session = new BatteryChargeSession();
        session.update(0, true, true, 42, 1000000);
        session.update(2000, true, false, 43, 1001500);
        session.update(10000, false, false, 42, 1001200);
        session.update(15000, false, true, 42, 1001200);
        session.update(16000, false, false, 43, 1001800);
        session.update(30000, true, false, 43, 1001800);
        assertEquals(2000L, session.screenOn.durationMs);
        assertEquals(1000L, session.screenOff.durationMs);
        assertEquals(1, session.screenOn.percent);
        assertEquals(1, session.screenOff.percent);
        assertEquals(1500L, session.screenOn.chargeUah);
        assertEquals(600L, session.screenOff.chargeUah);
    }

    @Test
    public void subMilliampHoursStayWithTheirScreenBucket() {
        BatteryChargeSession session = new BatteryChargeSession();
        session.update(100, true, true, 10, 500000);
        session.update(200, true, true, 10, 500750);
        session.update(400, false, true, 11, 501300);
        assertTrue(session.hasCounter());
        assertEquals(750L, session.screenOn.chargeUah);
        assertEquals(550L, session.screenOff.chargeUah);
        assertEquals(1, session.screenOff.percent);
    }

    @Test
    public void missingRawReadingsDoNotCreateAZeroOrAGiantJump() {
        BatteryChargeSession session = new BatteryChargeSession();
        session.update(100, true, true, 80, Long.MIN_VALUE);
        session.update(200, true, true, -1, 500000);
        session.update(300, true, true, 81, 500001);
        assertFalse(session.hasCounter());
        assertFalse(session.hasLevel());
        assertEquals(200L, session.screenOn.durationMs);
    }
}
