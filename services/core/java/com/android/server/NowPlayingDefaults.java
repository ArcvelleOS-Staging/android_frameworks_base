// SPDX-License-Identifier: Apache-2.0
package com.android.server;

import android.content.Context;
import android.provider.DeviceConfig;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

/** Expose recognition capabilities without opting the user into recognition. */
public final class NowPlayingDefaults extends SystemService {
    private static final String NAMESPACE = "device_personalization_services";
    private static final String[] FLAGS = {
        "NowPlaying__now_playing_allowed",
        "NowPlaying__ambient_music_enable_history",
        "NowPlaying__favorites_enabled",
        "NowPlaying__history_summary_enabled",
        // Expose the opt-in screen. The app owns consent for online matches and artwork.
        "NowPlaying__ambient_music_on_demand_enabled",
        "NowPlaying__cloud_api_allowed",
        "NowPlaying__ambient_music_on_demand_search_use_new_opt_in_flow",
        "NowPlaying__ambient_music_show_album_art",
        "NowPlaying__ambient_music_download_album_art_via_astrea",
        "NowPlaying__enable_now_playing_lock_screen_update",
        "NowPlaying__fast_recognition_ui_cleanup_enabled",
        "NowPlaying__enable_now_playing_ipc",
        "PccNext__use_astrea_feature_setting_writer",
        "PcsNowPlaying__enable_now_playing_relay_service",
    };

    public NowPlayingDefaults(Context context) {
        super(context);
    }

    @Override
    public void onStart() {}

    @Override
    public void onBootPhase(int phase) {
        if (phase != PHASE_BOOT_COMPLETED) return;
        BackgroundThread.getHandler().post(() -> {
            try {
                for (String flag : FLAGS) {
                    if (DeviceConfig.getProperty(NAMESPACE, flag) == null
                            && !DeviceConfig.setProperty(NAMESPACE, flag, "true", true)) {
                        Slog.w("NowPlayingDefaults", "Unable to set " + flag);
                    }
                }
            } catch (RuntimeException e) {
                Slog.w("NowPlayingDefaults", "Defaults unavailable", e);
            }
        });
    }
}
