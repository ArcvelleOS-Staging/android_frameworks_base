// SPDX-License-Identifier: Apache-2.0
package com.android.server;

import android.content.Context;
import android.provider.DeviceConfig;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

import java.util.Set;

/** Expose recognition capabilities without opting the user into recognition. */
public final class NowPlayingDefaults extends SystemService {
    private static final String NAMESPACE = "device_personalization_services";

    // Keep the supported feature paths available. The app owns recognition and cloud consent.
    private static final String[] REQUIRED_FLAGS = {
        "NowPlaying__now_playing_allowed",
        "NowPlaying__capture_own_speaker_allowed",
        "NowPlaying__ambient_music_enable_history",
        "NowPlaying__ambient_music_on_demand_enabled",
        "NowPlaying__cloud_api_allowed",
        "NowPlaying__ambient_music_on_demand_search_use_new_opt_in_flow",
        "NowPlaying__ambient_music_show_album_art",
        "NowPlaying__ambient_music_download_album_art_via_astrea",
        "NowPlaying__enable_now_playing_lock_screen_update",
        "NowPlaying__enable_now_playing_ipc",
        "PccNext__use_astrea_feature_setting_writer",
        "PcsNowPlaying__enable_now_playing_relay_service",
    };

    private static final String[] OPTIONAL_FLAGS = {
        "NowPlaying__favorites_enabled",
        "NowPlaying__history_summary_enabled",
        "NowPlaying__fast_recognition_ui_cleanup_enabled",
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
                DeviceConfig.addOnPropertiesChangedListener(
                        NAMESPACE, BackgroundThread.getExecutor(),
                        properties -> {
                            Set<String> changed = properties.getKeyset();
                            for (String flag : REQUIRED_FLAGS) {
                                if (changed.contains(flag)) {
                                    applyDefault(flag, true);
                                }
                            }
                        });
            } catch (RuntimeException e) {
                Slog.w("NowPlayingDefaults", "Unable to watch capabilities", e);
            }
            for (String flag : REQUIRED_FLAGS) {
                applyDefault(flag, true);
            }
            for (String flag : OPTIONAL_FLAGS) {
                applyDefault(flag, false);
            }
        });
    }

    private static void applyDefault(String flag, boolean required) {
        try {
            // Re-read queued changes to avoid redundant writes, including our own updates.
            String value = DeviceConfig.getProperty(NAMESPACE, flag);
            if ("true".equals(value) || (!required && value != null)) return;
            if (!DeviceConfig.setProperty(NAMESPACE, flag, "true", true)) {
                Slog.w("NowPlayingDefaults", "Unable to set " + flag);
            }
        } catch (RuntimeException e) {
            Slog.w("NowPlayingDefaults", "Unable to apply " + flag, e);
        }
    }
}
