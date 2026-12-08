/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static android.app.ActivityManager.PROCESS_STATE_IMPORTANT_FOREGROUND;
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
import static android.view.Surface.ROTATION_270;
import static android.view.Surface.ROTATION_90;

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
import android.util.SparseIntArray;

import com.android.internal.R;
import com.android.internal.annotations.GuardedBy;
import com.android.server.LocalServices;
import com.android.server.pm.UserManagerInternal;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Universal, resolution-independent per-app and embedded mini-program screen compatibility policy
 * for square and near-square displays (1:1, 6:5, 5:4, 4:3, etc.).
 *
 * <p>Target logical dimensions in {@code dp} are read from framework RRO resources
 * ({@code config_squareScreenCompat*}) and mapped dynamically to any physical panel resolution:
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

    static final String SECURE_KEY_PACKAGES = Settings.Secure.SQUARE_SCREEN_COMPAT_PACKAGES;
    static final String SECURE_KEY_MINI_PROGRAM = Settings.Secure.SQUARE_SCREEN_COMPAT_WECHAT_MP;

    // Legacy P26 Settings.Secure keys retained as transparent read fallbacks.
    private static final String LEGACY_SECURE_KEY_PACKAGES =
            Settings.Secure.LEGACY_P26_SCREEN_COMPAT_PACKAGES;
    private static final String LEGACY_SECURE_KEY_MINI_PROGRAM =
            Settings.Secure.LEGACY_P26_SCREEN_COMPAT_WECHAT_MP;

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
    private static final String KILL_REASON = "squareScreenCompat";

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
            if (comp != null && startsWithAny(
                    expandClassName(hostPackage, comp.getClassName()), activityClassPrefixes)) {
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
                                expandClassName(hostPackage, task.realActivity.getClassName()),
                                activityClassPrefixes)) {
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

    private static final class ProcessKillTarget {
        final String processName;
        final int uid;
        final int pid;

        ProcessKillTarget(@NonNull String processName, int uid, int pid) {
            this.processName = processName;
            this.uid = uid;
            this.pid = pid;
        }
    }

    private final ActivityTaskManagerService mService;
    private final Handler mHandler;

    // Leaf lock protecting mSnapshotsByUser, mProfileParentByUser, and mLoadingUsers.
    // Never acquire mGlobalLock or UserManager locks while holding mSnapshotsLock.
    private final Object mSnapshotsLock = new Object();
    @GuardedBy("mSnapshotsLock")
    private final SparseArray<Snapshot> mSnapshotsByUser = new SparseArray<>();
    @GuardedBy("mSnapshotsLock")
    private final SparseIntArray mProfileParentByUser = new SparseIntArray();
    @GuardedBy("mSnapshotsLock")
    private final ArraySet<Integer> mLoadingUsers = new ArraySet<>();

    private volatile boolean mEnabled = true;
    private volatile float mMaxSquareAspectRatio = 1.45f;
    private volatile int mFoldTargetSwDp = 606;
    private volatile int mTall23HeightDp = 720;
    private volatile int mTall169HeightDp = 768;
    private volatile int mDefaultMiniProgramMode = MODE_TALL_2_3;
    private volatile Set<String> mExemptPackages = buildBaseExemptSet(null);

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
            public void onChange(boolean selfChange, @NonNull Collection<Uri> uris, int flags,
                    @NonNull UserHandle user) {
                final int changedUserId = user.getIdentifier();
                if (changedUserId == UserHandle.USER_ALL) {
                    reloadAllUsers(/* applyChanges= */ true);
                } else {
                    reloadForUser(changedUserId, /* applyChanges= */ true);
                }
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
        reloadAllUsers(/* applyChanges= */ false);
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

    void onUserRemoved(int userId) {
        synchronized (mSnapshotsLock) {
            mSnapshotsByUser.remove(userId);
            mProfileParentByUser.delete(userId);
            mLoadingUsers.remove(userId);
        }
    }

    private void refreshProfileParents(@Nullable UserManagerInternal umi, @NonNull int[] userIds) {
        if (umi == null) {
            return;
        }
        final SparseIntArray mapping = new SparseIntArray(userIds.length);
        for (int i = 0; i < userIds.length; i++) {
            final int uid = userIds[i];
            mapping.put(uid, umi.getProfileParentId(uid));
        }
        synchronized (mSnapshotsLock) {
            for (int i = 0; i < mapping.size(); i++) {
                mProfileParentByUser.put(mapping.keyAt(i), mapping.valueAt(i));
            }
        }
    }

    private int resolveCachedRuleOwnerUserId(int userId) {
        synchronized (mSnapshotsLock) {
            final int idx = mProfileParentByUser.indexOfKey(userId);
            return idx >= 0 ? mProfileParentByUser.valueAt(idx) : userId;
        }
    }

    private void reloadAllUsers(boolean applyChanges) {
        final UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        final int[] userIds = umi != null
                ? umi.getUserIds()
                : new int[] { mService.getCurrentUserId() };
        refreshProfileParents(umi, userIds);
        final ArraySet<Integer> reloadedOwners = new ArraySet<>();
        for (int i = 0; i < userIds.length; i++) {
            final int ownerId = umi != null ? umi.getProfileParentId(userIds[i]) : userIds[i];
            if (reloadedOwners.add(ownerId)) {
                reloadForUser(ownerId, applyChanges);
            }
        }
    }

    @NonNull
    private Snapshot getSnapshotForUser(int userId) {
        final boolean scheduleLoad;
        final Snapshot fallback;
        synchronized (mSnapshotsLock) {
            final int parentIdx = mProfileParentByUser.indexOfKey(userId);
            final int ownerUserId = parentIdx >= 0
                    ? mProfileParentByUser.valueAt(parentIdx) : userId;
            final Snapshot existing = mSnapshotsByUser.get(ownerUserId);
            if (parentIdx >= 0 && existing != null) {
                return existing;
            }
            scheduleLoad = mLoadingUsers.add(userId);
            fallback = existing != null
                    ? existing : mSnapshotsByUser.get(mService.getCurrentUserId());
        }
        if (scheduleLoad) {
            mHandler.post(() -> reloadForUser(userId, /* applyChanges= */ true));
        }
        if (fallback != null) {
            return fallback;
        }
        return new Snapshot(
                userId, mDefaultMiniProgramMode, Collections.emptyMap(), Collections.emptyList());
    }

    private void reloadForUser(int rawUserId, boolean applyChanges) {
        final UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        if (umi != null) {
            refreshProfileParents(umi, umi.getUserIds());
        }
        final int ownerUserId = umi != null ? umi.getProfileParentId(rawUserId) : rawUserId;

        final ContentResolver resolver = mService.mContext.getContentResolver();
        String rawPackages = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_PACKAGES, ownerUserId);
        if (rawPackages == null) {
            rawPackages = Settings.Secure.getStringForUser(
                    resolver, LEGACY_SECURE_KEY_PACKAGES, ownerUserId);
        }

        String rawMiniProgram = Settings.Secure.getStringForUser(
                resolver, SECURE_KEY_MINI_PROGRAM, ownerUserId);
        if (rawMiniProgram == null) {
            rawMiniProgram = Settings.Secure.getStringForUser(
                    resolver, LEGACY_SECURE_KEY_MINI_PROGRAM, ownerUserId);
        }

        final int miniProgramMode = TextUtils.isEmpty(rawMiniProgram)
                ? mDefaultMiniProgramMode
                : parseMode(rawMiniProgram, mDefaultMiniProgramMode);

        final ArrayMap<String, Integer> parsedPackages = new ArrayMap<>();
        final ArrayList<ComponentPrefixOverride> parsedComponents = new ArrayList<>();
        parsePackagesAndComponentsSpec(
                rawPackages, mExemptPackages, parsedPackages, parsedComponents);

        final Snapshot newSnapshot = new Snapshot(
                ownerUserId,
                miniProgramMode,
                parsedPackages.isEmpty()
                        ? Collections.emptyMap() : Collections.unmodifiableMap(parsedPackages),
                parsedComponents.isEmpty()
                        ? Collections.emptyList() : Collections.unmodifiableList(parsedComponents));

        final Snapshot oldSnapshot;
        final boolean newlyMappedProfile = (rawUserId != ownerUserId);
        synchronized (mSnapshotsLock) {
            mProfileParentByUser.put(rawUserId, ownerUserId);
            mProfileParentByUser.put(ownerUserId, ownerUserId);
            oldSnapshot = mSnapshotsByUser.get(ownerUserId);
            mSnapshotsByUser.put(ownerUserId, newSnapshot);
            mLoadingUsers.remove(rawUserId);
            mLoadingUsers.remove(ownerUserId);
        }

        if (!applyChanges) {
            return;
        }

        final Snapshot baseline = (oldSnapshot != null && !newlyMappedProfile)
                ? oldSnapshot
                : new Snapshot(ownerUserId, mDefaultMiniProgramMode,
                        Collections.emptyMap(), Collections.emptyList());

        final boolean miniProgramChanged = baseline.miniProgramMode != newSnapshot.miniProgramMode;
        final ArraySet<String> changedPackages = new ArraySet<>();
        collectDiffPackages(baseline.packageModes, newSnapshot.packageModes, changedPackages);
        collectDiffComponents(
                baseline.componentOverrides, newSnapshot.componentOverrides, changedPackages);

        if (!miniProgramChanged && changedPackages.isEmpty()) {
            return;
        }

        applyLiveRuleUpdates(ownerUserId, changedPackages, miniProgramChanged);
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

    private void applyLiveRuleUpdates(int ownerUserId, @NonNull Set<String> changedPackages,
            boolean miniProgramChanged) {
        final ArrayList<ProcessKillTarget> processesToKill = new ArrayList<>();
        synchronized (mService.mGlobalLock) {
            final ArraySet<WindowProcessController> restartedVisibleProcs = new ArraySet<>();
            mService.mRootWindowContainer.forAllActivities(ar -> {
                if (resolveCachedRuleOwnerUserId(ar.mUserId) != ownerUserId
                        || ar.packageName == null) {
                    return;
                }
                final boolean isEmbedded = matchesEmbeddedContainer(ar);
                final boolean matched = isEmbedded
                        ? miniProgramChanged
                        : changedPackages.contains(ar.packageName);
                if (!matched) {
                    return;
                }

                // Clear sticky SizeCompatMode overrides (mCompatDisplayInsets & requested
                // densityDpi) BEFORE recomputing so unresizable/fixed-orientation tasks revert
                // cleanly to system DPI when switched back to MODE_DEFAULT.
                resetActivityCompatConfig(ar);
                ar.recomputeConfiguration();

                if (!ar.attachedToProcess() || ar.finishing) {
                    return;
                }
                if (ar.isVisible() || ar.isVisibleRequested()) {
                    final WindowProcessController proc = ar.app;
                    if (restartedVisibleProcs.contains(proc)) {
                        return;
                    }
                    if (tryRestartVisibleActivityProcess(ar)) {
                        restartedVisibleProcs.add(proc);
                    } else {
                        // Fallback when process-level restart is skipped (e.g. saved-state /
                        // foreground-service constraints): force an immediate in-place Activity
                        // configuration relaunch so the new mode still takes effect right away.
                        ensureActivityConfigUpdated(ar);
                    }
                } else {
                    // Ensure stopped/background activities recreate cleanly on next resume even if
                    // their host process is kept alive due to a foreground service.
                    ensureActivityConfigUpdated(ar);
                }
            });

            final SparseArray<WindowProcessController> pidMap = mService.mProcessMap.getPidMap();
            for (int i = pidMap.size() - 1; i >= 0; i--) {
                final WindowProcessController proc = pidMap.valueAt(i);
                if (proc == null
                        || resolveCachedRuleOwnerUserId(proc.mUserId) != ownerUserId
                        || proc.mInfo == null || proc.mName == null || proc.getPid() <= 0
                        || restartedVisibleProcs.contains(proc)) {
                    continue;
                }
                final String pkg = proc.mInfo.packageName;
                if (pkg == null) {
                    continue;
                }
                final boolean isEmbeddedProc = matchesEmbeddedContainerProcess(proc);
                final boolean matched = isEmbeddedProc
                        ? miniProgramChanged
                        : changedPackages.contains(pkg);
                if (!matched) {
                    continue;
                }
                // Never kill processes running foreground services (e.g. print spoolers, ongoing
                // VoIP/WeChat calls, POS peripherals) or active foreground UI; refresh their
                // Application override configuration in-place if no Activity currently drives it.
                if (proc.hasForegroundServices()
                        || proc.hasForegroundActivities()
                        || proc.getReportedProcState() <= PROCESS_STATE_IMPORTANT_FOREGROUND) {
                    if (!proc.registeredForActivityConfigChanges()) {
                        proc.onRequestedOverrideConfigurationChanged(
                                proc.getRequestedOverrideConfiguration());
                    }
                    continue;
                }
                processesToKill.add(new ProcessKillTarget(
                        proc.mName, proc.mUid, proc.getPid()));
            }
        }

        if (mService.mAmInternal != null) {
            for (int i = 0; i < processesToKill.size(); i++) {
                final ProcessKillTarget target = processesToKill.get(i);
                Slog.i(TAG, "Killing background process " + target.processName
                        + " (pid=" + target.pid + ", uid=" + target.uid
                        + ") via AMS to apply updated square screen compat mode");
                mService.mAmInternal.killProcess(target.processName, target.uid, KILL_REASON);
            }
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
            clearLetterboxBoundsForFullscreenMode(ar, resolvedConfig);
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

        final Rect appBounds = new Rect(effectiveBounds);
        final Rect configBounds = new Rect(effectiveBounds);
        if (shouldUseLegacyInsetsForActivity(ar)) {
            intersectLegacyDecorInsets(dc, parentConfig, appBounds, configBounds);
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
     * Hook called in {@link WindowProcessController#resolveOverrideConfiguration} ONLY when the
     * process does not yet have an active {@code mConfigActivityRecord} (e.g. during prewarmed
     * {@code Application.onCreate()}). Once an Activity attaches, {@link WindowProcessController}
     * inherits that Activity's exact resolved configuration automatically, keeping landscape video
     * and multi-window DPIs 100% consistent between {@code Application} and {@code Activity}.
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

        final Rect appBounds = new Rect(targetBounds);
        final Rect configBounds = new Rect(targetBounds);
        if (wpc.mInfo != null && shouldUseLegacyInsetsForConfig(wpc.mInfo)) {
            intersectLegacyDecorInsets(dc, parentConfig, appBounds, configBounds);
        }

        resolvedConfig.windowConfiguration.setMaxBounds(new Rect(targetBounds));
        resolvedConfig.windowConfiguration.setAppBounds(appBounds);
        resolvedConfig.densityDpi = targetDpi;
        resolvedConfig.screenWidthDp = Math.max(1, (int) (configBounds.width() / density + 0.5f));
        resolvedConfig.screenHeightDp = Math.max(1, (int) (configBounds.height() / density + 0.5f));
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

    /**
     * Suppresses AOSP {@code SizeCompatMode} ({@code AppCompatDisplayInsets} /
     * {@code CompatDisplayInsets}) while {@code ar} is actively managed by a non-default
     * {@link SquareScreenCompatPolicy} mode so WM Shell does not display a floating Size-Compat
     * restart button over unresizable portrait apps/games or lock stale parent bounds.
     */
    boolean shouldSuppressSizeCompat(@NonNull ActivityRecord ar) {
        if (!mEnabled) {
            return false;
        }
        DisplayContent dc = getDisplayContent(ar);
        if (dc == null && mService.mWindowManager != null) {
            dc = mService.mWindowManager.getDefaultDisplayContentLocked();
        }
        final Configuration parentConfig = ar.getParent() != null
                ? ar.getParent().getConfiguration()
                : (dc != null ? dc.getConfiguration() : null);
        if (parentConfig == null) {
            return false;
        }
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode == MODE_DEFAULT) {
            return false;
        }
        if (mode != MODE_FOLD_600
                && ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return false;
        }
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        return !parentBounds.isEmpty() && isEligibleNearSquareDisplay(dc, parentBounds);
    }

    /**
     * Returns {@code true} when {@code ar} is actively pillarboxed in {@link #MODE_TALL_2_3} or
     * {@link #MODE_TALL_16_9} on a square or near-square display, enabling double-tap horizontal
     * reachability even on early Android 14 BSPs whose {@code LetterboxUiController} checked
     * {@code parentConfiguration.orientation == ORIENTATION_LANDSCAPE}.
     */
    boolean isHorizontallyPillarboxed(@NonNull ActivityRecord ar,
            @NonNull Configuration parentConfig) {
        if (!mEnabled) {
            return false;
        }
        final int mode = resolveModeForActivity(ar, parentConfig);
        if (mode != MODE_TALL_2_3 && mode != MODE_TALL_16_9) {
            return false;
        }
        if (ar.getRequestedConfigurationOrientation() == ORIENTATION_LANDSCAPE) {
            return false;
        }
        final DisplayContent dc = getDisplayContent(ar);
        final Rect parentBounds = parentConfig.windowConfiguration.getBounds();
        if (dc == null || parentBounds.isEmpty()
                || !isEligibleNearSquareDisplay(dc, parentBounds)) {
            return false;
        }
        final Rect activityBounds = ar.getScreenResolvedBounds();
        return !activityBounds.isEmpty() && parentBounds.width() > activityBounds.width();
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

        final Snapshot snapshot = getSnapshotForUser(ar.mUserId);
        final List<ComponentPrefixOverride> compRules = snapshot.componentOverrides;
        for (int i = 0; i < compRules.size(); i++) {
            final ComponentPrefixOverride rule = compRules.get(i);
            if (rule.matches(ar)) {
                return rule.mode;
            }
        }
        // Embedded containers (e.g. WeChat Mini Programs) are strictly independent from the host
        // app: selecting MODE_DEFAULT ("System default 1:1") always yields true 1:1 fullscreen
        // rather than inheriting the host package's override.
        if (matchesEmbeddedContainer(ar)) {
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
        final Snapshot snapshot = getSnapshotForUser(wpc.mUserId);
        if (matchesEmbeddedContainerProcess(wpc)) {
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
        final int currentUserId = mService.getCurrentUserId();
        final Snapshot s = getSnapshotForUser(currentUserId);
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
     * Clears cached SizeCompatMode display insets and sticky {@code requestedOverrideConfiguration}
     * fields (such as {@code densityDpi} written by {@code updateAppCompatDisplayInsets()}).
     *
     * <p>Android 14 AOSP backport note: replace with {@code ar.clearSizeCompatMode();}.
     */
    private static void resetActivityCompatConfig(@NonNull ActivityRecord ar) {
        ar.resetCompatConfiguration();
    }

    /**
     * Attempts a visible process restart and returns {@code true} only if {@code ar} actually
     * transitioned into {@link ActivityRecord.State#RESTARTING_PROCESS}.
     *
     * <p>Android 14 AOSP backport note: guard with {@code !ar.hasSavedState()} before calling
     * {@code ar.restartProcessIfVisible()} because Android 14's {@code if (!mVisibleRequested ||
     * mHaveState)} path sets {@code RESTARTING_PROCESS} and then aborts without restarting when
     * {@code procState <= PROCESS_STATE_IMPORTANT_FOREGROUND}.
     */
    private static boolean tryRestartVisibleActivityProcess(@NonNull ActivityRecord ar) {
        if (!ar.isVisibleRequested() || ar.finishing || !ar.attachedToProcess()
                || ar.app.hasForegroundServices()) {
            return false;
        }
        ar.restartProcessIfVisible();
        return ar.isState(ActivityRecord.State.RESTARTING_PROCESS);
    }

    /**
     * Forces {@code ar} to re-evaluate and relaunch with its updated override configuration even
     * when its host process is not killed.
     *
     * <p>Android 14 AOSP backport note: dispatch dynamically to 1-arg (QPR3) or 3-arg (r1..QPR1)
     * {@code ActivityRecord.ensureActivityConfiguration}.
     */
    private static void ensureActivityConfigUpdated(@NonNull ActivityRecord ar) {
        ar.ensureActivityConfiguration(true /* ignoreVisibility */);
    }

    /**
     * Intersects {@code outAppBounds} and {@code outConfigBounds} with legacy system-bar decor
     * frames using dimensions aligned with {@code rotation}.
     *
     * <p>Android 14 AOSP backport note: use {@code decor.mNonDecorFrame} and
     * {@code decor.mConfigFrame}.
     */
    private static void intersectLegacyDecorInsets(@NonNull DisplayContent dc,
            @NonNull Configuration parentConfig, @NonNull Rect outAppBounds,
            @NonNull Rect outConfigBounds) {
        int rotation = parentConfig.windowConfiguration.getRotation();
        if (rotation == ROTATION_UNDEFINED) {
            rotation = dc.getRotation();
        }
        final boolean rotated = (rotation == ROTATION_90 || rotation == ROTATION_270);
        final int dw = rotated ? dc.mBaseDisplayHeight : dc.mBaseDisplayWidth;
        final int dh = rotated ? dc.mBaseDisplayWidth : dc.mBaseDisplayHeight;
        final DisplayPolicy.DecorInsets.Info decor = dc.getDisplayPolicy()
                .getDecorInsetsInfo(rotation, dw, dh);
        outAppBounds.intersect(decor.mOverrideNonDecorFrame);
        outConfigBounds.intersect(decor.mOverrideConfigFrame);
    }

    /**
     * Clears any manifest aspect-ratio letterbox bounds already computed earlier in
     * {@code ActivityRecord#resolveOverrideConfiguration} so {@link #MODE_FOLD_600} always renders
     * true fullscreen without black bars.
     *
     * <p>Android 14 AOSP backport note: call {@code ar.clearSquareCompatLetterbox();}.
     */
    private static void clearLetterboxBoundsForFullscreenMode(@NonNull ActivityRecord ar,
            @NonNull Configuration resolvedConfig) {
        resolvedConfig.windowConfiguration.setBounds(null);
        resolvedConfig.windowConfiguration.setAppBounds(null);
        ar.mAppCompatController.getAspectRatioPolicy().reset();
    }

    /**
     * Synchronizes aspect-ratio letterbox inner bounds on {@link ActivityRecord}.
     *
     * <p>Android 14 AOSP backport note: replace with {@code ar.markSquareCompatLetterboxed();}.
     */
    private static void notifyLetterboxBoundsForAspectRatio(@NonNull ActivityRecord ar,
            @NonNull Rect bounds) {
        ar.mAppCompatController.getAspectRatioPolicy().setLetterboxBoundsForAspectRatio(bounds);
    }

    /**
     * Returns whether {@code ar} should subtract legacy non-decor / system-bar insets from
     * {@code appBounds} and {@code screenWidthDp}/{@code screenHeightDp}.
     *
     * <p>Android 14 AOSP backport note: {@code return true;}.
     */
    private static boolean shouldUseLegacyInsetsForActivity(@NonNull ActivityRecord ar) {
        return ar.mOptOutEdgeToEdge || shouldUseLegacyInsetsForConfig(ar.info.applicationInfo);
    }

    /**
     * Returns whether {@code screenWidthDp}/{@code screenHeightDp} should subtract non-decor /
     * system-bar insets.
     *
     * <p>Android 14 AOSP backport note: remove API 35 static imports and {@code return true;}.
     */
    private static boolean shouldUseLegacyInsetsForConfig(@NonNull ApplicationInfo appInfo) {
        return !appInfo.isChangeEnabled(INSETS_DECOUPLED_CONFIGURATION_ENFORCED)
                && !appInfo.isChangeEnabled(OVERRIDE_ENABLE_INSETS_DECOUPLED_CONFIGURATION);
    }
}
