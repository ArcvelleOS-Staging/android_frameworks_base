/*
 * Copyright (C) 2023 ArrowOS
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

package com.android.server;

import static android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED;
import static android.provider.Settings.Global.MOBILE_DATA;
import static android.provider.Settings.System.SMART_5G;
import static android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID;
import static android.telephony.TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TetheringManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerExecutor;
import android.os.Process;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Slog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/* Not smart enough yet, but we're getting there */
public class Smart5gService extends SystemService {

    private static final String TAG = "Smart5gService";
    private static final String ALLOW_5G_IN_BATTERY_SAVER = "allow_5g_in_battery_saver";
    private static final boolean DEBUG = true;
    private static final int CALL_STATE_UNKNOWN = -1;
    private static final long CALL_STATE_REGISTRATION_RETRY_MS = 10_000;
    private static final long POST_CALL_GUARD_MS = 4_000;

    // from org.codeaurora.telephony.utils.EnhancedRadioCapabilityResponse
    private static final int NETWORK_TYPE_NR_NSA = 20; // = TelephonyManager.NETWORK_TYPE_NR
    private static final int NETWORK_TYPE_NR_SA = 21;
    private static final long NETWORK_TYPE_BITMASK_NR_NSA = (1 << (NETWORK_TYPE_NR_NSA -1));
    private static final long NETWORK_TYPE_BITMASK_NR_SA = (1 << (NETWORK_TYPE_NR_SA -1));
    private static final long NETWORK_TYPE_BITMASK_NR =
            (NETWORK_TYPE_BITMASK_NR_NSA | NETWORK_TYPE_BITMASK_NR_SA);

    private static final NetworkRequest INTERNET_NETWORK_REQUEST =
            new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build();

    private final Context mContext;
    private final Handler mHandler;
    private final Executor mExecutor;

    private TelephonyManager mTelephonyManager;
    private SubscriptionManager mSubManager;
    private ConnectivityManager mConnectivityManager;
    private PowerManager mPowerManager;

    private boolean mIsOnMobileData, mIsPowerSaveMode;
    private boolean mDefaultIsWifi;
    private int[] mActiveSubIds = new int[0];
    private int mDefaultDataSubId = INVALID_SUBSCRIPTION_ID;

    private boolean mIsScreenOff;
    private boolean mIsTetheringActive;
    private boolean mPostCallGuardActive;

    private final ContentObserver mSettingObserver;
    private final Map<Integer, CallStateCallback> mCallStateCallbacks = new HashMap<>();
    private final Runnable mRetryCallStateCallbacks = this::syncCallStateCallbacks;
    private final Runnable mEndPostCallGuard = () -> {
        mPostCallGuardActive = false;
        update();
    };

    private final BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            dlog("received intent: " + action);
            switch (action) {
                case ACTION_POWER_SAVE_MODE_CHANGED:
                    final boolean on = mPowerManager.isPowerSaveMode();
                    if (on != mIsPowerSaveMode) {
                        mIsPowerSaveMode = on;
                        dlog("power save mode changed, new: " + on);
                        update();
                    }
                    break;
                case ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED:
                    final int subId = SubscriptionManager.getDefaultDataSubscriptionId();
                    if (subId != mDefaultDataSubId) {
                        mDefaultDataSubId = subId;
                        dlog("dds changed, new: " + subId);
                        update();
                    }
                    break;
                case Intent.ACTION_USER_SWITCHED:
                    update();
                    break;
                case Intent.ACTION_SCREEN_OFF:
                    mIsScreenOff = true;
                    dlog("screen turned off");
                    update();
                    break;
                case Intent.ACTION_SCREEN_ON:
                    mIsScreenOff = false;
                    dlog("screen turned on");
                    update();
                    break;
                case Intent.ACTION_BATTERY_CHANGED:
                    if (isAnySubEnabled()) {
                        update();
                    }
                    break;
                default:
                    Slog.e(TAG, "Unhandled intent: " + action);
            }
        }
    };

    // Cellular can remain foreground while the default switches to or from Wi-Fi.
    private final ConnectivityManager.NetworkCallback mDefaultNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            setDefaultWifi(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        }

        @Override
        public void onLost(Network network) {
            setDefaultWifi(false);
        }

        private void setDefaultWifi(boolean wifi) {
            if (mDefaultIsWifi != wifi) {
                mDefaultIsWifi = wifi;
                if (isAnySubEnabled()) {
                    update();
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback mNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
        Map<Network, NetworkCapabilities> mNetworkCaps = new HashMap<>();

        @Override
        public void onLost(Network network) {
            dlog("NetworkCallback: onLost");
            mNetworkCaps.remove(network);
            refresh();
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            dlog("NetworkCallback: onCapabilitiesChanged");
            mNetworkCaps.put(network, caps);
            refresh();
        }

        private void refresh() {
            final boolean isInternetConnected = !mNetworkCaps.isEmpty();
            final boolean isMobileDataActive = mNetworkCaps.values().stream()
                    .anyMatch(nc -> nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR));
            dlog("NetworkCallback: isInternetConnected:" + isInternetConnected
                    + " isMobileDataActive:" + isMobileDataActive);
            final boolean isOnMobileData = isMobileDataActive || !isInternetConnected;
            if (isOnMobileData != mIsOnMobileData) {
                mIsOnMobileData = isOnMobileData;
                if (isAnySubEnabled()) {
                    update();
                }
            }
        }
    };

    private final SubscriptionManager.OnSubscriptionsChangedListener mSubListener =
            new SubscriptionManager.OnSubscriptionsChangedListener() {
        @Override
        public void onSubscriptionsChanged() {
            dlog("onSubscriptionsChanged");
            final int[] subs = mSubManager.getActiveSubscriptionIdList();
            if (!Arrays.equals(subs, mActiveSubIds)) {
                dlog("active subs changed, was: " + Arrays.toString(mActiveSubIds)
                        + ", now: " + Arrays.toString(subs));
                // re-register content observers
                mContext.getContentResolver().unregisterContentObserver(mSettingObserver);
                mContext.getContentResolver().registerContentObserver(
                        Settings.System.getUriFor(ALLOW_5G_IN_BATTERY_SAVER), false,
                        mSettingObserver, UserHandle.USER_ALL);
                for (int subId : subs) {
                    dlog("registering content observer for subId " + subId);
                    mContext.getContentResolver().registerContentObserver(
                            Settings.System.getUriFor(SMART_5G + subId), false, mSettingObserver);
                    mContext.getContentResolver().registerContentObserver(
                            Settings.Global.getUriFor(MOBILE_DATA + subId), false, mSettingObserver);
                }
                mActiveSubIds = subs;
                syncCallStateCallbacks();
            }
        }
    };

    public Smart5gService(Context context) {
        super(context);
        mContext = context;
        final ServiceThread serviceThread = new ServiceThread(
                TAG, Process.THREAD_PRIORITY_BACKGROUND, true /* allowIo */);
        serviceThread.start();
        mHandler = new Handler(serviceThread.getLooper());
        mExecutor = new HandlerExecutor(mHandler);
        mSettingObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                dlog("SettingObserver: onChange");
                update();
            }
        };
    }

    @Override
    public void onStart() {
        Slog.v(TAG, "Starting Smart5gService");
        publishLocalService(Smart5gService.class, this);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase != SystemService.PHASE_BOOT_COMPLETED) {
            return;
        }
        mHandler.post(this::startMonitoring);
    }

    private void startMonitoring() {
        mTelephonyManager = mContext.getSystemService(TelephonyManager.class);
        mSubManager = mContext.getSystemService(SubscriptionManager.class);
        mConnectivityManager = mContext.getSystemService(ConnectivityManager.class);
        mPowerManager = mContext.getSystemService(PowerManager.class);
        if (mTelephonyManager == null || mSubManager == null
                || mConnectivityManager == null || mPowerManager == null) {
            Slog.w(TAG, "Required services unavailable");
            return;
        }

        mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
        mIsScreenOff = !mPowerManager.isInteractive();
        mDefaultDataSubId = SubscriptionManager.getDefaultDataSubscriptionId();
        final IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_POWER_SAVE_MODE_CHANGED);
        filter.addAction(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED);
        filter.addAction(Intent.ACTION_USER_SWITCHED);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        mContext.registerReceiver(mIntentReceiver, filter, null, mHandler);
        mConnectivityManager.registerDefaultNetworkCallback(mDefaultNetworkCallback, mHandler);
        mConnectivityManager.registerNetworkCallback(INTERNET_NETWORK_REQUEST, mNetworkCallback,
                mHandler);
        mSubManager.addOnSubscriptionsChangedListener(mExecutor, mSubListener);
        registerTetheringCallbacks();
    }

    private final TetheringManager.TetheringEventCallback mTetheringCallback =
            new TetheringManager.TetheringEventCallback() {
                @Override
                public void onTetheredInterfacesChanged(List<String> interfaces) {
                    final boolean active = !interfaces.isEmpty();
                    if (active != mIsTetheringActive) {
                        mIsTetheringActive = active;
                        update();
                    }
                }
            };

    private final class ActiveDataCallback extends TelephonyCallback implements
            TelephonyCallback.ActiveDataSubscriptionIdListener {
        @Override
        public void onActiveDataSubscriptionIdChanged(int subId) {
            if (mIsTetheringActive) {
                update();
            }
        }
    }

    private final ActiveDataCallback mActiveDataCallback = new ActiveDataCallback();

    private void registerTetheringCallbacks() {
        final TetheringManager tetheringManager =
                mContext.getSystemService(TetheringManager.class);
        if (tetheringManager == null) {
            return;
        }
        try {
            tetheringManager.registerTetheringEventCallback(mExecutor, mTetheringCallback);
            mTelephonyManager.registerTelephonyCallback(mExecutor, mActiveDataCallback);
        } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
            Slog.w(TAG, "Unable to monitor tethering or active data changes", e);
        }
    }

    private void syncCallStateCallbacks() {
        mHandler.removeCallbacks(mRetryCallStateCallbacks);
        final boolean hadActiveCall = hasActiveCall();
        for (int subId : new ArrayList<>(mCallStateCallbacks.keySet())) {
            if (Arrays.stream(mActiveSubIds).noneMatch(activeSubId -> activeSubId == subId)) {
                final CallStateCallback callback = mCallStateCallbacks.remove(subId);
                try {
                    callback.mTelephonyManager.unregisterTelephonyCallback(callback);
                } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
                    Slog.w(TAG, "Unable to unregister call state for subId " + subId, e);
                }
            }
        }

        boolean retry = false;
        for (int subId : mActiveSubIds) {
            if (mCallStateCallbacks.containsKey(subId)) {
                continue;
            }
            try {
                final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
                final CallStateCallback callback = new CallStateCallback(subId, tm);
                tm.registerTelephonyCallback(mExecutor, callback);
                mCallStateCallbacks.put(subId, callback);
            } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
                Slog.w(TAG, "Unable to monitor call state for subId " + subId, e);
                retry = true;
            }
        }
        if (retry) {
            mHandler.postDelayed(mRetryCallStateCallbacks, CALL_STATE_REGISTRATION_RETRY_MS);
        }
        onCallActivityChanged(hadActiveCall);
    }

    private boolean hasActiveCall() {
        return mCallStateCallbacks.values().stream().anyMatch(callback ->
                callback.mCallState != CALL_STATE_UNKNOWN
                        && callback.mCallState != TelephonyManager.CALL_STATE_IDLE);
    }

    private boolean hasActiveOrUnknownCall() {
        for (int subId : mActiveSubIds) {
            final CallStateCallback callback = mCallStateCallbacks.get(subId);
            if (callback == null || callback.mCallState != TelephonyManager.CALL_STATE_IDLE) {
                return true;
            }
        }
        return false;
    }

    private void onCallActivityChanged(boolean hadActiveCall) {
        if (hasActiveCall()) {
            mHandler.removeCallbacks(mEndPostCallGuard);
            mPostCallGuardActive = false;
        } else if (hadActiveCall) {
            mHandler.removeCallbacks(mEndPostCallGuard);
            mPostCallGuardActive = true;
            mHandler.postDelayed(mEndPostCallGuard, POST_CALL_GUARD_MS);
        }
        update();
    }

    private final class CallStateCallback extends TelephonyCallback implements
            TelephonyCallback.CallStateListener, TelephonyCallback.DataEnabledListener {
        private final int mSubId;
        private final TelephonyManager mTelephonyManager;
        private int mCallState = CALL_STATE_UNKNOWN;

        CallStateCallback(int subId, TelephonyManager telephonyManager) {
            mSubId = subId;
            mTelephonyManager = telephonyManager;
        }

        @Override
        public void onDataEnabledChanged(boolean enabled, int reason) {
            if (mCallStateCallbacks.get(mSubId) == this) {
                update();
            }
        }

        @Override
        public void onCallStateChanged(int state) {
            if (mCallStateCallbacks.get(mSubId) != this || mCallState == state) {
                return;
            }
            final boolean hadActiveCall = hasActiveCall();
            mCallState = state;
            onCallActivityChanged(hadActiveCall);
        }
    }

    private boolean isEnabled(int subId) {
        return Settings.System.getIntForUser(mContext.getContentResolver(), SMART_5G + subId, 0,
                UserHandle.USER_CURRENT) == 1;
    }

    private boolean isAnySubEnabled() {
        if (mActiveSubIds == null || mActiveSubIds.length == 0) {
            return false;
        }
        for (int subId : mActiveSubIds) {
            if (isEnabled(subId)) {
                return true;
            }
        }
        return false;
    }

    private boolean isMobileDataEnabled(int subId) {
        return Settings.Global.getInt(mContext.getContentResolver(), MOBILE_DATA + subId, 1) == 1;
    }

    private static long getSupportedNrBitmask(TelephonyManager tm) {
        return tm.getSupportedRadioAccessFamily() & NETWORK_TYPE_BITMASK_NR;
    }

    private void update() {
        if (mActiveSubIds == null || mActiveSubIds.length == 0) {
            dlog("update: return, no active subs!");
            return;
        }
        if (mPostCallGuardActive || hasActiveOrUnknownCall()) {
            dlog("Holding radio policy for call state");
            return;
        }
        final int activeDataSubId = mIsTetheringActive
                ? SubscriptionManager.getActiveDataSubscriptionId() : INVALID_SUBSCRIPTION_ID;
        final int tetheringSubId = mIsTetheringActive
                ? (SubscriptionManager.isValidSubscriptionId(activeDataSubId)
                        ? activeDataSubId : mDefaultDataSubId)
                : INVALID_SUBSCRIPTION_ID;
        for (int subId : mActiveSubIds) {
            try {
                updateSubscription(subId, tetheringSubId);
            } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
                Slog.w(TAG, "Unable to update radio policy for subId " + subId, e);
            }
        }
    }

    private void updateSubscription(int subId, int tetheringSubId) {
        final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
        final long supportedNrBitmask = getSupportedNrBitmask(tm);
        if (supportedNrBitmask == 0) {
            return;
        }
        final long allowedNetworkTypes = tm.getAllowedNetworkTypesForReason(
                ALLOWED_NETWORK_TYPES_REASON_POWER);
        final long updatedNetworkTypes = shouldDisable5g(subId, tetheringSubId)
                ? allowedNetworkTypes & ~supportedNrBitmask
                : allowedNetworkTypes | supportedNrBitmask;
        if (updatedNetworkTypes != allowedNetworkTypes) {
            tm.setAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_POWER,
                    updatedNetworkTypes);
        }
    }

    private boolean shouldDisable5g(int subId, int tetheringSubId) {
        if (!isEnabled(subId)) {
            dlog("shouldDisable5g: smart 5g is disabled for subId " + subId);
            return false;
        } else if (!isMobileDataEnabled(subId)) {
            dlog("shouldDisable5g: mobile data is disabled for subId " + subId);
            return true;
        } else if (subId == tetheringSubId) {
            dlog("shouldDisable5g: preserving NR on the tethering data subscription");
            return false;
        } else if (mIsScreenOff) {
            dlog("shouldDisable5g: screen is off");
            return true;
        } else if (mDefaultIsWifi) { // if both wifi/data are enabled for e.g smart download feature on some apps
            dlog("shouldDisable5g: connected to wifi");
            return true;
        }
        // Keep mobile data, screen, Wi-Fi and default subscription policy intact.
        final boolean allowInSaver = mIsPowerSaveMode && Settings.System.getIntForUser(
                mContext.getContentResolver(), ALLOW_5G_IN_BATTERY_SAVER, 0,
                UserHandle.USER_CURRENT) == 1;
        if (!allowInSaver && (mIsPowerSaveMode || isBatteryLow())) {
            return true;
        }
        dlog("shouldDisable5g: subId=" + subId + " mIsPowerSaveMode=" + mIsPowerSaveMode
                + " mIsOnMobileData=" + mIsOnMobileData + " mDefaultDataSubId="
                + mDefaultDataSubId);
        return !mIsOnMobileData // we aren't on mobile data
                // this isn't the default data sim
                || (mDefaultDataSubId != INVALID_SUBSCRIPTION_ID && subId != mDefaultDataSubId);
    }

    private boolean isBatteryLow() {
        BatteryManager batteryManager = (BatteryManager) mContext.getSystemService(Context.BATTERY_SERVICE);
        int batteryLevel = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        dlog("isBatteryLow: Battery level is " + batteryLevel + "%");
        return batteryLevel < 10;
    }

    private static void dlog(String msg) {
        if (DEBUG) Slog.d(TAG, msg);
    }
}
