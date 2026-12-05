/*
 * Copyright (C) 2026 The Android Open Source Project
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
import android.content.res.Resources;
import android.database.ContentObserver;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.DisplayMetrics;
import android.util.Slog;
import android.util.SparseArray;
import android.view.DisplayInfo;

import com.android.internal.R;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Universal, resolution-independent per-app and embedded mini-program screen compatibility policy
 * for square and near-square displays (1:1, 6:5, 5:4, 4:3, etc.).
 *
 * <p>Rather than hardcoding device-specific DPI constants, target logical dimensions in {@code dp}
 * are read from framework RRO resources ({@code config_squareScreenCompat*}) and mapped dynamically
 * to any physical panel resolution:
 * <ul>
 *     <li>{@link #MODE_DEFAULT}: Native fullscreen at system density.
 *     <li>{@link #MODE_FOLD_600}: Fullscreen without black bars, scaling {@code densityDpi} so
 *         {@code smallestScreenWidthDp >= config_squareScreenCompatFoldTargetSwDp} (default 606dp)
 *         to unlock foldable/medium {@code WindowSizeClass} layouts (e.g. Instagram).
 *     <li>{@link #MODE_TALL_2_3}: Centered/reachable 2:3 portrait viewport targeting 480x720dp
 *         (1125rpx) by default.
 *     <li>{@link #MODE_TALL_16_9}: Centered/reachable 9:16 portrait viewport targeting 432x768dp
 *         (1333rpx) by default.
 * </ul>
 */
final class SquareScreenCompatPolicy {

    private static final String TAG = "SquareScreenCompat";

    static final String SECURE_KEY_PACKAGES = "square_screen_compat_packages";
    static final String SECURE_KEY_MINI_PROGRAM = "square_screen_compat_wechat_mp";

    // Legacy P26 Settings.Secure keys retained as transparent read fallbacks.
    private static final String LEGACY_SECURE_KEY_PACKAGES = "p26_screen_compat_packages";
    private static final String LEGACY_SECURE_KEY_MINI_PROGRAM = "p26_screen_compat_wechat_mp";

    static final String VALUE_DEFAULT = "default";
    static final String VALUE_FOLD_600 = "fold_600";
    static final String VALUE_TALL_2_3 = "tall_2_3";
    static final String VALUE_TALL_16_9 = "tall_16_9";

    static final int MODE_DEFAULT = 0;
    static final int MODE_FOLD_600 = 1;
    static final int MODE_TALL_2_3 = 2;
    static final int MODE_TALL_16_9 = 3;

    private static final float ASPECT_TALL_2_3 = 1.5f;         // 3:2 height:width
    private static final float ASPECT_TALL_16_9 = 16f / 9f;    // 16:9 height:width

    private static final int MIN_SAFE_DPI = DisplayMetrics.DENSITY_LOW;
    private static final int MAX_SAFE_DPI = DisplayMetrics.DENSITY_XXXHIGH;

    private static final String COMPAT_APP_PACKAGE = "com.android.squarescreencompat";

    /**
     * Descriptor for an embedded sub-application container (such as WeChat AppBrand Mini Programs)
     * that runs in dedicated Activities/Tasks and child processes inside a host super-app, allowing
     * independent viewport adaptation without affecting the host app's main UI.
     */
    private static final class EmbeddedContainerRule {
        final String id;
        final String hostPackage;
        final String[] activityClassPrefixes;
        final String[] processTokens;
        final boolean matchTaskRoot;

        EmbeddedContainerRule(@NonNull String id, @NonNull String hostPackage,
                @NonNull String[] activityClassPrefixes, @NonNull String[] processTokens,
                boolean matchTaskRoot) {
            this.id = id;
            this.hostPackage = hostPackage;
            this.activityClassPrefixes = activityClassPrefixes;
            this.processTokens = processTokens;
            this.matchTaskRoot = matchTaskRoot;
        }

        boolean matchesActivity(@NonNull ActivityRecord ar) {
            if (!hostPackage.equals(ar.packageName)) {
                return false;
            }
            final ComponentName comp = ar.mActivityComponent;
            if (comp != null && startsWithAny(comp.getClassName(), activityClassPrefixes)) {
                return true;
            }
            if (ar.info != null && ar.info.processName != null
                    && containsAny(ar.info.processName, processTokens)) {
                return true;
            }
            if (matchTaskRoot) {
                final Task task = ar.getTask();
                if (task != null && task.realActivity != null
                        && hostPackage.equals(task.realActivity.getPackageName())
                        && startsWithAny(
                                task.realActivity.getClassName(), activityClassPrefixes)) {
                    return true;
                }
            }
            return false;
        }

        boolean matchesProcess(@NonNull WindowProcessController wpc) {
            if (wpc.mInfo == null || !hostPackage.equals(wpc.mInfo.packageName)) {
                return false;
            }
            return wpc.mName != null && containsAny(wpc.mName, processTokens);
        }

        private static boolean startsWithAny(@NonNull String value, @NonNull String[] prefixes) {
            for (int i = 0; i < prefixes.length; i++) {
                if (value.startsWith(prefixes[i])) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean containsAny(@NonNull String value, @NonNull String[] tokens) {
        for (int i = 0; i < tokens.length; i++) {
            if (value.contains(tokens[i])) {
                return true;
            }
        }
        return false;
    }

    private static final List<EmbeddedContainerRule> EMBEDDED_CONTAINERS = List.of(
            new EmbeddedContainerRule(
                    "wechat_mp",
                    "com.tencent.mm",
                    new String[] { "com.tencent.mm.plugin.appbrand." },
                    new String[] { ":appbrand" },
                    /* matchTaskRoot= */ true)
    );

    /**
     * Optional component-prefix rule parsed from {@code pkg/classPrefix=mode} entries in
     * {@link #SECURE_KEY_PACKAGES}.
     */
    private static final class ComponentPrefixOverride {
        final String packageName;
        final String classPrefix;
        final int mode;

        ComponentPrefixOverride(@NonNull String packageName, @NonNull String classPrefix,
                int mode) {
            this.packageName = packageName;
            this.classPrefix = classPrefix;
            this.mode = mode;
        }

        boolean matches(@NonNull ActivityRecord ar) {
            if (!packageName.equals(ar.packageName)) {
                return false;
            }
            final ComponentName comp = ar.mActivityComponent;
            if (comp != null && expandClassName(packageName, comp.getClassName())
                    .startsWith(classPrefix)) {
                return true;
            }
            final Task task = ar.getTask();
            return task != null && task.realActivity != null
                    && packageName.equals(task.realActivity.getPackageName())
                    && expandClassName(packageName, task.realActivity.getClassName())
                            .startsWith(classPrefix);
        }
    }

    private static final class Snapshot {
        final int userId;
        final int miniProgramMode;
        final Map<String, Integer> packageModes;
        final List<ComponentPrefixOverride> componentOverrides;

        Snapshot(int userId, int miniProgramMode, Map<String, Integer> packageModes,
                List<ComponentPrefixOverride> componentOverrides) {
            this.userId = userId;
            this.miniProgramMode = miniProgramMode;
            this.packageModes = packageModes;
            this.componentOverrides = componentOverrides;
        }
    }

    private final ActivityTaskManagerService mService;
    private final Handler mHandler;

    private boolean mEnabled = true;
    private float mMaxSquareAspectRatio = 1.45f;
    private int mFoldTargetSwDp = 606;
    private int mTall23HeightDp = 720;
    private int mTall169HeightDp = 768;
    private int mDefaultMiniProgramMode = MODE_TALL_2_3;
    private Set<String> mExemptPackages = buildBaseExemptSet(null);

    private volatile Snapshot mSnapshot = new Snapshot(
            UserHandle.USER_SYSTEM, MODE_TALL_2_3, Collections.emptyMap(), Collections.emptyList());
    private ContentObserver mSettingsObserver;

    SquareScreenCompatPolicy(@NonNull ActivityTaskManagerService service,
            @NonNull Handler handler) {
        mService = service;
        mHandler = handler;
    }

    void onSystemProvidersInstalled() {
        loadDeviceConfigResources();
        if (!mEnabled) {
            return;
        }
        final ContentResolver resolver = mService.mContext.getContentResolver();
        mSettingsObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri, int flags) {
                reloadFromSettings(/* applyChanges= */ true);
            }
        };
        final String[] keys = new String[] {
                SECURE_KEY_PACKAGES,
                SECURE_KEY_MINI_PROGRAM,
                LEGACY_SECURE_KEY_PACKAGES,
                LEGACY_SECURE_KEY_MINI_PROGRAM,
        };
        for (int i = 0; i < keys.length; i++) {
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(keys[i]),
                    false /* notifyForDescendants */,
                    mSettingsObserver,
                    UserHandle.USER_ALL);
        }
        reloadFromSettings(/* applyChanges= */ false);
    }

    private void loadDeviceConfigResources() {
        final Resources res = mService.mContext.getResources();
        mEnabled = res.getBoolean(R.bool.config_squareScreenCompatEnabled);
        mMaxSquareAspectRatio = Math.max(1.0f,
                res.getFloat(R.dimen.config_squareScreenCompatMaxAspectRatio));
        mFoldTargetSwDp = Math.max(600,
                res.getInteger(R.integer.config_squareScreenCompatFoldTargetSwDp));
        mTall23HeightDp = Math.max(480,
                res.getInteger(R.integer.config_squareScreenCompatTall23HeightDp));
        mTall169HeightDp = Math.max(480,
                res.getInteger(R.integer.config_squareScreenCompatTall169HeightDp));
        mDefaultMiniProgramMode = parseMode(
                res.getString(R.string.config_squareScreenCompatDefaultMiniProgramMode),
                MODE_TALL_2_3);
        mExemptPackages = buildBaseExemptSet(
                res.getStringArray(R.array.config_squareScreenCompatExemptPackages));
    }

    @NonNull
    private static Set<String> buildBaseExemptSet(@Nullable String[] extraPackages) {
        final ArraySet<String> set = new ArraySet<>();
        set.add("android");
        set.add("com.android.systemui");
        set.add("com.android.settings");
        set.add(COMPAT_APP_PACKAGE);
        set.add("org.lineageos.settings.device");
        if (extraPackages != null) {
            for (int i = 0; i < extraPackages.length; i++) {
                if (!TextUtils.isEmpty(extraPackages[i])) {
                    set.add(extraPackages[i].trim());
                }
            }
        }
        return Collections.unmodifiableSet(set);
    }

    void onUserSwitched(int userId) {
        if (!mEnabled) {
            return;
        }
        mHandler.post(() -> reloadForUser(userId, /* applyChanges= */ true));
    }

    private void reloadFromSettings(boolean applyChanges) {
        reloadForUser(mService.getCurrentUserId(), applyChanges);
    }

    private void reloadForUser(int userId, boolean applyChanges) {
        final ContentResolver resolver = mService.mContext.getContentResolver();
        String rawPackages = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_PACKAGES, userId);
        if (rawPackages == null) {
            rawPackages = Settings.Secure.getStringForUser(
                    resolver, LEGACY_SECURE_KEY_PACKAGES, userId);
        }

        String rawMiniProgram = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_MINI_PROGRAM, userId);
        if (rawMiniProgram == null) {
            rawMiniProgram = Settings.Secure.getStringForUser(
                    resolver, LEGACY_SECURE_KEY_MINI_PROGRAM, userId);
        }

        final int miniProgramMode = TextUtils.isEmpty(rawMiniProgram)
                ? mDefaultMiniProgramMode
                : parseMode(rawMiniProgram, mDefaultMiniProgramMode);

        final ArrayMap<String, Integer> parsedPackages = new ArrayMap<>();
        final ArrayList<ComponentPrefixOverride> parsedComponents = new ArrayList<>();
        parsePackagesAndComponentsSpec(
                rawPackages, mExemptPackages, parsedPackages, parsedComponents);

        final Snapshot oldSnapshot = mSnapshot;
        final Snapshot newSnapshot = new Snapshot(
                userId,
                miniProgramMode,
                parsedPackages.isEmpty()
                        ? Collections.emptyMap() : Collections.unmodifiableMap(parsedPackages),
                parsedComponents.isEmpty()
                        ? Collections.emptyList() : Collections.unmodifiableList(parsedComponents));
        mSnapshot = newSnapshot;

        if (!applyChanges) {
            return;
        }

        final boolean miniProgramChanged = oldSnapshot.miniProgramMode != newSnapshot.miniProgramMode;
        final ArraySet<String> changedPackages = new ArraySet<>();
        collectDiffPackages(oldSnapshot.packageModes, newSnapshot.packageModes, changedPackages);
        collectDiffComponents(
                oldSnapshot.componentOverrides, newSnapshot.componentOverrides, changedPackages);

        if (!miniProgramChanged && changedPackages.isEmpty()) {
            return;
        }

        applyLiveRuleUpdates(changedPackages, miniProgramChanged);
    }

    private static void collectDiffPackages(@NonNull Map<String, Integer> oldMap,
            @NonNull Map<String, Integer> newMap, @NonNull Set<String> outChanged) {
        for (Map.Entry<String, Integer> entry : oldMap.entrySet()) {
            final int newMode = newMap.getOrDefault(entry.getKey(), MODE_DEFAULT);
            if (entry.getValue() != newMode) {
                outChanged.add(entry.getKey());
            }
        }
        for (Map.Entry<String, Integer> entry : newMap.entrySet()) {
            final int oldMode = oldMap.getOrDefault(entry.getKey(), MODE_DEFAULT);
            if (entry.getValue() != oldMode) {
                outChanged.add(entry.getKey());
            }
        }
    }

    private static void collectDiffComponents(@NonNull List<ComponentPrefixOverride> oldList,
            @NonNull List<ComponentPrefixOverride> newList, @NonNull Set<String> outChanged) {
        if (oldList.size() != newList.size()) {
            for (int i = 0; i < oldList.size(); i++) {
                outChanged.add(oldList.get(i).packageName);
            }
            for (int i = 0; i < newList.size(); i++) {
                outChanged.add(newList.get(i).packageName);
            }
            return;
        }
        for (int i = 0; i < newList.size(); i++) {
            final ComponentPrefixOverride a = oldList.get(i);
            final ComponentPrefixOverride b = newList.get(i);
            if (!a.packageName.equals(b.packageName)
                    || !a.classPrefix.equals(b.classPrefix)
                    || a.mode != b.mode) {
                outChanged.add(a.packageName);
                outChanged.add(b.packageName);
            }
        }
    }

    private void applyLiveRuleUpdates(@NonNull Set<String> changedPackages,
            boolean miniProgramChanged) {
        final ArrayList<WindowProcessController> processesToKill = new ArrayList<>();
        synchronized (mService.mGlobalLock) {
            final ArraySet<WindowProcessController> restartedVisibleProcs = new ArraySet<>();
            mService.mRootWindowContainer.forAllActivities(ar -> {
                if (ar.packageName == null) {
                    return;
                }
                final boolean matchPkg = changedPackages.contains(ar.packageName);
                final boolean matchEmbedded = miniProgramChanged && matchesEmbeddedContainer(ar);
                if (!matchPkg && !matchEmbedded) {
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
                final boolean isEmbeddedProc = matchesEmbeddedContainerProcess(proc);
                final boolean matchEmbedded = miniProgramChanged && isEmbeddedProc;
                final boolean matchHostPkg = changedPackages.contains(pkg) && !isEmbeddedProc;
                if (matchEmbedded || matchHostPkg) {
                    processesToKill.add(proc);
                }
            }
        }

        for (int i = 0; i < processesToKill.size(); i++) {
            final WindowProcessController proc = processesToKill.get(i);
            Slog.i(TAG, "Killing background process " + proc.mName + " (pid=" + proc.getPid()
                    + ") to apply updated square screen compat mode");
            Process.killProcessQuiet(proc.getPid());
        }
    }

    /**
     * Step 1 hook called in {@link ActivityRecord#resolveOverrideConfiguration} right before
     * {@code updateResolvedBoundsPosition} so AOSP horizontal reachability offsets portrait
     * pillarbox bounds cleanly.
     */
    boolean prepareActivityBoundsIfNeeded(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        if (!mEnabled) {
            return false;
        }
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode == MODE_DEFAULT) {
            return false;
        }

        final DisplayContent dc = getDisplayContent(ar);
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (parentBounds.isEmpty() || !isEligibleNearSquareDisplay(dc, parentBounds)) {
            return false;
        }

        final int parentDpi = resolveBaseDpi(parentConfig, dc);
        final int targetDpi = computeTargetDpi(mode, parentBounds, parentDpi);

        if (mode == MODE_FOLD_600) {
            resolvedConfig.densityDpi = targetDpi;
            return true;
        }

        // Tall portrait modes (2:3 or 9:16): skip letterboxing if the activity explicitly locks
        // landscape (e.g. fullscreen video playback inside a Mini Program or app).
        if (ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return false;
        }

        final float targetAspect = (mode == MODE_TALL_2_3) ? ASPECT_TALL_2_3 : ASPECT_TALL_16_9;
        final int fullHeight = parentBounds.height();
        final int targetWidth = Math.min(parentBounds.width(),
                Math.round(fullHeight / targetAspect));

        final Rect initialBounds = new Rect(
                parentBounds.left,
                parentBounds.top,
                parentBounds.left + targetWidth,
                parentBounds.bottom);
        resolvedConfig.windowConfiguration.setBounds(initialBounds);
        resolvedConfig.windowConfiguration.setAppBounds(new Rect(initialBounds));
        resolvedConfig.densityDpi = targetDpi;
        notifyLetterboxBoundsForAspectRatio(ar, new Rect(initialBounds));
        return true;
    }

    /**
     * Step 2 hook called in {@link ActivityRecord#resolveOverrideConfiguration} right after
     * {@code updateResolvedBoundsPosition} and before {@code providesMaxBounds} /
     * {@code applySizeOverrideIfNeeded}, writing explicit dp dimensions derived from the dynamic
     * target DPI so parent smallest-width caps and legacy inset overrides cannot clobber it.
     */
    void finalizeActivityConfigIfNeeded(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        if (!mEnabled) {
            return;
        }
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode == MODE_DEFAULT) {
            return;
        }

        final DisplayContent dc = getDisplayContent(ar);
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (dc == null || parentBounds.isEmpty()
                || !isEligibleNearSquareDisplay(dc, parentBounds)) {
            return;
        }

        if (mode != MODE_FOLD_600
                && ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return;
        }

        final int parentDpi = resolveBaseDpi(parentConfig, dc);
        final int targetDpi = computeTargetDpi(mode, parentBounds, parentDpi);
        final float density = targetDpi * DisplayMetrics.DENSITY_DEFAULT_SCALE;

        final Rect resolvedBounds = resolvedConfig.windowConfiguration.getBounds();
        final Rect effectiveBounds = resolvedBounds.isEmpty() ? parentBounds : resolvedBounds;

        if (mode == MODE_TALL_2_3 || mode == MODE_TALL_16_9) {
            notifyLetterboxBoundsForAspectRatio(ar, new Rect(effectiveBounds));
            resolvedConfig.windowConfiguration.setMaxBounds(new Rect(effectiveBounds));
        }

        final boolean useLegacyInsets = shouldUseLegacyInsetsForConfig(ar.info.applicationInfo);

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
     * mini-program JS runtimes reading {@code ApplicationContext.getResources()} receive
     * consistent bounds, densityDpi, and smallestScreenWidthDp.
     */
    void applyToProcessIfNeeded(@NonNull WindowProcessController wpc,
            @NonNull Configuration parentConfig, @NonNull Configuration resolvedConfig) {
        if (!mEnabled) {
            return;
        }
        final int mode = resolveModeForProcess(wpc);
        if (mode == MODE_DEFAULT) {
            return;
        }

        final DisplayContent dc = mService.mWindowManager != null
                ? mService.mWindowManager.getDefaultDisplayContentLocked()
                : null;
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (dc == null || parentBounds.isEmpty()
                || !isEligibleNearSquareDisplay(dc, parentBounds)) {
            return;
        }

        final int parentDpi = resolveBaseDpi(parentConfig, dc);
        final int targetDpi = computeTargetDpi(mode, parentBounds, parentDpi);
        final float density = targetDpi * DisplayMetrics.DENSITY_DEFAULT_SCALE;

        final Rect targetBounds;
        if (mode == MODE_FOLD_600) {
            targetBounds = new Rect(parentBounds);
        } else {
            final float aspect = (mode == MODE_TALL_2_3) ? ASPECT_TALL_2_3 : ASPECT_TALL_16_9;
            final int fullHeight = parentBounds.height();
            final int targetWidth = Math.min(parentBounds.width(),
                    Math.round(fullHeight / aspect));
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

    private int computeTargetDpi(int mode, @NonNull Rect parentBounds, int parentDpi) {
        final int computed;
        switch (mode) {
            case MODE_FOLD_600: {
                final int shortSidePx = Math.min(parentBounds.width(), parentBounds.height());
                computed = (int) Math.floor(
                        (shortSidePx * (double) DisplayMetrics.DENSITY_DEFAULT) / mFoldTargetSwDp);
                break;
            }
            case MODE_TALL_2_3: {
                computed = Math.round((parentBounds.height()
                        * (float) DisplayMetrics.DENSITY_DEFAULT) / mTall23HeightDp);
                break;
            }
            case MODE_TALL_16_9: {
                computed = Math.round((parentBounds.height()
                        * (float) DisplayMetrics.DENSITY_DEFAULT) / mTall169HeightDp);
                break;
            }
            default:
                return parentDpi;
        }
        final int capped = Math.min(parentDpi, computed);
        return Math.max(MIN_SAFE_DPI, Math.min(MAX_SAFE_DPI, capped));
    }

    private static int resolveBaseDpi(@NonNull Configuration parentConfig,
            @Nullable DisplayContent dc) {
        if (parentConfig.densityDpi > 0) {
            return parentConfig.densityDpi;
        }
        if (dc != null && dc.mBaseDisplayDensity > 0) {
            return dc.mBaseDisplayDensity;
        }
        return DisplayMetrics.DENSITY_DEVICE_STABLE;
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
        if (pkg == null
                || UserHandle.getAppId(ar.getUid()) == Process.SYSTEM_UID
                || mExemptPackages.contains(pkg)) {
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
        final List<ComponentPrefixOverride> compRules = snapshot.componentOverrides;
        for (int i = 0; i < compRules.size(); i++) {
            final ComponentPrefixOverride rule = compRules.get(i);
            if (rule.matches(ar)) {
                return rule.mode;
            }
        }
        if (matchesEmbeddedContainer(ar) && snapshot.miniProgramMode != MODE_DEFAULT) {
            return snapshot.miniProgramMode;
        }
        return snapshot.packageModes.getOrDefault(pkg, MODE_DEFAULT);
    }

    private int resolveModeForProcess(@NonNull WindowProcessController wpc) {
        if (wpc.mInfo == null || wpc.mInfo.packageName == null) {
            return MODE_DEFAULT;
        }
        final String pkg = wpc.mInfo.packageName;
        if (UserHandle.getAppId(wpc.mUid) == Process.SYSTEM_UID
                || wpc == mService.mHomeProcess
                || mExemptPackages.contains(pkg)) {
            return MODE_DEFAULT;
        }
        final Snapshot snapshot = mSnapshot;
        if (matchesEmbeddedContainerProcess(wpc) && snapshot.miniProgramMode != MODE_DEFAULT) {
            return snapshot.miniProgramMode;
        }
        return snapshot.packageModes.getOrDefault(pkg, MODE_DEFAULT);
    }

    private static boolean matchesEmbeddedContainer(@NonNull ActivityRecord ar) {
        for (int i = 0; i < EMBEDDED_CONTAINERS.size(); i++) {
            if (EMBEDDED_CONTAINERS.get(i).matchesActivity(ar)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesEmbeddedContainerProcess(@NonNull WindowProcessController wpc) {
        for (int i = 0; i < EMBEDDED_CONTAINERS.size(); i++) {
            if (EMBEDDED_CONTAINERS.get(i).matchesProcess(wpc)) {
                return true;
            }
        }
        return false;
    }

    private boolean isEligibleNearSquareDisplay(@Nullable DisplayContent dc,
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
        return ratio <= mMaxSquareAspectRatio;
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
    private static String expandClassName(@NonNull String pkg, @NonNull String cls) {
        return cls.startsWith(".") ? (pkg + cls) : cls;
    }

    private static void parsePackagesAndComponentsSpec(@Nullable String spec,
            @NonNull Set<String> exemptPackages,
            @NonNull Map<String, Integer> outPackageModes,
            @NonNull List<ComponentPrefixOverride> outComponents) {
        if (TextUtils.isEmpty(spec)) {
            return;
        }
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
            final String target = entry.substring(0, eq).trim();
            final String modeStr = entry.substring(eq + 1).trim();
            final int mode = parseMode(modeStr, MODE_DEFAULT);
            if (mode == MODE_DEFAULT || target.isEmpty()) {
                continue;
            }

            final int slash = target.indexOf('/');
            if (slash > 0 && slash < target.length() - 1) {
                final String pkg = target.substring(0, slash).trim();
                final String rawPrefix = target.substring(slash + 1).trim();
                if (!pkg.isEmpty() && !rawPrefix.isEmpty() && !exemptPackages.contains(pkg)) {
                    outComponents.add(new ComponentPrefixOverride(
                            pkg, expandClassName(pkg, rawPrefix), mode));
                }
            } else if (!exemptPackages.contains(target)) {
                outPackageModes.put(target, mode);
            }
        }
    }

    void dump(@NonNull PrintWriter pw, @NonNull String prefix) {
        final Snapshot s = mSnapshot;
        pw.println(prefix + "SquareScreenCompatPolicy (enabled=" + mEnabled
                + ", maxRatio=" + mMaxSquareAspectRatio
                + ", foldSwDp=" + mFoldTargetSwDp
                + ", userId=" + s.userId + "):");
        pw.println(prefix + "  miniProgramMode=" + modeToString(s.miniProgramMode));
        for (Map.Entry<String, Integer> e : s.packageModes.entrySet()) {
            pw.println(prefix + "  " + e.getKey() + "=" + modeToString(e.getValue()));
        }
        for (int i = 0; i < s.componentOverrides.size(); i++) {
            final ComponentPrefixOverride c = s.componentOverrides.get(i);
            pw.println(prefix + "  " + c.packageName + "/" + c.classPrefix
                    + "=" + modeToString(c.mode));
        }
    }

    // =========================================================================================
    // Platform-version adapter helpers (isolates Android 15+ WM changes from Android 14 AOSP)
    // =========================================================================================

    /**
     * Synchronizes aspect-ratio letterbox inner bounds on {@link ActivityRecord} so pure-black
     * pillarbox surfaces and double-tap horizontal reachability track the overridden viewport.
     *
     * <p>Android 14 AOSP backport note: {@code mAppCompatController} was extracted in Android 15.
     * On Android 14 AOSP, replace the body with {@code ar.setLetterboxBoundsForAspectRatio(bounds)}
     * (or assign package-private {@code ar.mLetterboxBoundsForAspectRatio = bounds}).
     */
    private static void notifyLetterboxBoundsForAspectRatio(@NonNull ActivityRecord ar,
            @NonNull Rect bounds) {
        ar.mAppCompatController.getAspectRatioPolicy().setLetterboxBoundsForAspectRatio(bounds);
    }

    /**
     * Returns whether {@code screenWidthDp}/{@code screenHeightDp} should subtract non-decor /
     * system-bar insets.
     *
     * <p>Android 14 AOSP backport note: {@code INSETS_DECOUPLED_CONFIGURATION_ENFORCED} was added
     * in Android 15 (API 35). On Android 14 AOSP, remove those two static imports and simply
     * {@code return true;}.
     */
    private static boolean shouldUseLegacyInsetsForConfig(@NonNull ApplicationInfo appInfo) {
        return !appInfo.isChangeEnabled(INSETS_DECOUPLED_CONFIGURATION_ENFORCED)
                && !appInfo.isChangeEnabled(OVERRIDE_ENABLE_INSETS_DECOUPLED_CONFIGURATION);
    }
}
