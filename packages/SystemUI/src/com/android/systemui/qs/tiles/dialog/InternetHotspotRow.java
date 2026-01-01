// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.qs.tiles.dialog;

import static com.android.systemui.util.PluralMessageFormaterKt.icuMessageFormat;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.systemui.res.R;
import com.android.systemui.statusbar.policy.DataSaverController;
import com.android.systemui.statusbar.policy.HotspotController;
import com.android.systemui.statusbar.policy.KeyguardStateController;

/** The same row is used in both the Internet dialog and tile details. */
final class InternetHotspotRow implements HotspotController.Callback, DataSaverController.Listener {
    private final InternetDetailsContentController mInternet;
    private final HotspotController mHotspot;
    private final DataSaverController mSaver;
    private final UserHandle mUser;
    private final View mRow;
    private final ImageView mIcon;
    private final TextView mTitle;
    private final TextView mSummary;
    private final CompoundButton mToggle;
    private boolean mListening;
    private final KeyguardStateController.Callback mKeyguard =
            new KeyguardStateController.Callback() {
                @Override
                public void onUnlockedChanged() {
                    refresh();
                }
            };

    InternetHotspotRow(View row, InternetDetailsContentController internet,
            HotspotController hotspot, DataSaverController saver, UserHandle user) {
        mInternet = internet;
        mHotspot = hotspot;
        mSaver = saver;
        mUser = user;
        mRow = row;
        mIcon = row.requireViewById(R.id.hotspot_icon);
        mTitle = row.requireViewById(R.id.hotspot_title);
        mSummary = row.requireViewById(R.id.hotspot_summary);
        mToggle = row.requireViewById(R.id.hotspot_toggle);
    }

    void start() {
        mListening = true;
        mRow.setOnClickListener(view -> {
            if (isAvailable()) {
                mInternet.startActivity(new Intent(Settings.ACTION_WIFI_TETHER_SETTING)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), view);
            }
        });
        mToggle.setOnClickListener(view -> {
            boolean desired = mToggle.isChecked();
            if (isAvailable() && !mHotspot.isHotspotTransient()
                    && desired != mHotspot.isHotspotEnabled()
                    && (!desired || !mSaver.isDataSaverEnabled())) {
                mHotspot.setHotspotEnabled(desired);
            }
            refresh();
        });
        mInternet.mKeyguardStateController.addCallback(mKeyguard);
        mHotspot.addCallback(this);
        mSaver.addCallback(this);
        refresh();
    }

    void stop() {
        mListening = false;
        mInternet.mKeyguardStateController.removeCallback(mKeyguard);
        mHotspot.removeCallback(this);
        mSaver.removeCallback(this);
        mToggle.setOnClickListener(null);
        mRow.setOnClickListener(null);
    }

    private boolean isAvailable() {
        if (!mListening || mInternet.isDeviceLocked() || !mHotspot.isHotspotSupported()) {
            return false;
        }
        UserManager users = mRow.getContext().getSystemService(UserManager.class);
        return users != null
                && !users.hasUserRestriction(UserManager.DISALLOW_CONFIG_TETHERING, mUser)
                && !users.hasUserRestriction(UserManager.DISALLOW_WIFI_TETHERING, mUser);
    }

    @Override
    public void onHotspotChanged(boolean enabled, int devices) {
        mRow.post(this::refresh);
    }

    @Override
    public void onHotspotAvailabilityChanged(boolean available) {
        mRow.post(this::refresh);
    }

    @Override
    public void onDataSaverChanged(boolean enabled) {
        mRow.post(this::refresh);
    }

    void refresh() {
        if (!mListening) return;
        if (!isAvailable()) {
            mRow.setVisibility(View.GONE);
            return;
        }
        mRow.setVisibility(View.VISIBLE);
        boolean enabled = mHotspot.isHotspotEnabled();
        boolean pending = mHotspot.isHotspotTransient();
        boolean blocked = !enabled && mSaver.isDataSaverEnabled();
        mTitle.setText(getTitle());
        mIcon.setImageResource(enabled || pending ? R.drawable.ic_internet_hotspot
                : R.drawable.ic_internet_hotspot_disabled);
        mToggle.setChecked(enabled || pending);
        mToggle.setEnabled(!blocked && !pending);
        mTitle.setEnabled(!blocked);
        mIcon.setEnabled(!blocked);
        mSummary.setVisibility(View.VISIBLE);
        if (pending) {
            mSummary.setText(R.string.quick_settings_hotspot_secondary_label_transient);
        } else if (blocked) {
            mSummary.setText(R.string.quick_settings_hotspot_secondary_label_data_saver_enabled);
        } else if (enabled) {
            mSummary.setText(icuMessageFormat(mRow.getResources(),
                    R.string.quick_settings_hotspot_secondary_label_num_devices,
                    mHotspot.getNumConnectedDevices()));
        } else {
            mSummary.setVisibility(View.GONE);
        }
    }

    private CharSequence getTitle() {
        Context context = mRow.getContext();
        WifiManager manager = mInternet.getWifiManager();
        if (manager != null) {
            try {
                SoftApConfiguration config = manager.getSoftApConfiguration();
                if (config != null && !TextUtils.isEmpty(config.getSsid())) {
                    return config.getSsid();
                }
            } catch (SecurityException | UnsupportedOperationException ignored) {
                // Some devices allow switching the hotspot but restrict access to its name.
            }
        }
        return context.getText(R.string.quick_settings_hotspot_label);
    }
}
