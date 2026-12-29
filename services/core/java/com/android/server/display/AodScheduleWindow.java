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

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.regex.Pattern;

/** Resolves local wall times for one schedule, including overnight and DST changes. */
final class AodScheduleWindow {
    private static final String TIME = "([01][0-9]|2[0-3]):[0-5][0-9]";
    private static final Pattern TIMES = Pattern.compile(TIME + "," + TIME);

    final boolean active;
    final long nextChange;

    private AodScheduleWindow(boolean active, long nextChange) {
        this.active = active;
        this.nextChange = nextChange;
    }

    static AodScheduleWindow resolve(ZonedDateTime now, int mode, String times,
            LocalTime sunset, LocalTime sunrise) {
        if (mode < 1 || mode > 4) return null;
        if (times == null || !TIMES.matcher(times).matches()) times = "20:00,07:00";
        LocalTime start = mode == 1 || mode == 3 ? sunset : LocalTime.parse(times.substring(0, 5));
        LocalTime end = mode == 1 || mode == 4 ? sunrise : LocalTime.parse(times.substring(6));
        if (start == null || end == null || start.equals(end)) return null;

        LocalDate today = now.toLocalDate();
        ZoneId zone = now.getZone();
        boolean overnight = end.isBefore(start);
        for (int offset = -1; offset <= 2; offset++) {
            LocalDate day = today.plusDays(offset);
            ZonedDateTime from = day.atTime(start).atZone(zone);
            ZonedDateTime to = (overnight ? day.plusDays(1) : day).atTime(end).atZone(zone);
            // A missing hour at a clock change can swallow a short interval.
            if (!to.isAfter(from) || !to.isAfter(now)) continue;
            boolean active = !now.isBefore(from);
            return new AodScheduleWindow(active, (active ? to : from).toInstant().toEpochMilli());
        }
        return null;
    }
}
