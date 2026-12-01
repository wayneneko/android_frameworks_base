/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.UserHandle
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.settings.UserTracker
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Loads and caches the active user's static lockscreen wallpaper off the main thread for the
 * BB10 1:1 rising feathered Lockscreen Wallpaper Curtain.
 *
 * - Prefers `WallpaperManager.getWallpaperFile(FLAG_LOCK, userId)`.
 * - If no dedicated static lockscreen wallpaper exists and a live wallpaper is active
 *   (`getWallpaperInfo != null`), exposes [useFallbackCurtain] = `true` and [wallpaperBitmap] =
 *   `null` so the lockscreen renders a deep translucent gradient curtain cleanly.
 * - Otherwise falls back to `getWallpaperFile(FLAG_SYSTEM, userId)` (and built-in static default
 *   wallpaper on fresh boots), downsampled to display bounds (~1440px) as an immutable [Bitmap].
 */
@SysUISingleton
class BB10LockscreenWallpaperController
@Inject
constructor(
    @Application private val context: Context,
    private val userTracker: UserTracker,
    @Background private val bgDispatcher: CoroutineDispatcher,
    @Application private val scope: CoroutineScope,
) {

    private val started = AtomicBoolean(false)
    private val reloadSequence = AtomicLong(0L)
    private val reloadTrigger = MutableStateFlow(0L)

    private val _wallpaperBitmap = MutableStateFlow<Bitmap?>(null)
    val wallpaperBitmap: StateFlow<Bitmap?> = _wallpaperBitmap.asStateFlow()

    private val _useFallbackCurtain = MutableStateFlow(false)
    val useFallbackCurtain: StateFlow<Boolean> = _useFallbackCurtain.asStateFlow()

    private val wallpaperReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_WALLPAPER_CHANGED,
                    Intent.ACTION_USER_UNLOCKED -> requestReload()
                }
            }
        }

    private val userTrackerCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                requestReload()
            }
        }

    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return

        scope.launch(bgDispatcher) {
            reloadTrigger.collectLatest {
                loadWallpaperOffMain(userTracker.userId)
            }
        }

        try {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_WALLPAPER_CHANGED)
                    addAction(Intent.ACTION_USER_UNLOCKED)
                }
            context.registerReceiverAsUser(
                wallpaperReceiver,
                UserHandle.ALL,
                filter,
                null,
                null,
                Context.RECEIVER_EXPORTED,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register wallpaper receiver", e)
        }

        userTracker.addCallback(userTrackerCallback, context.mainExecutor)
        requestReload()
    }

    private fun requestReload() {
        reloadTrigger.value = reloadSequence.incrementAndGet()
    }

    private fun loadWallpaperOffMain(userId: Int) {
        val wm =
            runCatching { WallpaperManager.getInstance(context) }.getOrNull()
                ?: context.getSystemService(WallpaperManager::class.java)
        if (wm == null || !wm.isWallpaperSupported) {
            _wallpaperBitmap.value = null
            _useFallbackCurtain.value = true
            return
        }

        val dm = context.resources.displayMetrics
        val maxTargetDim = max(max(dm.widthPixels, dm.heightPixels), DEFAULT_MAX_WALLPAPER_DIM)
            .coerceIn(DEFAULT_MAX_WALLPAPER_DIM, MAX_DECODE_CAP_PX)

        // 1. Dedicated static lockscreen wallpaper takes top priority (even if home is live)
        val lockPfd =
            runCatching { wm.getWallpaperFile(WallpaperManager.FLAG_LOCK, userId) }.getOrNull()
        if (lockPfd != null) {
            val lockBmp =
                try {
                    lockPfd.use { decodeSampledImmutableBitmap(it.fileDescriptor, maxTargetDim) }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed decoding FLAG_LOCK wallpaper for user $userId", e)
                    null
                }
            if (lockBmp != null) {
                _useFallbackCurtain.value = false
                _wallpaperBitmap.value = lockBmp
                return
            }
        }

        // 2. If lockscreen shares system wallpaper (or has a lock live wallpaper), check live info
        val lockLiveInfo =
            runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK, userId) }.getOrNull()
        val sysLiveInfo = runCatching { wm.getWallpaperInfoForUser(userId) }.getOrNull()
        if (lockLiveInfo != null || sysLiveInfo != null) {
            _wallpaperBitmap.value = null
            _useFallbackCurtain.value = true
            return
        }

        // 3. Static system wallpaper shared with lockscreen
        val sysPfd =
            runCatching { wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM, userId) }.getOrNull()
        val sysBmp =
            if (sysPfd != null) {
                try {
                    sysPfd.use { decodeSampledImmutableBitmap(it.fileDescriptor, maxTargetDim) }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed decoding FLAG_SYSTEM wallpaper for user $userId", e)
                    null
                }
            } else {
                null
            }

        val finalBitmap = sysBmp ?: decodeBuiltInStaticWallpaper(wm, maxTargetDim)
        _wallpaperBitmap.value = finalBitmap
        _useFallbackCurtain.value = (finalBitmap == null)
    }

    private fun decodeSampledImmutableBitmap(fd: FileDescriptor, maxDim: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sampleSize = 1
        while ((rawW / (sampleSize * 2)) >= maxDim || (rawH / (sampleSize * 2)) >= maxDim) {
            sampleSize *= 2
        }

        runCatching { Os.lseek(fd, 0L, OsConstants.SEEK_SET) }

        val decodeOpts =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
        val decoded = BitmapFactory.decodeFileDescriptor(fd, null, decodeOpts) ?: return null

        val maxDecodedSide = max(decoded.width, decoded.height)
        if (maxDecodedSide <= maxDim) {
            return if (decoded.isMutable) {
                decoded.copy(Bitmap.Config.ARGB_8888, false) ?: decoded
            } else {
                decoded
            }
        }

        val scale = maxDim.toFloat() / maxDecodedSide.toFloat()
        val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        return if (scaled.isMutable) {
            scaled.copy(Bitmap.Config.ARGB_8888, false) ?: scaled
        } else {
            scaled
        }
    }

    private fun decodeBuiltInStaticWallpaper(wm: WallpaperManager, maxDim: Int): Bitmap? {
        return try {
            val drawable: Drawable =
                wm.getBuiltInDrawable(
                    maxDim,
                    maxDim,
                    true,
                    0.5f,
                    0.5f,
                    WallpaperManager.FLAG_LOCK,
                )
                    ?: wm.getBuiltInDrawable(
                        maxDim,
                        maxDim,
                        true,
                        0.5f,
                        0.5f,
                        WallpaperManager.FLAG_SYSTEM,
                    )
                    ?: return null

            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                val bmp = drawable.bitmap
                return if (bmp.isMutable) bmp.copy(Bitmap.Config.ARGB_8888, false) else bmp
            }

            val w = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(maxDim) ?: maxDim
            val h = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(maxDim) ?: maxDim
            val scratch = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(scratch)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            scratch.copy(Bitmap.Config.ARGB_8888, false) ?: scratch
        } catch (e: Exception) {
            Log.w(TAG, "Unable to decode built-in fallback wallpaper", e)
            null
        }
    }

    companion object {
        private const val TAG = "BB10LsWallpaperCtrl"
        private const val DEFAULT_MAX_WALLPAPER_DIM = 1440
        private const val MAX_DECODE_CAP_PX = 1920
    }
}
