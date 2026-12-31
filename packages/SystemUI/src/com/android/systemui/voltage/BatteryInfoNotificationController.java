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

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.BatteryManager;
import android.os.BatterySummaryStats;
import android.os.BatteryStatsManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;

import com.android.settingslib.Utils;
import com.android.settingslib.fuelgauge.BatteryInfoFormatter;
import com.android.systemui.CoreStartable;
import com.android.systemui.res.R;
import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.settings.UserTracker;
import com.android.systemui.statusbar.policy.BatteryController;

import java.util.ArrayList;
import java.util.List;

import javax.inject.Inject;

@SysUISingleton
public class BatteryInfoNotificationController implements CoreStartable {

    private static final String CHANNEL_ID = "battery_info_stats";
    private static final int NOTIF_ID = 0x560000BA;
    private static final String SETTINGS_PACKAGE = "com.android.settings";
    private static final String SHOW_DETAILS = "battery_info_notification_details";
    private static final long POLL_INTERVAL_MS = 6_000;
    private static final long STATS_THROTTLE_MS = 10_000;
    private static final long MAX_PLAUSIBLE_MA = 30_000L;
    private static final long ESTIMATE_REFRESH_MS = 60_000;

    private final Context mContext;
    private final Handler mMainHandler;
    private final Handler mBgHandler;
    private final UserTracker mUserTracker;
    private NotificationManager mNotifManager;
    private Context mUserContext;
    private final UserTracker.Callback mUserCallback = new UserTracker.Callback() {
        @Override
        public void onUserChanged(int newUser, Context context) {
            updateUser();
        }
    };
    private final BatteryManager mBatteryManager;
    private final BatteryStatsManager mBatteryStatsManager;
    private final PowerManager mPowerManager;
    private final BatteryController mBatteryController;
    private final ContentObserver mSettingsObserver;

    private final int mCurrentSign;
    private final int mCurrentDivisor;

    // Mutable readings and session state are confined to mBgHandler.
    private int mVoltageMv;
    private int mTemperature = Integer.MIN_VALUE;
    private long mCurrentMa = Long.MIN_VALUE;
    private int mLevel = -1;
    private int mStatus = BatteryManager.BATTERY_STATUS_UNKNOWN;
    private int mPlugged = -1;
    private boolean mEnabled;
    private boolean mShowDetails;
    private boolean mScreenOn;
    private BatterySummaryStats mCachedStats;
    private String mCachedEstimate = "";
    private String mLastNotifText = "";
    private boolean mReceiverRegistered;
    private long mLastStatsFetch;
    private long mLastEstimate;
    private long mEstimateRequest;
    private BatteryChargeSession mChargeSession;
    private final Runnable mPublish = this::doRefreshNotification;

    private final Runnable mPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mEnabled || !mScreenOn) return;
            sample(false);
            mBgHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!mEnabled) return;
            final String action = intent.getAction();
            if (action == null) return;
            switch (action) {
                case Intent.ACTION_BATTERY_CHANGED:
                    readBattery(intent);
                    break;
                case Intent.ACTION_SCREEN_ON:
                case Intent.ACTION_SCREEN_OFF:
                    final boolean screenOn = Intent.ACTION_SCREEN_ON.equals(action);
                    if (mScreenOn == screenOn) return;
                    // Close the old bucket before switching to the next one.
                    sample(true);
                    mScreenOn = screenOn;
                    stopPolling();
                    if (screenOn) startPolling();
                    break;
                case Intent.ACTION_LOCALE_CHANGED:
                    invalidateEstimate();
                    createNotificationChannel();
                    sample(true);
                    break;
            }
        }
    };

    private void readBattery(Intent intent) {
        final int previousLevel = mLevel;
        final int previousPlug = mPlugged;
        final int previousStatus = mStatus;
        if (!intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
            intent = new Intent();
        }
        mVoltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        mTemperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        mLevel = readLevel(intent);
        mStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN);
        mPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        if (previousLevel != mLevel || previousPlug != mPlugged || previousStatus != mStatus) {
            invalidateEstimate();
        }
        sample(previousPlug != mPlugged);
    }

    private void invalidateEstimate() {
        ++mEstimateRequest;
        mLastEstimate = 0;
        mCachedEstimate = "";
    }

    private void requestEstimate(long now) {
        if (mPlugged != 0 || mLevel < 0
                || (mLastEstimate != 0 && now - mLastEstimate < ESTIMATE_REFRESH_MS)) return;
        mLastEstimate = now;
        final long request = ++mEstimateRequest;
        mMainHandler.post(() -> mBatteryController.getEstimatedTimeRemainingString(
                estimate -> mBgHandler.post(() -> {
                    if (!mEnabled || request != mEstimateRequest || mPlugged != 0) return;
                    mCachedEstimate = estimate != null ? estimate : "";
                    refreshNotification();
                })));
    }

    private void sample(boolean forceStats) {
        final long now = SystemClock.elapsedRealtime();
        mCurrentMa = mPlugged < 0 ? Long.MIN_VALUE : readCurrentMa();
        syncChargeSession();
        // Keep charge accounting continuous if the user expands the format mid-session.
        if (mShowDetails) requestEstimate(now);
        if (!mShowDetails || mPlugged != 0) {
            mCachedStats = null;
        } else if (forceStats || mLastStatsFetch == 0
                || now - mLastStatsFetch >= STATS_THROTTLE_MS) {
            mLastStatsFetch = now;
            try {
                mCachedStats = mBatteryStatsManager == null
                        ? null : mBatteryStatsManager.getBatterySummaryStats();
            } catch (RuntimeException e) {
                mCachedStats = null;
            }
        }
        refreshNotification();
    }

    @Inject
    public BatteryInfoNotificationController(
            Context context,
            @Main Handler mainHandler,
            @Background Handler bgHandler,
            BatteryController batteryController,
            UserTracker userTracker,
            PowerManager powerManager) {
        mContext = context;
        mMainHandler = mainHandler;
        mBgHandler = bgHandler;
        mBatteryController = batteryController;
        mPowerManager = powerManager;
        mUserTracker = userTracker;
        mBatteryManager = context.getSystemService(BatteryManager.class);
        mBatteryStatsManager = context.getSystemService(BatteryStatsManager.class);
        mCurrentSign    = context.getResources().getInteger(R.integer.config_batteryCurrentNowSign);
        mCurrentDivisor = context.getResources().getInteger(R.integer.config_currentInfoDivider);
        mSettingsObserver = new ContentObserver(mBgHandler) {
            @Override
            public void onChange(boolean selfChange) {
                updateEnabledState();
            }
        };
    }

    @Override
    public void start() {
        mContext.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(Settings.System.BATTERY_INFO_NOTIFICATION),
                false, mSettingsObserver, UserHandle.USER_ALL);
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(SHOW_DETAILS),
                false, mSettingsObserver, UserHandle.USER_ALL);
        mUserTracker.addCallback(mUserCallback, mBgHandler::post);
        mBgHandler.post(this::updateUser);
    }

    // Serialize switches, polling and notification delivery on the same handler.
    private void updateUser() {
        if (mUserContext != null) disable();
        mUserContext = mUserTracker.getUserContext();
        mNotifManager = mUserContext.getSystemService(NotificationManager.class);
        updateEnabledState();
    }

    private void updateEnabledState() {
        if (mUserContext == null || mUserContext.getUserId() != mUserTracker.getUserId()) return;
        if (!isEnabledInSettings()) {
            // A notification can outlive the SystemUI process that posted it.
            disable();
            return;
        }
        final boolean showDetails = Settings.Secure.getIntForUser(
                mContext.getContentResolver(), SHOW_DETAILS, 0, mUserContext.getUserId()) == 1;
        if (!mEnabled) {
            mShowDetails = showDetails;
            mEnabled = true;
            enable();
        } else if (mShowDetails != showDetails) {
            mShowDetails = showDetails;
            invalidateEstimate();
            sample(true);
        }
    }

    private void enable() {
        if (mReceiverRegistered) return;
        createNotificationChannel();
        mScreenOn = mPowerManager.isInteractive();
        final IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_LOCALE_CHANGED);
        // A registered receiver gets the sticky BATTERY_CHANGED on the same handler.
        mContext.registerReceiver(mReceiver, filter, null, mBgHandler,
                Context.RECEIVER_NOT_EXPORTED);
        mReceiverRegistered = true;
        startPolling();
    }

    private void disable() {
        mEnabled = false;
        stopPolling();
        mBgHandler.removeCallbacks(mPublish);
        invalidateEstimate();
        if (mReceiverRegistered) {
            mContext.unregisterReceiver(mReceiver);
            mReceiverRegistered = false;
        }
        mNotifManager.cancel(NOTIF_ID);
        mLastNotifText = "";
        mCachedStats = null;
        mChargeSession = null;
        mLastStatsFetch = 0;
        mCurrentMa = Long.MIN_VALUE;
        mTemperature = Integer.MIN_VALUE;
        mVoltageMv = 0;
        mLevel = -1;
        mStatus = BatteryManager.BATTERY_STATUS_UNKNOWN;
        mPlugged = -1;
    }

    private void startPolling() {
        mBgHandler.removeCallbacks(mPollRunnable);
        if (mEnabled && mScreenOn) mBgHandler.post(mPollRunnable);
    }

    private void stopPolling() {
        mBgHandler.removeCallbacks(mPollRunnable);
    }

    private void syncChargeSession() {
        if (mPlugged <= 0) {
            mChargeSession = null;
            return;
        }
        final boolean charging = mStatus == BatteryManager.BATTERY_STATUS_CHARGING;
        if (mChargeSession == null) {
            if (!charging) return;
            mChargeSession = new BatteryChargeSession();
        }
        mChargeSession.update(SystemClock.elapsedRealtime(), mScreenOn, charging, mLevel,
                readProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER));
    }

    private long readProperty(int property) {
        if (mBatteryManager == null) return Long.MIN_VALUE;
        try {
            return mBatteryManager.getLongProperty(property);
        } catch (RuntimeException unavailable) {
            return Long.MIN_VALUE;
        }
    }

    private void createNotificationChannel() {
        final NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                mContext.getString(R.string.battery_info_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableLights(false);
        ch.enableVibration(false);
        mNotifManager.createNotificationChannel(ch);
    }

    private void refreshNotification() {
        mBgHandler.removeCallbacks(mPublish);
        mBgHandler.post(mPublish);
    }

    private void doRefreshNotification() {
        if (!mEnabled || mUserContext.getUserId() != mUserTracker.getUserId()) return;
        // A queued sample can run before the settings observer sees the switch turn off.
        if (!isEnabledInSettings()) {
            disable();
            return;
        }
        final String status = statusLabel();
        final String title = mLevel < 0 ? status : mContext.getString(
                R.string.battery_info_notif_title_level,
                BatteryInfoFormatter.formatPercent(mLevel), status);
        final String readings = buildNowLine();
        final String details = mShowDetails ? buildNotifText() : "";
        final List<String> lines = new ArrayList<>(3);
        if (!readings.isEmpty()) lines.add(readings);
        if (mShowDetails && !mCachedEstimate.isEmpty()) lines.add(mCachedEstimate);
        if (!details.isEmpty()) lines.add(details);
        final String body = String.join("\n", lines);
        final String dedupe = title + "\n" + body;
        if (dedupe.equals(mLastNotifText)) return;
        final int newline = body.indexOf('\n');
        final String collapsed = body.isEmpty() ? null
                : (newline == -1 ? body : body.substring(0, newline));
        final Notification.Builder builder = new Notification.Builder(mUserContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_battery_info)
                .setContentTitle(title)
                .setContentText(collapsed)
                .setColor(Utils.getColorAttrDefaultColor(mContext, android.R.attr.colorAccent))
                .setColorized(false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(createDetailedStatsPendingIntent());
        if (newline != -1) {
            builder.setStyle(new Notification.BigTextStyle().bigText(body));
        }
        try {
            mNotifManager.notify(NOTIF_ID, builder.build());
            mLastNotifText = dedupe;
        } catch (SecurityException e) {
            android.util.Log.w("BatteryMonitor", "Cannot post battery status", e);
        }
    }

    private PendingIntent createDetailedStatsPendingIntent() {
        final Intent intent = new Intent()
                .setClassName(SETTINGS_PACKAGE, SETTINGS_PACKAGE + ".Settings$BatteryMonitorActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivityAsUser(mUserContext, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE,
                null, mUserContext.getUser());
    }

    private String buildNowLine() {
        final List<String> readings = new ArrayList<>(3);
        if (mCurrentMa != Long.MIN_VALUE) {
            if (mShowDetails || mVoltageMv <= 0) {
                readings.add(BatteryInfoFormatter.formatCurrent(mCurrentMa));
            }
            if (mVoltageMv > 0) {
                readings.add(BatteryInfoFormatter.formatPower(mCurrentMa, mVoltageMv));
            }
        }
        if (mTemperature != Integer.MIN_VALUE) {
            readings.add(BatteryInfoFormatter.formatTemp(mTemperature));
        }
        return String.join(" · ", readings);
    }

    private String statusLabel() {
        if (mPlugged < 0) return mContext.getString(R.string.battery_info_notif_title);
        if (mPlugged == 0) return mContext.getString(R.string.battery_info_status_discharging);
        final int label = switch (mStatus) {
            case BatteryManager.BATTERY_STATUS_FULL -> R.string.battery_info_status_full;
            case BatteryManager.BATTERY_STATUS_CHARGING -> R.string.battery_info_status_charging;
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING -> R.string.battery_info_status_paused;
            case BatteryManager.BATTERY_STATUS_DISCHARGING -> R.string.battery_info_connected_drain;
            default -> R.string.battery_info_status_plugged;
        };
        return mContext.getString(label);
    }

    private String buildNotifText() {
        if (mChargeSession != null) return buildChargeText(mChargeSession);
        final BatterySummaryStats s = mCachedStats;
        if (s == null || s.batteryRealtimeMs <= 0) return "";
        final List<String> lines = new ArrayList<>();
        // Both rates use the same since-charge window and capacity source as Settings.
        final double capacity = s.learnedBatteryCapacityUah > 0
                ? s.learnedBatteryCapacityUah / 1000d : s.estimatedBatteryCapacityMah;
        final String active = BatteryInfoFormatter.formatDischargeRatePct(
                s.screenOnDischargeMah, s.screenOnTimeMs, capacity);
        final String idle = BatteryInfoFormatter.formatDischargeRatePct(
                s.screenOffDischargeMah, s.screenOffTimeMs, capacity);
        if (!"–".equals(active) || !"–".equals(idle)) {
            lines.add(mContext.getString(R.string.battery_info_notif_rates, active, idle));
        }
        if (s.screenOnTimeMs >= 0) {
            lines.add(mContext.getString(R.string.battery_info_notif_screen_on,
                    BatteryInfoFormatter.formatDuration(s.screenOnTimeMs),
                    percentOrDash(s.screenOnDischargePercent), mahOrDash(s.screenOnDischargeMah)));
        }
        if (s.screenOffTimeMs > 0) {
            lines.add(mContext.getString(R.string.battery_info_notif_screen_off,
                    BatteryInfoFormatter.formatDuration(s.screenOffTimeMs),
                    percentOrDash(s.screenOffDischargePercent), mahOrDash(s.screenOffDischargeMah)));
            addFraction(lines, R.string.battery_info_notif_deep_sleep,
                    s.deepSleepTimeMs, s.screenOffTimeMs);
            addFraction(lines, R.string.battery_info_notif_awake,
                    s.screenOffAwakeTimeMs, s.screenOffTimeMs);
        }
        return String.join("\n", lines);
    }

    private void addFraction(List<String> lines, int label, long part, long total) {
        if (part < 0 || part > total || total <= 0) return;
        lines.add(mContext.getString(label, BatteryInfoFormatter.formatDuration(part),
                java.text.NumberFormat.getPercentInstance().format((double) part / total)));
    }

    private static String percentOrDash(int value) {
        return value >= 0 ? BatteryInfoFormatter.formatPercent(value) : "–";
    }

    private static String mahOrDash(long value) {
        return value > 0 ? BatteryInfoFormatter.formatMah(value) : "–";
    }

    private String buildChargeText(BatteryChargeSession session) {
        final BatteryChargeSession.Bucket on = session.screenOn;
        final BatteryChargeSession.Bucket off = session.screenOff;
        final long duration = on.durationMs + off.durationMs;
        if (duration <= 0) return "";
        final int gain = on.percent + off.percent;
        // A single percent step in the first seconds makes the projected rate meaningless.
        final String rate = duration >= 60_000 && session.hasLevel() && gain > 0
                ? BatteryInfoFormatter.formatDischargeRate(gain, duration) : "–";
        final List<String> lines = new ArrayList<>();
        lines.add(mContext.getString(R.string.battery_info_notif_charge_total,
                BatteryInfoFormatter.formatDuration(duration),
                session.hasLevel() ? percentOrDash(gain) : "–",
                session.hasCounter() ? BatteryInfoFormatter.formatMah(
                        (on.chargeUah + off.chargeUah) / 1000) : "–", rate));
        addChargeBucket(lines, session, on, R.string.battery_info_notif_charge_screen_on);
        addChargeBucket(lines, session, off, R.string.battery_info_notif_charge_screen_off);
        return String.join("\n", lines);
    }

    private void addChargeBucket(List<String> lines, BatteryChargeSession session,
            BatteryChargeSession.Bucket bucket, int label) {
        if (bucket.durationMs <= 0) return;
        lines.add(mContext.getString(label,
                BatteryInfoFormatter.formatDuration(bucket.durationMs),
                session.hasLevel() ? percentOrDash(bucket.percent) : "–",
                session.hasCounter() ? BatteryInfoFormatter.formatMah(bucket.chargeUah / 1000)
                        : "–"));
    }

    private long readCurrentMa() {
        final long raw = readProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        if (raw == Long.MIN_VALUE || mCurrentDivisor <= 0) return Long.MIN_VALUE;
        final double ma = (double) raw / mCurrentDivisor;
        if (Math.abs(ma) > MAX_PLAUSIBLE_MA) return Long.MIN_VALUE;
        // A plugged device can still draw from the battery. Respect the device overlay.
        return Math.round(ma * (mCurrentSign < 0 ? -1 : 1));
    }

    private static int readLevel(Intent intent) {
        final int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        final int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
        if (level < 0 || scale <= 0 || level > scale) return -1;
        return (int) Math.round(level * 100d / scale);
    }

    private boolean isEnabledInSettings() {
        return Settings.System.getIntForUser(
                mContext.getContentResolver(),
                Settings.System.BATTERY_INFO_NOTIFICATION,
                0, mUserContext.getUserId()) == 1;
    }
}
