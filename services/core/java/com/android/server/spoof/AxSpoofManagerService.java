/*
 * Copyright (C) 2025-2026 AxionOS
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
package com.android.server.spoof;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Process;
import android.os.Binder;
import android.os.UserHandle;
import android.provider.Settings;
import android.security.pif.PlayIntegritySpoofService;
import android.security.trickystore.CertProcessorService;
import android.security.trickystore.TrickyStoreService;
import android.text.TextUtils;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.SystemService;
import com.android.server.security.rkp.DuckRkpManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class AxSpoofManagerService extends SystemService {
    private static final String TAG = "AxSpoofManager";

    private static final String VENDING_PACKAGE = "com.android.vending";
    private static final String DROIDGUARD_PROCESS = "com.google.android.gms.unstable";
    private static final String PHOTOS_PACKAGE = "com.google.android.apps.photos";
    private static final String[] GMS_RESTART_PACKAGES = {
            VENDING_PACKAGE,
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.ims",
            "com.google.android.contactkeys",
            "com.google.android.safetycore",
    };
    private static final String[] GMS_KILL_PROCESSES = {
            DROIDGUARD_PROCESS,
            VENDING_PACKAGE,
            "com.google.android.gms",
            "com.google.android.gms.persistent",
            "com.google.android.gsf",
    };

    private static final String[] WATCHED_KEYS = {
            Settings.Secure.SPOOF_PIF_CONFIG,
            Settings.Secure.SPOOF_PIF_PHOTOS,
            Settings.Secure.SPOOF_GAMEPROPS_CONFIG,
            Settings.Secure.SPOOF_TRICKYSTORE_TARGET,
            Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX,
            Settings.Secure.SPOOF_TRICKYSTORE_PATCH,
            Settings.Secure.SPOOF_DUCK_RKP_ENABLED,
    };

    private final ContentResolver mResolver;
    private final Map<String, String> mCache = new ConcurrentHashMap<>();
    private final AxSpoofManagerInternal mLocalService = new LocalService();

    private ContentObserver mObserver;
    private volatile boolean mReady;
    private volatile DuckRkpManager mDuckRkp;
    private volatile int mUserId = UserHandle.USER_SYSTEM;

    public AxSpoofManagerService(Context context) {
        super(context);
        mResolver = context.getContentResolver();
    }

    @Override
    public void onStart() {
        publishLocalService(AxSpoofManagerInternal.class, mLocalService);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_ACTIVITY_MANAGER_READY) {
            systemReady();
        }
    }

    @Override
    public void onUserSwitching(TargetUser from, TargetUser to) {
        final int userId = to.getUserIdentifier();
        BackgroundThread.getHandler().post(() -> {
            mUserId = userId;
            refreshAll();
            PlayIntegritySpoofService.invalidate();
            TrickyStoreService ts = TrickyStoreService.getInstance();
            ts.refreshTargets();
            ts.refreshKeyBox();
            ts.refreshPatchLevel();
            maybeSeedDefaultTargets(false);
            Slog.i(TAG, "Spoof config reloaded for user " + userId);
            restartPifTargets();
            restartPhotos();
        });
    }

    private void systemReady() {
        if (mReady) {
            return;
        }
        mUserId = currentForegroundUserId();
        mDuckRkp = new DuckRkpManager(getContext(), BackgroundThread.getHandler(),
                () -> BackgroundThread.getHandler().post(() -> {
                    if (mUserId == UserHandle.USER_SYSTEM) {
                        refreshAll();
                        TrickyStoreService.getInstance().refreshKeyBox();
                        maybeSeedDefaultTargets(false);
                        restartPifTargets();
                    }
                }));
        refreshAll();
        registerObserver();
        mReady = true;
        maybeSeedDefaultTargets(false);
        TrickyStoreService.setConfigSource(new TrickyStoreService.ConfigSource() {
            @Override
            public String getTargets() {
                return mLocalService.getTrickyStoreTarget();
            }

            @Override
            public String getKeyBox() {
                return mLocalService.getTrickyStoreKeyBox();
            }

            @Override
            public String getPatchLevels() {
                return mLocalService.getTrickyStorePatch();
            }
        });
        CertProcessorService.register();
        Slog.i(TAG, "AxSpoofManager ready");
    }

    private void registerObserver() {
        if (mObserver != null) {
            return;
        }
        mObserver = new ContentObserver(BackgroundThread.getHandler()) {
            @Override
            public void onChange(boolean selfChange, Uri uri, int userId) {
                if (uri == null) {
                    return;
                }
                String changedKey = uri.getLastPathSegment();
                if ((userId == UserHandle.USER_SYSTEM || userId == UserHandle.USER_ALL)
                        && (Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX.equals(changedKey)
                            || Settings.Secure.SPOOF_DUCK_RKP_ENABLED.equals(changedKey)
                            || "spoof_trickystore_enabled".equals(changedKey))) {
                    mDuckRkp.onSettingsChanged("spoof_trickystore_enabled".equals(changedKey));
                }
                if (userId != UserHandle.USER_ALL && userId != mUserId) {
                    return;
                }
                String key = uri.getLastPathSegment();
                if (key == null) {
                    return;
                }
                refreshKey(key);
                Slog.i(TAG, "Spoof config refreshed: " + key);
                if (Settings.Secure.SPOOF_PIF_CONFIG.equals(key)) {
                    PlayIntegritySpoofService.invalidate();
                    restartPifTargets();
                } else if (Settings.Secure.SPOOF_PIF_PHOTOS.equals(key)) {
                    restartPhotos();
                } else if (Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX.equals(key)) {
                    TrickyStoreService.getInstance().refreshKeyBox();
                    maybeSeedDefaultTargets(false);
                    restartPifTargets();
                } else if (Settings.Secure.SPOOF_TRICKYSTORE_TARGET.equals(key)) {
                    TrickyStoreService.getInstance().refreshTargets();
                    restartPifTargets();
                } else if (Settings.Secure.SPOOF_TRICKYSTORE_PATCH.equals(key)) {
                    TrickyStoreService.getInstance().refreshPatchLevel();
                    restartPifTargets();
                }
            }
        };
        for (String key : WATCHED_KEYS) {
            mResolver.registerContentObserver(
                    Settings.Secure.getUriFor(key), false, mObserver, UserHandle.USER_ALL);
        }
        mResolver.registerContentObserver(Settings.System.getUriFor("spoof_trickystore_enabled"),
                false, mObserver, UserHandle.USER_SYSTEM);
    }

    private void refreshAll() {
        for (String key : WATCHED_KEYS) {
            refreshKey(key);
        }
    }

    private void refreshKey(String key) {
        String value = readSetting(key);
        if (value == null) {
            mCache.remove(key);
        } else {
            mCache.put(key, value);
        }
    }

    private String getCached(String key) {
        return mReady ? mCache.get(key) : readSetting(key);
    }

    private String readSetting(String key) {
        final int userId = mReady ? mUserId : UserHandle.USER_CURRENT;
        return Settings.Secure.getStringForUser(mResolver, key, userId);
    }

    /**
     * Seeds {@link TrickyStoreService#DEFAULT_TARGET_LIST} into the target setting
     * the first time a keybox is present and the target setting has never been
     * written. This is what makes a freshly loaded keybox attest GMS and the usual
     * targets without the user opening the TrickyStore screen and picking defaults.
     */
    private void maybeSeedDefaultTargets(boolean restartGms) {
        try {
            String keybox = mUserId == UserHandle.USER_SYSTEM && mDuckRkp != null
                    ? mDuckRkp.getKeybox()
                    : readSetting(Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX);
            if (TextUtils.isEmpty(keybox)) {
                return;
            }
            // Deliberately a null check, not isEmpty(): "" is a user who cleared
            // the list and must be respected; null is "never configured".
            String target = readSetting(Settings.Secure.SPOOF_TRICKYSTORE_TARGET);
            if (target != null) {
                return;
            }

            Settings.Secure.putStringForUser(
                    mResolver,
                    Settings.Secure.SPOOF_TRICKYSTORE_TARGET,
                    TrickyStoreService.DEFAULT_TARGET_LIST,
                    mUserId);
            refreshKey(Settings.Secure.SPOOF_TRICKYSTORE_TARGET);
            Slog.i(TAG, "Seeded default TrickyStore targets after keybox load (user "
                    + mUserId + ")");

            if (restartGms) {
                restartPifTargets();
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to seed default TrickyStore targets", t);
        }
    }

    /** Restarts DroidGuard, Play Store, and GMS components so new spoof/keybox settings apply. */
    private void restartPifTargets() {
        try {
            ActivityManager am = getContext().getSystemService(ActivityManager.class);
            if (am == null) {
                return;
            }
            for (String pkg : GMS_RESTART_PACKAGES) {
                try {
                    am.forceStopPackageAsUser(pkg, mUserId);
                } catch (Throwable ignored) {
                }
            }
            for (String proc : GMS_KILL_PROCESSES) {
                killProcesses(am, proc, false);
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to restart PIF target processes", t);
        }
    }

    /** Restarts Google Photos so it picks up a new Photos spoofing state. */
    private void restartPhotos() {
        try {
            ActivityManager am = getContext().getSystemService(ActivityManager.class);
            if (am == null) {
                return;
            }
            killProcesses(am, PHOTOS_PACKAGE, true);
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to restart Photos", t);
        }
    }

    /**
     * Kills processes of the current user whose name equals {@code name} or, when
     * {@code includeSubProcesses} is set, starts with {@code name + ":"}.
     */
    private void killProcesses(ActivityManager am, String name, boolean includeSubProcesses) {
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null) {
            return;
        }
        for (ActivityManager.RunningAppProcessInfo proc : procs) {
            if (proc.processName == null) {
                continue;
            }
            boolean matches = name.equals(proc.processName)
                    || (includeSubProcesses && proc.processName.startsWith(name + ":"));
            if (!matches || UserHandle.getUserId(proc.uid) != mUserId) {
                continue;
            }
            Slog.i(TAG, "Killing spoof target process " + proc.processName
                    + " (pid=" + proc.pid + ")");
            Process.killProcess(proc.pid);
        }
    }

    /**
     * Foreground user, resolved with system identity. Callers of the keybox getter
     * are attested apps and do not hold INTERACT_ACROSS_USERS.
     */
    private static int currentForegroundUserId() {
        long token = Binder.clearCallingIdentity();
        try {
            return ActivityManager.getCurrentUser();
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private boolean canReadTrickyStoreKeybox() {
        int uid = Binder.getCallingUid();
        if (uid == android.os.Process.SYSTEM_UID || uid == android.os.Process.ROOT_UID) return true;
        final int callingUserId = UserHandle.getUserId(uid);
        if (callingUserId != currentForegroundUserId()
                && callingUserId != UserHandle.USER_SYSTEM) return false;
        String[] packages = getContext().getPackageManager().getPackagesForUid(uid);
        if (packages == null) return false;
        for (String pkg : packages) {
            if (TrickyStoreService.XPOSED_PACKAGES.contains(pkg)) return false;
        }
        String targets = getCached(Settings.Secure.SPOOF_TRICKYSTORE_TARGET);
        if (targets == null) return false;
        boolean allowed = false;
        try {
            if (targets.trim().startsWith("[")) {
                JSONArray entries = new JSONArray(targets);
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.getJSONObject(i);
                    for (String pkg : packages) {
                        if (pkg.equals(entry.optString("package"))) {
                            if ("SKIP".equalsIgnoreCase(entry.optString("mode"))) return false;
                            allowed = true;
                        }
                    }
                }
            } else {
                for (String raw : targets.split("\n")) {
                    String target = raw.trim();
                    if (target.isEmpty() || target.startsWith("#")) continue;
                    boolean skipped = target.endsWith("-");
                    if (skipped || target.endsWith("!") || target.endsWith("?")) {
                        target = target.substring(0, target.length() - 1).trim();
                    }
                    for (String pkg : packages) {
                        if (pkg.equals(target)) {
                            if (skipped) return false;
                            allowed = true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            return false;
        }
        return allowed;
    }

    private final class LocalService implements AxSpoofManagerInternal {
        @Override
        public String getPifConfig() {
            return getCached(Settings.Secure.SPOOF_PIF_CONFIG);
        }

        @Override
        public String getPifSpoofPhotos() {
            return getCached(Settings.Secure.SPOOF_PIF_PHOTOS);
        }

        @Override
        public String getGamePropsConfig() {
            return getCached(Settings.Secure.SPOOF_GAMEPROPS_CONFIG);
        }

        @Override
        public String getTrickyStoreTarget() {
            return getCached(Settings.Secure.SPOOF_TRICKYSTORE_TARGET);
        }

        @Override
        public String getTrickyStoreKeyBox() {
            if (!canReadTrickyStoreKeybox()) return null;
            long token = Binder.clearCallingIdentity();
            try {
                if (mUserId == UserHandle.USER_SYSTEM && mDuckRkp != null) {
                    return mDuckRkp.getKeybox();
                }
                return getCached(Settings.Secure.SPOOF_TRICKYSTORE_KEYBOX);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public DuckRkpManager getDuckRkpManager() {
            if (mDuckRkp == null) throw new IllegalStateException("RKP service is starting");
            return mDuckRkp;
        }

        @Override
        public String getTrickyStorePatch() {
            return getCached(Settings.Secure.SPOOF_TRICKYSTORE_PATCH);
        }
    }
}
