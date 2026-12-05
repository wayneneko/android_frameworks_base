/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD;
import static android.app.WindowConfiguration.ACTIVITY_TYPE_UNDEFINED;
import static android.app.WindowConfiguration.ROTATION_UNDEFINED;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;
import static android.content.pm.ActivityInfo.INSETS_DECOUPLED_CONFIGURATION_ENFORCED;
import static android.content.pm.ActivityInfo.OVERRIDE_ENABLE_INSETS_DECOUPLED_CONFIGURATION;
import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.ORIENTATION_PORTRAIT;
import static android.view.Display.DEFAULT_DISPLAY;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.DisplayMetrics;
import android.util.Slog;
import android.util.SparseArray;
import android.view.DisplayInfo;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-app and WeChat Mini Program (AppBrand) screen compatibility policy for P26's 1440x1440
 * near-square display.
 *
 * <p>Supports four isolated modes without altering the global display density (sw553dp):
 * <ul>
 *     <li>{@link #MODE_DEFAULT}: Native 1:1 fullscreen at system density (416dpi / sw553dp).
 *     <li>{@link #MODE_FOLD_600}: Fullscreen 1:1 with overridden 380dpi (2.375x, sw606dp) to
 *         activate foldable inner-screen layouts (e.g. Instagram left NavigationRail & fit-center
 *         Reels).
 *     <li>{@link #MODE_TALL_2_3}: Centered/reachable 2:3 portrait window (960x1440 @ 320dpi ->
 *         480dp x 720dp, 1125rpx) — default for WeChat Mini Programs.
 *     <li>{@link #MODE_TALL_16_9}: Centered/reachable 9:16 portrait window (810x1440 @ 300dpi ->
 *         432dp x 768dp, 1333rpx) for unscrollable fixed-height pages and tall portrait apps.
 * </ul>
 */
final class P26ScreenCompatPolicy {

    private static final String TAG = "P26ScreenCompatPolicy";

    static final String SECURE_KEY_PACKAGES = "p26_screen_compat_packages";
    static final String SECURE_KEY_WECHAT_MP = "p26_screen_compat_wechat_mp";

    static final String VALUE_DEFAULT = "default";
    static final String VALUE_FOLD_600 = "fold_600";
    static final String VALUE_TALL_2_3 = "tall_2_3";
    static final String VALUE_TALL_16_9 = "tall_16_9";

    static final int MODE_DEFAULT = 0;
    static final int MODE_FOLD_600 = 1;
    static final int MODE_TALL_2_3 = 2;
    static final int MODE_TALL_16_9 = 3;

    // Exact IEEE-754 dyadic density values (380/160 = 2.375, 320/160 = 2.0, 300/160 = 1.875)
    private static final int DPI_FOLD_600 = 380;
    private static final int DPI_TALL_2_3 = 320;
    private static final int DPI_TALL_16_9 = 300;

    private static final float ASPECT_TALL_2_3 = 1.5f;         // 3:2 height:width -> 960x1440
    private static final float ASPECT_TALL_16_9 = 16f / 9f;    // 16:9 height:width -> 810x1440

    private static final float SQUARE_DISPLAY_MAX_RATIO = 1.15f;

    private static final String WECHAT_PACKAGE = "com.tencent.mm";
    private static final String WECHAT_APPBRAND_CLASS_PREFIX = "com.tencent.mm.plugin.appbrand.";
    private static final String WECHAT_APPBRAND_PROC_TOKEN = ":appbrand";

    private static final Set<String> EXEMPT_CORE_PACKAGES;
    static {
        final ArraySet<String> set = new ArraySet<>();
        set.add("android");
        set.add("com.android.systemui");
        set.add("com.android.settings");
        set.add("org.lineageos.settings.device");
        set.add("org.p26.bb10launcher");
        set.add("com.android.launcher3");
        set.add("com.android.inputmethod.latin");
        EXEMPT_CORE_PACKAGES = Collections.unmodifiableSet(set);
    }

    private static final class Snapshot {
        final int userId;
        final int wechatMpMode;
        final Map<String, Integer> packageModes;

        Snapshot(int userId, int wechatMpMode, Map<String, Integer> packageModes) {
            this.userId = userId;
            this.wechatMpMode = wechatMpMode;
            this.packageModes = packageModes;
        }
    }

    private final ActivityTaskManagerService mService;
    private final Handler mHandler;
    private volatile Snapshot mSnapshot =
            new Snapshot(UserHandle.USER_SYSTEM, MODE_TALL_2_3, Collections.emptyMap());
    private ContentObserver mSettingsObserver;

    P26ScreenCompatPolicy(@NonNull ActivityTaskManagerService service, @NonNull Handler handler) {
        mService = service;
        mHandler = handler;
    }

    void onSystemProvidersInstalled() {
        final ContentResolver resolver = mService.mContext.getContentResolver();
        mSettingsObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri, int flags) {
                reloadFromSettings(/* applyChanges= */ true);
            }
        };
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(SECURE_KEY_PACKAGES),
                false /* notifyForDescendants */,
                mSettingsObserver,
                UserHandle.USER_ALL);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(SECURE_KEY_WECHAT_MP),
                false /* notifyForDescendants */,
                mSettingsObserver,
                UserHandle.USER_ALL);
        reloadFromSettings(/* applyChanges= */ false);
    }

    void onUserSwitched(int userId) {
        mHandler.post(() -> reloadForUser(userId, /* applyChanges= */ true));
    }

    private void reloadFromSettings(boolean applyChanges) {
        final int userId = mService.getCurrentUserId();
        reloadForUser(userId, applyChanges);
    }

    private void reloadForUser(int userId, boolean applyChanges) {
        final ContentResolver resolver = mService.mContext.getContentResolver();
        final String rawPackages = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_PACKAGES, userId);
        final String rawWechatMp = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_WECHAT_MP, userId);

        // Default WeChat Mini Programs to MODE_TALL_2_3 when unset
        final int wechatMpMode = TextUtils.isEmpty(rawWechatMp)
                ? MODE_TALL_2_3
                : parseMode(rawWechatMp, MODE_TALL_2_3);
        final Map<String, Integer> parsedMap = parsePackagesSpec(rawPackages);

        final Snapshot oldSnapshot = mSnapshot;
        final Snapshot newSnapshot = new Snapshot(userId, wechatMpMode, parsedMap);
        mSnapshot = newSnapshot;

        if (!applyChanges) {
            return;
        }

        final boolean wechatMpChanged = oldSnapshot.wechatMpMode != newSnapshot.wechatMpMode;
        final ArraySet<String> changedPackages = new ArraySet<>();
        for (Map.Entry<String, Integer> entry : oldSnapshot.packageModes.entrySet()) {
            final int newMode = newSnapshot.packageModes.getOrDefault(entry.getKey(), MODE_DEFAULT);
            if (entry.getValue() != newMode) {
                changedPackages.add(entry.getKey());
            }
        }
        for (Map.Entry<String, Integer> entry : newSnapshot.packageModes.entrySet()) {
            final int oldMode = oldSnapshot.packageModes.getOrDefault(entry.getKey(), MODE_DEFAULT);
            if (entry.getValue() != oldMode) {
                changedPackages.add(entry.getKey());
            }
        }

        if (!wechatMpChanged && changedPackages.isEmpty()) {
            return;
        }

        applyLiveRuleUpdates(changedPackages, wechatMpChanged);
    }

    private void applyLiveRuleUpdates(@NonNull Set<String> changedPackages,
            boolean wechatMpChanged) {
        final ArrayList<WindowProcessController> processesToKill = new ArrayList<>();
        synchronized (mService.mGlobalLock) {
            final ArraySet<WindowProcessController> restartedVisibleProcs = new ArraySet<>();
            mService.mRootWindowContainer.forAllActivities(ar -> {
                if (ar.packageName == null) {
                    return;
                }
                final boolean matchPkg = changedPackages.contains(ar.packageName);
                final boolean matchWechatMp = wechatMpChanged && isWechatMiniProgramActivity(ar);
                if (!matchPkg && !matchWechatMp) {
                    return;
                }
                ar.recomputeConfiguration();
                if (ar.app != null && (ar.isVisible() || ar.isVisibleRequested())) {
                    if (restartedVisibleProcs.add(ar.app)) {
                        ar.restartProcessIfVisible();
                    }
                }
            });

            final SparseArray<WindowProcessController> pidMap = mService.mProcessMap.getPidMap();
            for (int i = pidMap.size() - 1; i >= 0; i--) {
                final WindowProcessController proc = pidMap.valueAt(i);
                if (proc == null || proc.mInfo == null || restartedVisibleProcs.contains(proc)) {
                    continue;
                }
                final String pkg = proc.mInfo.packageName;
                if (pkg == null) {
                    continue;
                }
                final boolean matchWechatMpProc = wechatMpChanged
                        && WECHAT_PACKAGE.equals(pkg)
                        && proc.mName != null
                        && proc.mName.contains(WECHAT_APPBRAND_PROC_TOKEN);
                final boolean matchPkgProc = changedPackages.contains(pkg)
                        && (!WECHAT_PACKAGE.equals(pkg)
                                || proc.mName == null
                                || !proc.mName.contains(WECHAT_APPBRAND_PROC_TOKEN));
                if (matchWechatMpProc || matchPkgProc) {
                    processesToKill.add(proc);
                }
            }
        }

        for (int i = 0; i < processesToKill.size(); i++) {
            final WindowProcessController proc = processesToKill.get(i);
            Slog.i(TAG, "Killing background process " + proc.mName + " (pid=" + proc.getPid()
                    + ") to apply updated P26 screen compat mode");
            android.os.Process.killProcessQuiet(proc.getPid());
        }
    }

    /**
     * Step 1 hook called in {@link ActivityRecord#resolveOverrideConfiguration} right before
     * {@code updateResolvedBoundsPosition} so AOSP horizontal reachability offsets our portrait
     * pillarbox bounds cleanly.
     */
    boolean prepareActivityBoundsIfNeeded(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode == MODE_DEFAULT) {
            return false;
        }

        final DisplayContent dc = getDisplayContent(ar);
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (parentBounds.isEmpty() || !isSquarePrimaryDisplay(dc, parentBounds)) {
            return false;
        }

        if (mode == MODE_FOLD_600) {
            resolvedConfig.densityDpi = DPI_FOLD_600;
            return true;
        }

        // Tall portrait modes (2:3 or 9:16): skip letterboxing if the activity explicitly locks
        // landscape (e.g. fullscreen video playback inside a Mini Program or app).
        if (ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return false;
        }

        final float targetAspect = (mode == MODE_TALL_2_3) ? ASPECT_TALL_2_3 : ASPECT_TALL_16_9;
        final int targetDpi = (mode == MODE_TALL_2_3) ? DPI_TALL_2_3 : DPI_TALL_16_9;
        final int fullHeight = parentBounds.height();
        final int targetWidth = Math.min(parentBounds.width(),
                (int) (fullHeight / targetAspect + 0.5f));

        final Rect initialBounds = new Rect(
                parentBounds.left,
                parentBounds.top,
                parentBounds.left + targetWidth,
                parentBounds.bottom);
        resolvedConfig.windowConfiguration.setBounds(initialBounds);
        resolvedConfig.windowConfiguration.setAppBounds(new Rect(initialBounds));
        resolvedConfig.densityDpi = targetDpi;
        ar.mAppCompatController.getAspectRatioPolicy()
                .setLetterboxBoundsForAspectRatio(new Rect(initialBounds));
        return true;
    }

    /**
     * Step 2 hook called in {@link ActivityRecord#resolveOverrideConfiguration} right after
     * {@code updateResolvedBoundsPosition} and before {@code providesMaxBounds} /
     * {@code applySizeOverrideIfNeeded}, writing explicit dp dimensions so parent sw553dp caps
     * and legacy inset overrides cannot clobber the compat configuration.
     */
    void finalizeActivityConfigIfNeeded(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode == MODE_DEFAULT) {
            return;
        }

        final DisplayContent dc = getDisplayContent(ar);
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (dc == null || parentBounds.isEmpty() || !isSquarePrimaryDisplay(dc, parentBounds)) {
            return;
        }

        if (mode != MODE_FOLD_600
                && ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return;
        }

        final int targetDpi = getDpiForMode(mode);
        final float density = targetDpi * DisplayMetrics.DENSITY_DEFAULT_SCALE;

        final Rect resolvedBounds = resolvedConfig.windowConfiguration.getBounds();
        final Rect effectiveBounds = resolvedBounds.isEmpty() ? parentBounds : resolvedBounds;

        if (mode == MODE_TALL_2_3 || mode == MODE_TALL_16_9) {
            // Keep letterbox inner bounds synchronized after horizontal reachability offset.
            ar.mAppCompatController.getAspectRatioPolicy()
                    .setLetterboxBoundsForAspectRatio(new Rect(effectiveBounds));
        }

        final ApplicationInfo appInfo = ar.info.applicationInfo;
        final boolean useLegacyInsets =
                !appInfo.isChangeEnabled(INSETS_DECOUPLED_CONFIGURATION_ENFORCED)
                        && !appInfo.isChangeEnabled(OVERRIDE_ENABLE_INSETS_DECOUPLED_CONFIGURATION);

        final Rect appBounds = new Rect(effectiveBounds);
        final Rect configBounds = new Rect(effectiveBounds);
        if (useLegacyInsets) {
            int rotation = parentConfig.windowConfiguration.getRotation();
            if (rotation == ROTATION_UNDEFINED) {
                rotation = dc.getRotation();
            }
            final DisplayInfo di = dc.getDisplayInfo();
            final DisplayPolicy.DecorInsets.Info decor = dc.getDisplayPolicy()
                    .getDecorInsetsInfo(rotation, di.logicalWidth, di.logicalHeight);
            appBounds.intersect(decor.mOverrideNonDecorFrame);
            configBounds.intersect(decor.mOverrideConfigFrame);
        }

        resolvedConfig.windowConfiguration.setAppBounds(appBounds);
        resolvedConfig.densityDpi = targetDpi;
        resolvedConfig.screenWidthDp = Math.max(1, (int) (configBounds.width() / density + 0.5f));
        resolvedConfig.screenHeightDp = Math.max(1, (int) (configBounds.height() / density + 0.5f));
        resolvedConfig.smallestScreenWidthDp = Math.max(1, (int) (
                Math.min(effectiveBounds.width(), effectiveBounds.height()) / density + 0.5f));
        resolvedConfig.compatScreenWidthDp = resolvedConfig.screenWidthDp;
        resolvedConfig.compatScreenHeightDp = resolvedConfig.screenHeightDp;
        resolvedConfig.compatSmallestScreenWidthDp = resolvedConfig.smallestScreenWidthDp;

        if (mode == MODE_FOLD_600) {
            // Preserve parent orientation on 1:1 display even when top status bar inset makes
            // configBounds.width() slightly larger than configBounds.height().
            resolvedConfig.orientation = parentConfig.orientation;
            resolvedConfig.screenLayout = (WindowContainer.computeScreenLayout(
                    Configuration.resetScreenLayout(parentConfig.screenLayout),
                    resolvedConfig.screenWidthDp, resolvedConfig.screenHeightDp)
                    & ~Configuration.SCREENLAYOUT_SIZE_MASK)
                    | Configuration.SCREENLAYOUT_SIZE_LARGE;
        } else {
            resolvedConfig.orientation = ORIENTATION_PORTRAIT;
            resolvedConfig.screenLayout = WindowContainer.computeScreenLayout(
                    Configuration.resetScreenLayout(parentConfig.screenLayout),
                    resolvedConfig.screenWidthDp, resolvedConfig.screenHeightDp);
        }
    }

    /**
     * Hook called in {@link WindowProcessController#resolveOverrideConfiguration} so SDKs and
     * WeChat {@code :appbrand*} JS runtimes reading {@code ApplicationContext.getResources()}
     * receive consistent bounds, densityDpi, and swDp.
     */
    void applyToProcessIfNeeded(@NonNull WindowProcessController wpc,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        final int mode = resolveModeForProcess(wpc);
        if (mode == MODE_DEFAULT) {
            return;
        }

        final DisplayContent dc = mService.mWindowManager != null
                ? mService.mWindowManager.getDefaultDisplayContentLocked()
                : null;
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (dc == null || parentBounds.isEmpty() || !isSquarePrimaryDisplay(dc, parentBounds)) {
            return;
        }

        final int targetDpi = getDpiForMode(mode);
        final float density = targetDpi * DisplayMetrics.DENSITY_DEFAULT_SCALE;

        final Rect targetBounds;
        if (mode == MODE_FOLD_600) {
            targetBounds = new Rect(parentBounds);
        } else {
            final float aspect = (mode == MODE_TALL_2_3) ? ASPECT_TALL_2_3 : ASPECT_TALL_16_9;
            final int fullHeight = parentBounds.height();
            final int targetWidth = Math.min(parentBounds.width(),
                    (int) (fullHeight / aspect + 0.5f));
            final int left = parentBounds.left + (parentBounds.width() - targetWidth) / 2;
            targetBounds = new Rect(left, parentBounds.top, left + targetWidth,
                    parentBounds.bottom);
            resolvedConfig.windowConfiguration.setBounds(targetBounds);
        }

        resolvedConfig.windowConfiguration.setMaxBounds(targetBounds);
        resolvedConfig.windowConfiguration.setAppBounds(targetBounds);
        resolvedConfig.densityDpi = targetDpi;
        resolvedConfig.screenWidthDp = Math.max(1, (int) (targetBounds.width() / density + 0.5f));
        resolvedConfig.screenHeightDp = Math.max(1, (int) (targetBounds.height() / density + 0.5f));
        resolvedConfig.smallestScreenWidthDp = Math.max(1, (int) (
                Math.min(targetBounds.width(), targetBounds.height()) / density + 0.5f));
        resolvedConfig.compatScreenWidthDp = resolvedConfig.screenWidthDp;
        resolvedConfig.compatScreenHeightDp = resolvedConfig.screenHeightDp;
        resolvedConfig.compatSmallestScreenWidthDp = resolvedConfig.smallestScreenWidthDp;
        resolvedConfig.orientation = (mode == MODE_FOLD_600)
                ? parentConfig.orientation
                : ORIENTATION_PORTRAIT;
        if (mode == MODE_FOLD_600) {
            resolvedConfig.screenLayout = (WindowContainer.computeScreenLayout(
                    Configuration.resetScreenLayout(parentConfig.screenLayout),
                    resolvedConfig.screenWidthDp, resolvedConfig.screenHeightDp)
                    & ~Configuration.SCREENLAYOUT_SIZE_MASK)
                    | Configuration.SCREENLAYOUT_SIZE_LARGE;
        } else {
            resolvedConfig.screenLayout = WindowContainer.computeScreenLayout(
                    Configuration.resetScreenLayout(parentConfig.screenLayout),
                    resolvedConfig.screenWidthDp, resolvedConfig.screenHeightDp);
        }
    }

    @Nullable
    private static DisplayContent getDisplayContent(@NonNull ActivityRecord ar) {
        if (ar.mDisplayContent != null) {
            return ar.mDisplayContent;
        }
        final Task task = ar.getTask();
        return task != null ? task.mDisplayContent : null;
    }

    private int resolveModeForActivity(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig) {
        final String pkg = ar.packageName;
        if (pkg == null || EXEMPT_CORE_PACKAGES.contains(pkg)) {
            return MODE_DEFAULT;
        }
        int activityType = ar.getRequestedOverrideConfiguration()
                .windowConfiguration.getActivityType();
        if (activityType == ACTIVITY_TYPE_UNDEFINED) {
            activityType = parentConfig.windowConfiguration.getActivityType();
        }
        if (activityType == ACTIVITY_TYPE_UNDEFINED) {
            activityType = ar.getActivityType();
        }
        if (activityType != ACTIVITY_TYPE_STANDARD) {
            return MODE_DEFAULT;
        }
        int windowingMode = ar.getRequestedOverrideWindowingMode();
        if (windowingMode == WINDOWING_MODE_UNDEFINED) {
            windowingMode = parentConfig.windowConfiguration.getWindowingMode();
        }
        if (windowingMode != WINDOWING_MODE_FULLSCREEN) {
            return MODE_DEFAULT;
        }

        final Snapshot snapshot = mSnapshot;
        if (WECHAT_PACKAGE.equals(pkg) && isWechatMiniProgramActivity(ar)) {
            if (snapshot.wechatMpMode != MODE_DEFAULT) {
                return snapshot.wechatMpMode;
            }
        }
        return snapshot.packageModes.getOrDefault(pkg, MODE_DEFAULT);
    }

    private int resolveModeForProcess(@NonNull WindowProcessController wpc) {
        if (wpc.mInfo == null || wpc.mInfo.packageName == null) {
            return MODE_DEFAULT;
        }
        final String pkg = wpc.mInfo.packageName;
        if (EXEMPT_CORE_PACKAGES.contains(pkg)) {
            return MODE_DEFAULT;
        }
        final Snapshot snapshot = mSnapshot;
        if (WECHAT_PACKAGE.equals(pkg)
                && wpc.mName != null
                && wpc.mName.contains(WECHAT_APPBRAND_PROC_TOKEN)) {
            if (snapshot.wechatMpMode != MODE_DEFAULT) {
                return snapshot.wechatMpMode;
            }
        }
        return snapshot.packageModes.getOrDefault(pkg, MODE_DEFAULT);
    }

    private static boolean isWechatMiniProgramActivity(@NonNull ActivityRecord ar) {
        if (!WECHAT_PACKAGE.equals(ar.packageName)) {
            return false;
        }
        final ComponentName comp = ar.mActivityComponent;
        if (comp != null && comp.getClassName().startsWith(WECHAT_APPBRAND_CLASS_PREFIX)) {
            return true;
        }
        if (ar.info != null && ar.info.processName != null
                && ar.info.processName.contains(WECHAT_APPBRAND_PROC_TOKEN)) {
            return true;
        }
        final Task task = ar.getTask();
        if (task != null && task.realActivity != null
                && WECHAT_PACKAGE.equals(task.realActivity.getPackageName())
                && task.realActivity.getClassName().startsWith(WECHAT_APPBRAND_CLASS_PREFIX)) {
            return true;
        }
        return false;
    }

    private static boolean isSquarePrimaryDisplay(@Nullable DisplayContent dc,
            @NonNull Rect parentBounds) {
        if (dc == null || dc.getDisplayId() != DEFAULT_DISPLAY) {
            return false;
        }
        final int w = parentBounds.width();
        final int h = parentBounds.height();
        if (w <= 0 || h <= 0) {
            return false;
        }
        final float ratio = Math.max(w, h) / (float) Math.min(w, h);
        return ratio <= SQUARE_DISPLAY_MAX_RATIO;
    }

    private static int getDpiForMode(int mode) {
        switch (mode) {
            case MODE_FOLD_600:
                return DPI_FOLD_600;
            case MODE_TALL_2_3:
                return DPI_TALL_2_3;
            case MODE_TALL_16_9:
                return DPI_TALL_16_9;
            default:
                return DisplayMetrics.DENSITY_DEFAULT;
        }
    }

    private static int parseMode(@Nullable String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        switch (raw.trim()) {
            case VALUE_DEFAULT:
                return MODE_DEFAULT;
            case VALUE_FOLD_600:
                return MODE_FOLD_600;
            case VALUE_TALL_2_3:
                return MODE_TALL_2_3;
            case VALUE_TALL_16_9:
                return MODE_TALL_16_9;
            default:
                return fallback;
        }
    }

    private static String modeToString(int mode) {
        switch (mode) {
            case MODE_FOLD_600:
                return VALUE_FOLD_600;
            case MODE_TALL_2_3:
                return VALUE_TALL_2_3;
            case MODE_TALL_16_9:
                return VALUE_TALL_16_9;
            default:
                return VALUE_DEFAULT;
        }
    }

    @NonNull
    private static Map<String, Integer> parsePackagesSpec(@Nullable String spec) {
        if (TextUtils.isEmpty(spec)) {
            return Collections.emptyMap();
        }
        final ArrayMap<String, Integer> map = new ArrayMap<>();
        final String[] entries = spec.split(";");
        for (int i = 0; i < entries.length; i++) {
            final String entry = entries[i].trim();
            if (entry.isEmpty()) {
                continue;
            }
            final int eq = entry.indexOf('=');
            if (eq <= 0 || eq >= entry.length() - 1) {
                continue;
            }
            final String pkg = entry.substring(0, eq).trim();
            final String modeStr = entry.substring(eq + 1).trim();
            if (pkg.isEmpty() || EXEMPT_CORE_PACKAGES.contains(pkg)) {
                continue;
            }
            final int mode = parseMode(modeStr, MODE_DEFAULT);
            if (mode != MODE_DEFAULT) {
                map.put(pkg, mode);
            }
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    void dump(@NonNull PrintWriter pw, @NonNull String prefix) {
        final Snapshot s = mSnapshot;
        pw.println(prefix + "P26ScreenCompatPolicy (userId=" + s.userId + "):");
        pw.println(prefix + "  wechatMpMode=" + modeToString(s.wechatMpMode));
        for (Map.Entry<String, Integer> e : s.packageModes.entrySet()) {
            pw.println(prefix + "  " + e.getKey() + "=" + modeToString(e.getValue()));
        }
    }
}
