/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.android.wm.shell.common.split;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Slog;
import android.util.SparseIntArray;

import com.android.internal.annotations.VisibleForTesting;
import com.android.wm.shell.common.ShellExecutor;
import com.android.wm.shell.dagger.WMSingleton;
import com.android.wm.shell.shared.annotations.ShellBackgroundThread;
import com.android.wm.shell.shared.annotations.ShellMainThread;
import com.android.wm.shell.sysui.ShellController;
import com.android.wm.shell.sysui.ShellInit;
import com.android.wm.shell.sysui.UserChangeListener;

import java.io.PrintWriter;
import java.util.concurrent.atomic.AtomicLong;

import javax.inject.Inject;

/**
 * Manages square split-screen RRO feature gating, per-user {@link Settings.Secure} persistence
 * (via {@link ShellController.UserChangeListener} and {@link ShellBackgroundThread}), and
 * {@code 360dp} compact viewport target DPI calculation.
 *
 * <p>When {@code config_squareSplitEnhancementsEnabled} is {@code false}, this controller performs
 * no registrations or background I/O and leaves all split-screen execution paths identical to
 * unmodified AOSP.
 */
@WMSingleton
public class SquareSplitController {
    private static final String TAG = "SquareSplitController";

    /** {@link Settings.Secure#SQUARE_SPLIT_ORIENTATION} value for Left/Right split (default). */
    public static final int ORIENTATION_LEFT_RIGHT = 0;
    /** {@link Settings.Secure#SQUARE_SPLIT_ORIENTATION} value for Top/Bottom split. */
    public static final int ORIENTATION_TOP_BOTTOM = 1;

    /** {@link Settings.Secure#SQUARE_SPLIT_COMPACT_VIEWPORT} value when disabled. */
    public static final int COMPACT_VIEWPORT_DISABLED = 0;
    /** {@link Settings.Secure#SQUARE_SPLIT_COMPACT_VIEWPORT} value when enabled (default). */
    public static final int COMPACT_VIEWPORT_ENABLED = 1;

    private static final int MIN_TARGET_COMPACT_SW_DP = 240;
    private static final int MIN_SAFE_COMPACT_DPI = DisplayMetrics.DENSITY_LOW;

    /** Listener notified on {@code @ShellMainThread} when effective user preferences change. */
    public interface PreferenceChangeListener {
        /**
         * Called on {@code @ShellMainThread} when user switch or external {@link Settings.Secure}
         * change modifies the active user's square split orientation or compact viewport state.
         */
        void onSquareSplitPreferencesChanged(
                boolean orientationChanged, boolean compactViewportChanged);
    }

    private final Context mContext;
    private final ContentResolver mContentResolver;
    @Nullable private final ShellController mShellController;
    private final ShellExecutor mMainExecutor;
    private final ShellExecutor mBgExecutor;
    private final Handler mBgHandler;

    private final boolean mEnabled;
    private final int mTargetCompactSwDp;

    /** Monotonic generation incremented on every main-thread write or user switch. */
    private final AtomicLong mStateGeneration = new AtomicLong(0L);

    // Cached per-user orientation accessed on @ShellMainThread for instant user-switch lookup.
    private final SparseIntArray mUserOrientationCache = new SparseIntArray();

    // Last self-written values accessed on @ShellBackgroundThread to suppress self-write echoes.
    private volatile int mLastSelfWrittenUserId = -1;
    private volatile int mLastSelfWrittenOrientation = -1;

    private volatile int mCurrentUserId;
    private volatile boolean mIsLeftRightPreferred = true;

    private volatile boolean mObserverRegistered = false;
    @Nullable private PreferenceChangeListener mListener;

    private final ContentObserver mSettingsObserver;
    private final UserChangeListener mUserChangeListener = new UserChangeListener() {
        @Override
        public void onUserChanged(int newUserId, @NonNull Context userContext) {
            handleUserChangedOnMainThread(newUserId);
        }
    };

    @Inject
    public SquareSplitController(
            Context context,
            ShellInit shellInit,
            ShellController shellController,
            @ShellMainThread ShellExecutor mainExecutor,
            @ShellMainThread Handler mainHandler,
            @ShellBackgroundThread ShellExecutor bgExecutor,
            @ShellBackgroundThread Handler bgHandler) {
        mContext = context;
        mContentResolver = context.getContentResolver();
        mShellController = shellController;
        mMainExecutor = mainExecutor;
        mBgExecutor = bgExecutor;
        mBgHandler = bgHandler;

        final Resources res = context.getResources();
        mEnabled = res.getBoolean(
                com.android.internal.R.bool.config_squareSplitEnhancementsEnabled);
        mTargetCompactSwDp = Math.max(MIN_TARGET_COMPACT_SW_DP, res.getInteger(
                com.android.internal.R.integer.config_squareSplitCompactTargetSwDp));
        mCurrentUserId = ActivityManager.getCurrentUser();

        mSettingsObserver = new ContentObserver(mBgHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri, int flags) {
                onSettingsChangedOnBgThread(uri);
            }
        };

        if (mEnabled && shellInit != null) {
            shellInit.addInitCallback(this::onInit, this);
        }
    }

    @VisibleForTesting
    public SquareSplitController(
            Context context,
            boolean enabled,
            int targetCompactSwDp,
            ShellExecutor mainExecutor,
            ShellExecutor bgExecutor,
            Handler bgHandler) {
        mContext = context;
        mContentResolver = context.getContentResolver();
        mShellController = null;
        mMainExecutor = mainExecutor;
        mBgExecutor = bgExecutor;
        mBgHandler = bgHandler;
        mEnabled = enabled;
        mTargetCompactSwDp = Math.max(MIN_TARGET_COMPACT_SW_DP, targetCompactSwDp);
        mCurrentUserId = ActivityManager.getCurrentUser();
        mSettingsObserver = new ContentObserver(mBgHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri, int flags) {
                onSettingsChangedOnBgThread(uri);
            }
        };
    }

    private void onInit() {
        if (!mEnabled || mShellController == null) {
            return;
        }
        // ShellController.addUserChangeListener immediately invokes onUserChanged(mUserId, ...).
        mShellController.addUserChangeListener(mUserChangeListener);
    }

    /** Returns {@code true} when {@code config_squareSplitEnhancementsEnabled} is active. */
    public boolean isEnabled() {
        return mEnabled;
    }

    /** Returns target {@code smallestScreenWidthDp} for compact viewport mode (default 360dp). */
    public int getTargetCompactSwDp() {
        return mTargetCompactSwDp;
    }

    /** Returns {@code true} if the current user prefers Left/Right split, {@code false} for T/B. */
    public boolean isLeftRightSplitPreferred() {
        return mIsLeftRightPreferred;
    }

    /**
     * Returns {@code false} under Plan B (native {@code 416dpi} zero-relaunch split with symmetric
     * {@code 68:32} / {@code 32:68} ratio presets).
     */
    public boolean isCompactViewportEnabled() {
        return false;
    }

    /** Registers the {@link StageCoordinator} listener for user/external preference updates. */
    public void setPreferenceChangeListener(@Nullable PreferenceChangeListener listener) {
        mListener = listener;
    }

    /**
     * Updates the current user's preferred split orientation in memory immediately on
     * {@code @ShellMainThread} and persists asynchronously on {@code @ShellBackgroundThread}.
     */
    public void setLeftRightSplitPreferred(boolean leftRight) {
        if (!mEnabled) {
            return;
        }
        final int userId = mCurrentUserId;
        final int rawValue = leftRight ? ORIENTATION_LEFT_RIGHT : ORIENTATION_TOP_BOTTOM;
        mIsLeftRightPreferred = leftRight;
        mUserOrientationCache.put(userId, rawValue);
        mStateGeneration.incrementAndGet();

        mBgExecutor.execute(() -> {
            mLastSelfWrittenUserId = userId;
            mLastSelfWrittenOrientation = rawValue;
            try {
                Settings.Secure.putIntForUser(
                        mContentResolver,
                        Settings.Secure.SQUARE_SPLIT_ORIENTATION,
                        rawValue,
                        userId);
            } catch (Exception e) {
                Slog.w(TAG, "Failed to write square_split_orientation for user " + userId, e);
            }
        });
    }

    /**
     * No-op under Plan B: runtime stage {@code densityDpi} override is disabled in favor of native
     * {@code 416dpi} zero-relaunch split and symmetric {@code 68:32} / {@code 32:68} presets.
     */
    public void setCompactViewportEnabled(boolean enabled) {
        // Intentionally no-op in Plan B.
    }

    /**
     * Computes the target stage densityDpi for 360dp dual-phone compact viewport mode:
     * {@code floor((min(width, height) - dividerSize) / 2 * 160 / targetSwDp)} rounded down to a
     * multiple of 4 (yielding {@code 312} on {@code 1440x1440 @ 416dpi} with a {@code 26px}
     * divider). Returns {@link Configuration#DENSITY_DPI_UNDEFINED} when disabled or when native
     * half-screen width already meets {@code targetSwDp}.
     */
    public int computeCompactDpi(
            int displayWidth, int displayHeight, int dividerSize, int nativeDensityDpi) {
        if (!mEnabled || displayWidth <= 0 || displayHeight <= 0 || nativeDensityDpi <= 0) {
            return Configuration.DENSITY_DPI_UNDEFINED;
        }
        final int minSpanPx = Math.min(displayWidth, displayHeight);
        final int halfPanePx = Math.max(1, (minSpanPx - Math.max(0, dividerSize)) / 2);
        final int rawDpi = (halfPanePx * DisplayMetrics.DENSITY_DEFAULT) / mTargetCompactSwDp;
        final int alignedDpi = (rawDpi / 4) * 4;
        final int clampedDpi = Math.max(MIN_SAFE_COMPACT_DPI, alignedDpi);
        if (clampedDpi >= nativeDensityDpi) {
            return Configuration.DENSITY_DPI_UNDEFINED;
        }
        return clampedDpi;
    }

    private void handleUserChangedOnMainThread(int newUserId) {
        if (!mEnabled) {
            return;
        }
        final boolean userChanged = (mCurrentUserId != newUserId) || !mObserverRegistered;
        mCurrentUserId = newUserId;
        final long expectedGen = mStateGeneration.incrementAndGet();

        // Apply cached user orientation immediately if previously loaded, while refreshing from DB.
        final int cachedOriIdx = mUserOrientationCache.indexOfKey(newUserId);
        if (cachedOriIdx >= 0) {
            final boolean newLeftRight =
                    mUserOrientationCache.valueAt(cachedOriIdx) == ORIENTATION_LEFT_RIGHT;
            final boolean oriDiff = (newLeftRight != mIsLeftRightPreferred);
            mIsLeftRightPreferred = newLeftRight;
            if (oriDiff && mListener != null) {
                mListener.onSquareSplitPreferencesChanged(oriDiff, false /* compactChanged */);
            }
        }

        if (userChanged) {
            mBgExecutor.execute(() -> {
                reRegisterObserverOnBgThread(newUserId);
                loadUserSettingsOnBgThread(newUserId, expectedGen);
            });
        }
    }

    private void reRegisterObserverOnBgThread(int userId) {
        try {
            if (mObserverRegistered) {
                mContentResolver.unregisterContentObserver(mSettingsObserver);
                mObserverRegistered = false;
            }
            final Uri oriUri = Settings.Secure.getUriFor(Settings.Secure.SQUARE_SPLIT_ORIENTATION);
            if (oriUri != null) {
                mContentResolver.registerContentObserver(
                        oriUri, false /* notifyForDescendants */, mSettingsObserver, userId);
            }
            mObserverRegistered = true;
        } catch (Exception e) {
            Slog.w(TAG, "Failed to register square split ContentObserver for user " + userId, e);
        }
    }

    private void onSettingsChangedOnBgThread(@Nullable Uri uri) {
        if (!mEnabled) {
            return;
        }
        final int userId = mCurrentUserId;
        final long observedGen = mStateGeneration.get();
        final int oriVal = readOrientationForUser(userId);

        // Suppress self-write ContentObserver echoes right on @ShellBackgroundThread when the DB
        // value matches what we just persisted and already hold in memory.
        final Uri oriUri = Settings.Secure.getUriFor(Settings.Secure.SQUARE_SPLIT_ORIENTATION);
        if (userId == mLastSelfWrittenUserId && oriUri != null && oriUri.equals(uri)
                && oriVal == mLastSelfWrittenOrientation
                && (oriVal == ORIENTATION_LEFT_RIGHT) == mIsLeftRightPreferred) {
            return;
        }

        mMainExecutor.execute(
                () -> applyLoadedSettingsOnMainThread(userId, observedGen, oriVal));
    }

    private void loadUserSettingsOnBgThread(int userId, long expectedGen) {
        final int oriVal = readOrientationForUser(userId);
        mMainExecutor.execute(
                () -> applyLoadedSettingsOnMainThread(userId, expectedGen, oriVal));
    }

    private int readOrientationForUser(int userId) {
        try {
            final int val = Settings.Secure.getIntForUser(
                    mContentResolver,
                    Settings.Secure.SQUARE_SPLIT_ORIENTATION,
                    ORIENTATION_LEFT_RIGHT,
                    userId);
            return val == ORIENTATION_TOP_BOTTOM
                    ? ORIENTATION_TOP_BOTTOM : ORIENTATION_LEFT_RIGHT;
        } catch (Exception e) {
            Slog.w(TAG, "Failed to read square_split_orientation for user " + userId, e);
            return ORIENTATION_LEFT_RIGHT;
        }
    }

    private void applyLoadedSettingsOnMainThread(
            int userId, long expectedGen, int oriVal) {
        if (userId != mCurrentUserId || expectedGen != mStateGeneration.get()) {
            return;
        }
        mUserOrientationCache.put(userId, oriVal);

        final boolean newLeftRight = (oriVal == ORIENTATION_LEFT_RIGHT);
        final boolean oriChanged = (newLeftRight != mIsLeftRightPreferred);
        if (!oriChanged) {
            return;
        }
        mIsLeftRightPreferred = newLeftRight;
        if (mListener != null) {
            mListener.onSquareSplitPreferencesChanged(oriChanged, false /* compactChanged */);
        }
    }

    /** Dumps square split controller state for debugging. */
    public void dump(@NonNull PrintWriter pw, @NonNull String prefix) {
        final String inner = prefix + "  ";
        pw.println(prefix + TAG + ":");
        pw.println(inner + "mEnabled=" + mEnabled);
        pw.println(inner + "mTargetCompactSwDp=" + mTargetCompactSwDp);
        pw.println(inner + "mCurrentUserId=" + mCurrentUserId);
        pw.println(inner + "mIsLeftRightPreferred=" + mIsLeftRightPreferred);
        pw.println(inner + "mIsCompactViewportEnabled=false");
    }
}
