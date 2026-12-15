/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.Keyframe
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.android.systemui.bb10.qs.BB10QuickSettingsDependencies
import com.android.systemui.res.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Root BB10 OS 10.3 Lockscreen view (`@+id/bb10_lockscreen_container` in `super_notification_shade.xml`)
 * calibrated pixel-for-pixel against native `1440×1440` Passport Lockscreen captures:
 *
 * - **Layer 0 (Underneath Bezier Peel)**:
 *   - Unsecured (`canDismissWithoutBouncer == true`): fully transparent below the Bezier dissolve,
 *     revealing the stationary `1:1` unlocked Home/App surface underneath.
 *   - Secured (`!canDismissWithoutBouncer`): renders the exact same stationary Lockscreen wallpaper
 *     at `20%` brightness (`0xCC000000` dim) with a crisp monochrome white BB10 small padlock (`🔒`)
 *     centered at `(0.50W, 0.82H)` slightly above the bottom bezel.
 * - **Layer 1 (Stationary Wallpaper + Diffuse Self-Glow + Defined `168u` Bezier Dissolve)**:
 *   - Draws `wallpaperBitmap` center-cropped at `(0, 0)` (`translateY = 0f` stationary!) with subtle
 *     resting top dark gradient (`0..28% H`, `0x38000000 -> 0`).
 *   - Diffusely illuminates the upper stationary wallpaper via `PorterDuff.Mode.ADD` (`58%` peak)
 *     extending naturally down to a clearly perceptible, graceful `78u`-sag Bezier contour dissolved
 *     band-free over `168u` (`[-76u .. +92u]`) via a `C2` quintic-smootherstep GPU mesh.
 * - **Layer 2a**: Transparent 2-row `BB10LockscreenStatusBarView` (Row 1 `61u × 29u` battery icon +
 *   left status icons + right `43u × 30u` Wi-Fi/comms; Row 2 `"$level%"` at `baseline = 112u`).
 * - **Layer 2b**: Conditional pure-white minimalist media strip + stationary `214u` `sans-serif-thin`
 *   clock digits centered at `cx = 720u` (`#ECECEC -> #D0D0D0` vertical gradient), baseline-aligned
 *   `60u` `上午`/`下午` outside-left, and `60u` short-weekday date at `baseline = 373u`.
 * - **Layer 2c**: Transparent left notification rail (`startY = 574u`, `pitch = 173u`, `cx = 104u`)
 *   with `#FF3333` `34u` 5-spoke Spark (`*`) badge, solid `#FFFFFFFF` `4u` vertical callout spine at
 *   `x = 236u` (`440u .. dynamicBottom`) with LEFT-pointing `<` caret (`apex = 209u`), zero scrim,
 *   and two-tap `点按打开` / `Tap to open` confirmation (`0.30f` sibling dim, `3.5s` auto-collapse).
 * - **Layer 2d**: Bottom-right `144u × 144u` `#24000000` camera tile (`x = 1280..1424u, y = 1296..1440u`,
 *   hidden when preview is open) with `100%` `#FFFFFFFF` rangefinder glyph at `(1352u, 1361.5u)`.
 */
class BB10LockscreenContainerView
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density: Float
        get() = resources.displayMetrics.density

    private val uiHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // Child views
    val statusBarView = BB10LockscreenStatusBarView(context)
    private val mediaStripContainer: LinearLayout
    private val mediaTitleView: TextView
    private val mediaPrevBtn: BB10MediaGlyphButton
    private val mediaPlayPauseBtn: BB10MediaGlyphButton
    private val mediaNextBtn: BB10MediaGlyphButton
    private val previewRecyclerView: RecyclerView
    private val previewAdapter: PreviewNotifAdapter
    private val cameraA11yAnchor: View

    // Callbacks wired by BB10LockscreenViewController
    var onMediaPrev: (() -> Unit)? = null
    var onMediaTogglePlayPause: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onLaunchCamera: (() -> Unit)? = null
    var onOpenNotificationItem: ((BB10LockscreenNotifItem) -> Unit)? = null
    var onUserInteraction: ((Boolean) -> Unit)? = null
    var directTouchDelegate: ((MotionEvent) -> Boolean)? = null

    private var isDispatchingFromController = false

    // Live state
    private var wallpaperBitmap: Bitmap? = null
    private var useFallbackCurtain: Boolean = false
    private var notifState: BB10LockscreenNotifState = BB10LockscreenNotifState()
    private var mediaState: BB10LockscreenMediaState = BB10LockscreenMediaState()

    private var liftFraction: Float = 0f
    private var fingerXFraction: Float = 0.50f
    private var canDismissWithoutBouncer: Boolean = true
    private var qsExpansionFraction: Float = 0f
    private var swipeWakeDimFraction: Float = 0f

    // Inline preview & two-tap confirmation state
    private var selectedCategory: BB10LockscreenCategory? = null
    private var lastSelectedTileIndex: Int = 0
    private var isPreviewExpanded: Boolean = false
    private var previewProgress: Float = 0f
    private var previewAnimator: ValueAnimator? = null
    private var isTouchingPreviewList: Boolean = false

    private val autoCollapseRunnable = Runnable {
        if (isPreviewExpanded && !isTouchingPreviewList) {
            collapsePreview(animated = true)
        }
    }

    // Touch state inside container (left rail, camera shortcut, blank wallpaper)
    private enum class LocalTouchTarget {
        NONE,
        RAIL_TILE,
        CAMERA,
        BLANK_WALLPAPER,
    }

    private var activeLocalTarget: LocalTouchTarget = LocalTouchTarget.NONE
    private var activeLocalPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downEventTime: Long = 0L
    private var pressedTileCategory: BB10LockscreenCategory? = null

    // Camera shortcut gesture & animation state
    private var cameraLaunchedForTouch: Boolean = false
    private var cameraHoldProgress: Float = 0f
    private var cameraBounceOffsetY: Float = 0f
    private var cameraDragOffsetX: Float = 0f
    private var cameraDragOffsetY: Float = 0f
    private var cameraHoldAnimator: ValueAnimator? = null
    private var cameraBounceAnimator: ValueAnimator? = null

    // Clock & date cache
    private var clockEpochMs: Long = System.currentTimeMillis()
    private var timeReceiverRegistered = false
    private val timeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                clockEpochMs = System.currentTimeMillis()
                if (isPreviewExpanded) {
                    previewAdapter.notifyDataSetChanged()
                }
                invalidate()
            }
        }

    // Pre-allocated paints, shaders, paths, and GPU mesh buffers (zero per-frame allocations)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glowBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glowFallbackPaint = Paint().apply { style = Paint.Style.FILL }
    private val fallbackCurtainPaint = Paint()
    private val secureDimOverlayPaint = Paint().apply { color = 0xCC000000.toInt() }
    private val qsDimPaint = Paint()
    private val swipeWakeDimPaint = Paint()

    private val addCompositePaint =
        Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
    private val dstOutBitmapPaint =
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
    private val dstOutSolidPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
    private val vertGlowDstInPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
    private val horizGlowDstInPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }

    /**
     * Diffuse upper-wallpaper vertical glow profile (`0..1` scaled to `[0 .. glowBottom]`):
     * `0f, 0.35f, 0.78f, 0.95f, 1.0f` -> alphas `0.38, 0.85, 1.00, 0.55, 0.00` so the glowing
     * upper wallpaper naturally silhouettes the lifted Bezier contour without a white rim line.
     */
    private val unitVertGlowShader =
        LinearGradient(
            0f,
            0f,
            0f,
            1f,
            intArrayOf(
                0x61FFFFFF,
                0xD9FFFFFF.toInt(),
                0xFFFFFFFF.toInt(),
                0x8CFFFFFF.toInt(),
                0x00FFFFFF,
            ),
            floatArrayOf(0.00f, 0.35f, 0.78f, 0.95f, 1.00f),
            Shader.TileMode.CLAMP,
        )

    /** Gentle ambient horizontal weighting (`0.72` at `±W`, `0.88` at `±0.35W`, `1.00` at `xApex`). */
    private val unitHorizGlowShader =
        LinearGradient(
            -1f,
            0f,
            1f,
            0f,
            intArrayOf(
                0xB8FFFFFF.toInt(),
                0xE0FFFFFF.toInt(),
                0xFFFFFFFF.toInt(),
                0xE0FFFFFF.toInt(),
                0xB8FFFFFF.toInt(),
            ),
            floatArrayOf(0.00f, 0.325f, 0.50f, 0.675f, 1.00f),
            Shader.TileMode.CLAMP,
        )

    private val glowVertMatrix = Matrix()
    private val glowHorizMatrix = Matrix()
    private val wallpaperMatrix = Matrix()
    private val bezierScratchPath = Path()
    private val meshVerts = FloatArray((MESH_COLS + 1) * 2 * 2)

    // Padlock paints & scratch objects (Layer 0 secured zone)
    private val padlockFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
    private val padlockStrokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.ROUND
        }
    private val padlockPath = Path()
    private val padlockRect = RectF()

    private var cachedShaderW: Int = -1
    private var cachedShaderH: Int = -1
    private var cachedBmpRef: Bitmap? = null
    private var cachedBmpW: Int = -1
    private var cachedBmpH: Int = -1

    // 2-Pass Clock, custom round Colon `:`, AM/PM, & Date paints + scratch ink-bounds Rects
    // (Pass 1 uses shader = null + cached BlurMaskFilter to avoid HWUI BlurDrawLooper white-halo
    // bug when a LinearGradient shader is attached; Pass 2 uses clockShader with zero blur/shadow.)
    private val clockDigitPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            if (!setFontVariationSettings("'wght' 260, 'wdth' 93")) {
                typeface = Typeface.create(typeface, 260, false)
            }
            fontFeatureSettings = "pnum"
            clearShadowLayer()
            maskFilter = null
        }
    private val clockDigitShadowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.BLACK
            shader = null
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            if (!setFontVariationSettings("'wght' 260, 'wdth' 93")) {
                typeface = Typeface.create(typeface, 260, false)
            }
            fontFeatureSettings = "pnum"
            clearShadowLayer()
        }
    private val colonFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            clearShadowLayer()
            maskFilter = null
        }
    private val colonShadowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            shader = null
            style = Paint.Style.FILL
            clearShadowLayer()
        }
    private val clockAmPmPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            if (!setFontVariationSettings("'wght' 350")) {
                typeface = Typeface.create(typeface, 350, false)
            }
            letterSpacing = 0.05f
            clearShadowLayer()
            maskFilter = null
        }
    private val clockAmPmShadowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.BLACK
            shader = null
            textAlign = Paint.Align.LEFT
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            if (!setFontVariationSettings("'wght' 350")) {
                typeface = Typeface.create(typeface, 350, false)
            }
            letterSpacing = 0.05f
            clearShadowLayer()
        }
    private val datePaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0xFFF5F5F5.toInt()
            shader = null
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            fontFeatureSettings = "pnum"
            letterSpacing = 0.025f
            textAlign = Paint.Align.CENTER
        }
    private val hourBoundsRect = Rect()
    private val minBoundsRect = Rect()
    private val amPmBoundsRect = Rect()

    // Left rail, Spark (`*`) badge, & solid `#FFFFFFFF` `<` callout spine paints
    private val previewSpinePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            strokeCap = Paint.Cap.BUTT
        }
    private val calloutSpinePath = Path()
    private val tilePressPaint =
        Paint().apply {
            style = Paint.Style.FILL
        }
    private val glyphFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
    private val glyphStrokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
    private val sparkCirclePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF3333.toInt()
            style = Paint.Style.FILL
        }
    private val sparkSpokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val railCountPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF5F5F5.toInt()
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }

    // Camera tile & glyph paints
    private val cameraTileBgPaint =
        Paint().apply {
            style = Paint.Style.FILL
        }
    private val cameraTileRect = RectF()
    private val cameraFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
    private val cameraRingTrackPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
        }
    private val cameraRingArcPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val cameraArcRect = RectF()

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        vertGlowDstInPaint.shader = unitVertGlowShader
        horizGlowDstInPaint.shader = unitHorizGlowShader

        // 1. Top transparent 2-row BB10 Lockscreen status bar
        addView(
            statusBarView,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                statusBarView.visualHeightPx,
                Gravity.TOP,
            ),
        )

        // 2. Conditional minimalist pure-white media strip
        val btnSizePx = (40f * density).roundToInt()
        mediaTitleView =
            TextView(context).apply {
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setShadowLayer(2.4f * density, 0f, 1.1f * density, 0x88000000.toInt())
            }
        mediaPrevBtn =
            BB10MediaGlyphButton(context, BB10MediaGlyphButton.Kind.PREVIOUS).apply {
                contentDescription = context.getString(R.string.bb10_lockscreen_media_previous)
                setOnClickListener {
                    onUserInteraction?.invoke(true)
                    onMediaPrev?.invoke()
                }
            }
        mediaPlayPauseBtn =
            BB10MediaGlyphButton(context, BB10MediaGlyphButton.Kind.PLAY).apply {
                contentDescription = context.getString(R.string.bb10_lockscreen_media_play)
                setOnClickListener {
                    onUserInteraction?.invoke(true)
                    onMediaTogglePlayPause?.invoke()
                }
            }
        mediaNextBtn =
            BB10MediaGlyphButton(context, BB10MediaGlyphButton.Kind.NEXT).apply {
                contentDescription = context.getString(R.string.bb10_lockscreen_media_next)
                setOnClickListener {
                    onUserInteraction?.invoke(true)
                    onMediaNext?.invoke()
                }
            }

        mediaStripContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                visibility = GONE
                clipChildren = false
                clipToPadding = false
                addView(
                    mediaTitleView,
                    LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    ).apply {
                        marginEnd = (6f * density).roundToInt()
                    },
                )
                addView(mediaPrevBtn, LinearLayout.LayoutParams(btnSizePx, btnSizePx))
                addView(mediaPlayPauseBtn, LinearLayout.LayoutParams(btnSizePx, btnSizePx))
                addView(mediaNextBtn, LinearLayout.LayoutParams(btnSizePx, btnSizePx))
            }
        addView(
            mediaStripContainer,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                btnSizePx,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ),
        )

        // 3. Inline notification preview RecyclerView with two-tap "点按打开" confirmation
        previewAdapter =
            PreviewNotifAdapter(
                onFirstTapArm = {
                    onUserInteraction?.invoke(true)
                    scheduleAutoCollapseTimer()
                },
                onSecondTapOpen = { item ->
                    onUserInteraction?.invoke(true)
                    onOpenNotificationItem?.invoke(item)
                },
            )

        val emptySpaceTapDetector =
            GestureDetector(
                context,
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onSingleTapUp(e: MotionEvent): Boolean {
                        val hitChild = previewRecyclerView.findChildViewUnder(e.x, e.y)
                        if (hitChild == null && isPreviewExpanded) {
                            if (previewAdapter.armedItemId != null) {
                                previewAdapter.clearArmedItem()
                                scheduleAutoCollapseTimer()
                            } else {
                                collapsePreview(animated = true)
                            }
                            return true
                        }
                        return false
                    }
                },
            )

        previewRecyclerView =
            object : RecyclerView(context) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            isTouchingPreviewList = true
                            pauseAutoCollapseTimer()
                            onUserInteraction?.invoke(true)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            isTouchingPreviewList = true
                            pauseAutoCollapseTimer()
                            onUserInteraction?.invoke(false)
                        }
                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_CANCEL -> {
                            isTouchingPreviewList = false
                            scheduleAutoCollapseTimer()
                        }
                    }
                    if (emptySpaceTapDetector.onTouchEvent(ev)) {
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }.apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
                adapter = previewAdapter
                clipToPadding = true
                isVerticalFadingEdgeEnabled = true
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                itemAnimator = null
                isNestedScrollingEnabled = false
                visibility = GONE
                alpha = 0f
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (previewProgress > 0.004f) {
                        this@BB10LockscreenContainerView.invalidate()
                    }
                }
                addOnScrollListener(
                    object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                            if (dy != 0) {
                                if (isPreviewExpanded && !isTouchingPreviewList) {
                                    scheduleAutoCollapseTimer()
                                }
                                this@BB10LockscreenContainerView.invalidate()
                            }
                        }

                        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                            if (newState == RecyclerView.SCROLL_STATE_IDLE && !isTouchingPreviewList) {
                                if (isPreviewExpanded) {
                                    scheduleAutoCollapseTimer()
                                }
                            }
                        }
                    }
                )
            }
        addView(previewRecyclerView, LayoutParams(0, 0, Gravity.TOP or Gravity.START))

        // 4. Non-touch-consuming accessibility anchor for bottom-right camera shortcut
        val camHitPx = (160f * computeScaleU()).roundToInt().coerceAtLeast((CAMERA_MIN_HIT_BOX_DP * density).roundToInt())
        cameraA11yAnchor =
            object : View(context) {
                override fun onTouchEvent(event: MotionEvent?): Boolean = false

                override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info)
                    info.contentDescription =
                        context.getString(R.string.bb10_lockscreen_camera)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                }

                override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
                    if (
                        action == AccessibilityNodeInfo.ACTION_CLICK ||
                            action == AccessibilityNodeInfo.ACTION_LONG_CLICK
                    ) {
                        onLaunchCamera?.invoke()
                        return true
                    }
                    return super.performAccessibilityAction(action, arguments)
                }
            }.apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        addView(
            cameraA11yAnchor,
            LayoutParams(camHitPx, camHitPx, Gravity.BOTTOM or Gravity.END),
        )
    }

    fun bindDependencies(dependencies: BB10QuickSettingsDependencies) {
        statusBarView.bind(dependencies)
    }

    fun setWallpaperState(bitmap: Bitmap?, fallbackCurtain: Boolean) {
        if (wallpaperBitmap !== bitmap || useFallbackCurtain != fallbackCurtain) {
            wallpaperBitmap = bitmap
            useFallbackCurtain = fallbackCurtain
            cachedBmpRef = null
            invalidate()
        }
    }

    fun setNotifState(state: BB10LockscreenNotifState) {
        notifState = state
        val active = state.activeCategories
        if (!state.showNotifications || active.isEmpty()) {
            updatePressedTile(null)
            if (isPreviewExpanded || selectedCategory != null) {
                collapsePreviewImmediate()
            }
        } else {
            if (pressedTileCategory != null && !active.contains(pressedTileCategory)) {
                updatePressedTile(null)
            }
            val selected = selectedCategory
            if (selected != null) {
                val idx = active.indexOf(selected)
                if (idx < 0) {
                    collapsePreview(animated = true)
                } else {
                    lastSelectedTileIndex = idx
                    previewAdapter.submitItems(
                        state.itemsByCategory[selected].orEmpty(),
                        computeScaleU(),
                        preserveArmedIfPresent = true,
                    )
                }
            }
        }
        invalidate()
    }

    fun setMediaState(state: BB10LockscreenMediaState) {
        if (mediaState == state) return
        mediaState = state
        updateMediaStripContent()
        updateChildVisibilitiesAndAlphas()
        invalidate()
    }

    fun setLiftState(fraction: Float, fingerXFrac: Float, canDismiss: Boolean) {
        val clampedLift = fraction.coerceIn(0f, 1f)
        val clampedFx = fingerXFrac.coerceIn(0.15f, 0.85f)
        if (clampedLift > 0.01f) {
            updatePressedTile(null)
            if (isPreviewExpanded || previewProgress > 0f) {
                collapsePreviewImmediate()
            }
        }
        if (
            liftFraction != clampedLift ||
                fingerXFraction != clampedFx ||
                canDismissWithoutBouncer != canDismiss
        ) {
            liftFraction = clampedLift
            fingerXFraction = clampedFx
            canDismissWithoutBouncer = canDismiss
            updateChildVisibilitiesAndAlphas()
            invalidate()
        }
    }

    fun setLiftFraction(fraction: Float, canDismiss: Boolean) {
        setLiftState(fraction, fingerXFraction, canDismiss)
    }

    fun setQsExpansionFraction(fraction: Float) {
        val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        statusBarView.setQsExpansionFraction(clamped)
        if (clamped > 0.01f) {
            updatePressedTile(null)
            if (isPreviewExpanded || previewProgress > 0f) {
                collapsePreviewImmediate()
            }
        }
        if (qsExpansionFraction != clamped) {
            qsExpansionFraction = clamped
            updateChildVisibilitiesAndAlphas()
            invalidate()
        }
    }

    /**
     * Controls the black dimming veil (`0f..1f`) rendered when pushing a live screen-off swipe-wake
     * curtain back down toward the bottom bezel before releasing to re-sleep.
     */
    fun setSwipeWakeDimFraction(fraction: Float) {
        val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        if (swipeWakeDimFraction != clamped) {
            swipeWakeDimFraction = clamped
            invalidate()
        }
    }

    fun getTopQsPassthroughHeightPx(): Float {
        return statusBarView.statusBarHeightPx * 1.4f
    }

    fun isInCameraHitBox(x: Float, y: Float): Boolean {
        if (previewProgress > 0.1f || computeCameraForegroundAlpha() <= 0.2f) return false
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false
        val u = computeScaleU()
        val hitW = max(164f * u, CAMERA_MIN_HIT_BOX_DP * density)
        val hitH = max(152f * u, CAMERA_MIN_HIT_BOX_DP * density)
        return x >= w - hitW && y >= h - hitH
    }

    /**
     * Returns true when `(x, y)` lands inside an interactive tap/gesture target (including left
     * notification rail category tiles, camera shortcut, expanded preview list, or media strip)
     * that must receive initial `ACTION_DOWN` in container mode rather than immediately starting a
     * curtain drag on `ACTION_DOWN`.
     */
    fun isInInteractiveTapTargetAt(x: Float, y: Float): Boolean {
        if (shouldBlockCurtainPromotionAt(x, y)) return true
        if (computeFastForegroundAlpha() > 0.2f && findCategoryAt(x, y, computeScaleU()) != null) {
            return true
        }
        return false
    }

    /**
     * Returns true only when `(x, y)` lands inside an interactive lockscreen region that owns its
     * own vertical touch/scroll gesture (bottom-right camera shortcut, expanded notification
     * preview list, or visible media transport strip). Touches anywhere else on the lockscreen may
     * seamlessly promote into a BB10 curtain-lift swipe once the finger drags upward past slop.
     */
    fun shouldBlockCurtainPromotionAt(x: Float, y: Float): Boolean {
        if (isInCameraHitBox(x, y)) return true
        if (
            isPreviewExpanded &&
                previewRecyclerView.visibility == VISIBLE &&
                x >= previewRecyclerView.left &&
                x <= previewRecyclerView.right &&
                y >= previewRecyclerView.top &&
                y <= computePreviewContentBottomPx(computeScaleU())
        ) {
            return true
        }
        if (
            mediaStripContainer.visibility == VISIBLE &&
                x >= mediaStripContainer.left &&
                x <= mediaStripContainer.right &&
                y >= mediaStripContainer.top &&
                y <= mediaStripContainer.bottom
        ) {
            return true
        }
        return false
    }

    fun collapsePreviewImmediate() {
        pauseAutoCollapseTimer()
        previewAnimator?.cancel()
        previewAnimator = null
        isPreviewExpanded = false
        selectedCategory = null
        previewProgress = 0f
        isTouchingPreviewList = false
        previewAdapter.clearArmedItem()
        updateChildVisibilitiesAndAlphas()
        invalidate()
    }

    fun resetTransientInteractions() {
        collapsePreviewImmediate()
        cancelCameraGestureVisuals()
        cameraBounceAnimator?.cancel()
        cameraBounceAnimator = null
        cameraBounceOffsetY = 0f
        activeLocalTarget = LocalTouchTarget.NONE
        activeLocalPointerId = MotionEvent.INVALID_POINTER_ID
        updatePressedTile(null)
        qsExpansionFraction = 0f
        swipeWakeDimFraction = 0f
        statusBarView.setQsExpansionFraction(0f)
        updateChildVisibilitiesAndAlphas()
        invalidate()
    }

    /**
     * Dispatches a shade-window touch event routed from [BB10LockscreenViewController] without
     * re-entering the direct-touch delegate.
     */
    fun dispatchTouchFromShadeWindow(ev: MotionEvent): Boolean {
        isDispatchingFromController = true
        return try {
            super.dispatchTouchEvent(ev)
        } finally {
            isDispatchingFromController = false
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!isDispatchingFromController) {
            val delegate = directTouchDelegate
            if (delegate != null) {
                return delegate.invoke(ev)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        clockEpochMs = System.currentTimeMillis()
        registerTimeReceiverIfNeeded()
        BB10LockscreenViewController.getInstanceOrNull()?.onContainerViewAttached(this)
    }

    override fun onDetachedFromWindow() {
        unregisterTimeReceiver()
        resetTransientInteractions()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            clockEpochMs = System.currentTimeMillis()
            updateChildVisibilitiesAndAlphas()
            invalidate()
        } else if (changedView === this) {
            resetTransientInteractions()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        val sbVisualH = statusBarView.refreshStatusBarHeight()
        statusBarView.layoutParams =
            (statusBarView.layoutParams as? LayoutParams)?.apply { height = sbVisualH }
                ?: LayoutParams(LayoutParams.MATCH_PARENT, sbVisualH, Gravity.TOP)
        clockEpochMs = System.currentTimeMillis()
        cachedShaderW = -1
        cachedShaderH = -1
        cachedBmpRef = null
        updateMediaStripContent()
        if (selectedCategory != null) {
            previewAdapter.submitItems(
                notifState.itemsByCategory[selectedCategory].orEmpty(),
                computeScaleU(),
                preserveArmedIfPresent = true,
            )
        }
        requestLayout()
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return

        val u = (min(w, h).toFloat() / 1440f).coerceAtLeast(0.5f)

        // Position media strip horizontally centered between left battery% and right comms, above clock.
        val minMediaTop = (getTopQsPassthroughHeightPx() + 2f * density).roundToInt()
        val mediaTop = max(minMediaTop, (56f * u).roundToInt())
        val maxMediaW = (920f * u).roundToInt().coerceAtMost((0.72f * w).roundToInt())
        val mediaW = min(maxMediaW, max(mediaStripContainer.measuredWidth, (0.54f * w).roundToInt()))
        if (mediaStripContainer.measuredWidth != mediaW) {
            mediaStripContainer.measure(
                MeasureSpec.makeMeasureSpec(mediaW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((40f * density).roundToInt(), MeasureSpec.EXACTLY),
            )
        }
        val mediaLeft = (w - mediaW) / 2
        mediaStripContainer.layout(
            mediaLeft,
            mediaTop,
            mediaLeft + mediaW,
            mediaTop + mediaStripContainer.measuredHeight,
        )

        // Position inline notification preview RecyclerView at [288u .. 1281u] x [456u .. 1340u]
        // with fixed paddingTop = 0 (matching S1 & S2 1:1).
        val rvLeft = (PREVIEW_RV_LEFT_U * u).roundToInt().coerceIn(0, w)
        val rvRight = (PREVIEW_RV_RIGHT_U * u).roundToInt().coerceIn(rvLeft, w)
        val rvTop = (PREVIEW_RV_TOP_U * u).roundToInt().coerceIn(0, h)
        val rvBottom = (PREVIEW_RV_BOTTOM_U * u).roundToInt().coerceIn(rvTop, h)
        val rvW = (rvRight - rvLeft).coerceAtLeast(0)
        val rvH = (rvBottom - rvTop).coerceAtLeast(0)

        previewRecyclerView.setFadingEdgeLength((48f * u).roundToInt())
        if (previewRecyclerView.paddingTop != 0 || previewRecyclerView.paddingBottom != 0) {
            previewRecyclerView.setPadding(0, 0, 0, 0)
        }

        if (previewRecyclerView.measuredWidth != rvW || previewRecyclerView.measuredHeight != rvH) {
            previewRecyclerView.measure(
                MeasureSpec.makeMeasureSpec(rvW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rvH, MeasureSpec.EXACTLY),
            )
        }
        previewRecyclerView.layout(rvLeft, rvTop, rvRight, rvBottom)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false

        val u = computeScaleU()
        val fastFadeAlpha = computeFastForegroundAlpha()
        val camFadeAlpha = computeCameraForegroundAlpha()

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = ev.x
                val y = ev.y
                if (y <= getTopQsPassthroughHeightPx()) {
                    activeLocalTarget = LocalTouchTarget.NONE
                    activeLocalPointerId = MotionEvent.INVALID_POINTER_ID
                    updatePressedTile(null)
                    return false
                }
                onUserInteraction?.invoke(true)
                activeLocalPointerId = ev.getPointerId(0)
                downX = x
                downY = y
                downEventTime = ev.eventTime

                // 1. Bottom-right camera tile hit box (disabled when preview is open)
                if (camFadeAlpha > 0.2f && isInCameraHitBox(x, y)) {
                    activeLocalTarget = LocalTouchTarget.CAMERA
                    updatePressedTile(null)
                    startCameraTouchGesture()
                    return true
                }

                // 2. Left 5-category notification rail (immediate subtle press feedback)
                val hitCategory = if (fastFadeAlpha > 0.2f) findCategoryAt(x, y, u) else null
                if (hitCategory != null) {
                    activeLocalTarget = LocalTouchTarget.RAIL_TILE
                    updatePressedTile(hitCategory)
                    return true
                }

                // 3. Blank wallpaper area (collapses inline preview on tap)
                activeLocalTarget = LocalTouchTarget.BLANK_WALLPAPER
                updatePressedTile(null)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = ev.actionIndex
                if (ev.getPointerId(upIdx) == activeLocalPointerId) {
                    val target = activeLocalTarget
                    activeLocalTarget = LocalTouchTarget.NONE
                    activeLocalPointerId = MotionEvent.INVALID_POINTER_ID
                    val x = ev.getX(upIdx)
                    val y = ev.getY(upIdx)
                    if (target == LocalTouchTarget.CAMERA) {
                        finishCameraTouchUp(x, y, ev.eventTime)
                    } else {
                        updatePressedTile(null)
                    }
                    return true
                }
                return activeLocalTarget != LocalTouchTarget.NONE
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeLocalTarget == LocalTouchTarget.NONE) return false
                val ptrIdx = ev.findPointerIndex(activeLocalPointerId)
                if (ptrIdx < 0) return true
                val x = ev.getX(ptrIdx)
                val y = ev.getY(ptrIdx)
                onUserInteraction?.invoke(false)
                when (activeLocalTarget) {
                    LocalTouchTarget.CAMERA -> {
                        updateCameraTouchMove(x, y)
                        return true
                    }
                    LocalTouchTarget.RAIL_TILE -> {
                        val currentPressed = pressedTileCategory
                        if (currentPressed != null) {
                            val movedOut =
                                hypot(x - downX, y - downY) > touchSlopPx * 1.8f ||
                                    findCategoryAt(x, y, u) != currentPressed
                            if (movedOut) {
                                updatePressedTile(null)
                            }
                        }
                        return true
                    }
                    LocalTouchTarget.BLANK_WALLPAPER -> return true
                    LocalTouchTarget.NONE -> return false
                }
            }

            MotionEvent.ACTION_UP -> {
                val target = activeLocalTarget
                val ptrIdx = ev.findPointerIndex(activeLocalPointerId).coerceAtLeast(0)
                val x = ev.getX(ptrIdx)
                val y = ev.getY(ptrIdx)
                activeLocalTarget = LocalTouchTarget.NONE
                activeLocalPointerId = MotionEvent.INVALID_POINTER_ID
                when (target) {
                    LocalTouchTarget.CAMERA -> {
                        finishCameraTouchUp(x, y, ev.eventTime)
                        return true
                    }
                    LocalTouchTarget.RAIL_TILE -> {
                        val cat = pressedTileCategory
                        updatePressedTile(null)
                        if (
                            cat != null &&
                                hypot(x - downX, y - downY) <= touchSlopPx * 1.8f &&
                                findCategoryAt(x, y, u) == cat
                        ) {
                            onCategoryTileTapped(cat)
                        }
                        return true
                    }
                    LocalTouchTarget.BLANK_WALLPAPER -> {
                        if (
                            isPreviewExpanded &&
                                hypot(x - downX, y - downY) <= touchSlopPx * 2.0f
                        ) {
                            collapsePreview(animated = true)
                        }
                        return true
                    }
                    LocalTouchTarget.NONE -> return false
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                activeLocalTarget = LocalTouchTarget.NONE
                activeLocalPointerId = MotionEvent.INVALID_POINTER_ID
                updatePressedTile(null)
                cancelCameraGestureVisuals()
                return true
            }
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()
        val u = computeScaleU()
        ensureStaticShaders(w, h, u)

        val fastFadeAlpha = computeFastForegroundAlpha()

        // 0. Layer 0 (Secured mode only): 20%-brightness stationary Lockscreen wallpaper + BB10
        //    small padlock centered at (0.50W, 0.82H) revealed underneath the Bezier peel.
        if (!canDismissWithoutBouncer && liftFraction > 0.001f) {
            drawSecuredLowerRevealedZone(canvas, wf, hf, u)
        }

        // 1. Layer 1: Stationary Wallpaper + Diffuse Upper Glow + Defined 168u Bezier Dissolve
        drawCurtainLayer(canvas, wf, hf, u)

        // 2. Layer 2b: Stationary 214u Large Clock + Baseline AM/PM + 60u Date (translateY = 0f)
        val clockAlpha = computeClockAlpha()
        if (clockAlpha > 0.004f) {
            drawStationaryClockAndDate(canvas, wf, u, clockAlpha)
        }

        // 3. Layer 2c: Transparent Left Notification Rail + Red Spark (*) Badge
        if (
            notifState.showNotifications &&
                notifState.activeCategories.isNotEmpty() &&
                fastFadeAlpha > 0.004f
        ) {
            drawLeftNotificationRail(canvas, u, fastFadeAlpha)
        }

        // 4. Layer 2c: Solid #FFFFFFFF 4u Vertical Callout Spine (x = 236u) + `<` Caret (0 scrim!)
        val previewAlpha = previewProgress * fastFadeAlpha
        if (previewAlpha > 0.004f) {
            drawPreviewCalloutSpine(canvas, hf, u, previewAlpha)
        }

        // 5. Layer 2d: Bottom-Right 144u x 144u Camera Tile (hidden when preview is open)
        val camFadeAlpha = computeCameraForegroundAlpha()
        if (camFadeAlpha > 0.004f) {
            drawCameraShortcut(canvas, wf, hf, u, camFadeAlpha)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // Dim exposed lockscreen strictly below Row 1 status bar when locked BB10 Quick Settings
        // panel pulls down, keeping the top lockscreen status bar row completely untouched.
        if (qsExpansionFraction > 0.004f && width > 0 && height > 0) {
            val dimAlpha = (qsExpansionFraction * 0.62f * 255f).roundToInt().coerceIn(0, 255)
            qsDimPaint.color = Color.argb(dimAlpha, 0, 0, 0)
            val topY = statusBarView.row1HeightPx.toFloat().coerceAtLeast(0f)
            canvas.drawRect(0f, topY, width.toFloat(), height.toFloat(), qsDimPaint)
        }
        if (swipeWakeDimFraction > 0.004f && width > 0 && height > 0) {
            val dimAlpha = (swipeWakeDimFraction * 255f).roundToInt().coerceIn(0, 255)
            swipeWakeDimPaint.color = Color.argb(dimAlpha, 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), swipeWakeDimPaint)
        }
    }

    private fun updatePressedTile(category: BB10LockscreenCategory?) {
        if (pressedTileCategory != category) {
            pressedTileCategory = category
            invalidate()
        }
    }

    private fun drawSecuredLowerRevealedZone(canvas: Canvas, wf: Float, hf: Float, u: Float) {
        drawStationaryWallpaperBase(canvas, wf, hf)
        canvas.drawRect(0f, 0f, wf, hf, secureDimOverlayPaint)
        drawBB10PadlockGlyph(
            canvas = canvas,
            cx = 0.50f * wf,
            cy = 0.82f * hf,
            u = u,
            alphaInt = 0xD1,
        )
    }

    private fun drawBB10PadlockGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        u: Float,
        alphaInt: Int,
    ) {
        val clampedAlpha = alphaInt.coerceIn(0, 255)
        if (clampedAlpha <= 0) return

        val shadowColor = Color.argb((clampedAlpha * 0.50f).roundToInt(), 0, 0, 0)
        padlockFillPaint.alpha = clampedAlpha
        padlockFillPaint.setShadowLayer(2.6f * u, 0f, 1.3f * u, shadowColor)
        padlockStrokePaint.alpha = clampedAlpha
        padlockStrokePaint.strokeWidth = 4.2f * u
        padlockStrokePaint.setShadowLayer(2.6f * u, 0f, 1.3f * u, shadowColor)

        val shackleRadius = 9.9f * u
        val archCenterY = cy - 15.0f * u
        padlockPath.reset()
        padlockPath.moveTo(cx - shackleRadius, cy - 4.5f * u)
        padlockPath.lineTo(cx - shackleRadius, archCenterY)
        padlockRect.set(
            cx - shackleRadius,
            archCenterY - shackleRadius,
            cx + shackleRadius,
            archCenterY + shackleRadius,
        )
        padlockPath.arcTo(padlockRect, 180f, 180f, false)
        padlockPath.lineTo(cx + shackleRadius, cy - 4.5f * u)
        canvas.drawPath(padlockPath, padlockStrokePaint)

        padlockPath.reset()
        padlockPath.fillType = Path.FillType.EVEN_ODD
        padlockRect.set(cx - 21f * u, cy - 5f * u, cx + 21f * u, cy + 27f * u)
        val bodyCorner = 3.5f * u
        padlockPath.addRoundRect(padlockRect, bodyCorner, bodyCorner, Path.Direction.CW)

        val keyCy = cy + 8.0f * u
        val keyR = 4.2f * u
        val slotHalfW = 1.8f * u
        val slotBottom = cy + 18.5f * u
        padlockRect.set(cx - keyR, keyCy - keyR, cx + keyR, keyCy + keyR)
        padlockPath.arcTo(padlockRect, 115.38f, 309.24f, true)
        padlockPath.lineTo(cx + slotHalfW, slotBottom)
        padlockPath.lineTo(cx - slotHalfW, slotBottom)
        padlockPath.close()

        canvas.drawPath(padlockPath, padlockFillPaint)
    }

    private fun drawStationaryWallpaperBase(canvas: Canvas, wf: Float, hf: Float): Boolean {
        val bmp = wallpaperBitmap
        val canDrawBmp =
            bmp != null &&
                !bmp.isRecycled &&
                !useFallbackCurtain &&
                (canvas.isHardwareAccelerated || bmp.config != Bitmap.Config.HARDWARE)

        if (canDrawBmp && bmp != null) {
            updateWallpaperCenterCropMatrix(bmp, wf, hf)
            canvas.drawBitmap(bmp, wallpaperMatrix, bitmapPaint)
            return true
        }
        canvas.drawRect(0f, 0f, wf, hf, fallbackCurtainPaint)
        return false
    }

    private fun drawCurtainLayer(
        canvas: Canvas,
        wf: Float,
        hf: Float,
        u: Float,
    ) {
        val lift = liftFraction.coerceIn(0f, 1f)

        // Resting state fast-path: zero offscreen layer overhead & zero top vignette (1:1 S1-S3).
        if (lift <= 0.001f) {
            drawStationaryWallpaperBase(canvas, wf, hf)
            return
        }

        val fx = fingerXFraction.coerceIn(0.15f, 0.85f)
        val xApex = fx * wf
        val archEnv =
            (lift / 0.14f).coerceIn(0f, 1f) * ((1f - lift) / 0.16f).coerceIn(0f, 1f)
        val sagLeft = MAX_SAG_U * u * archEnv * (0.72f + 0.56f * fx)
        val sagRight = MAX_SAG_U * u * archEnv * (0.72f + 0.56f * (1f - fx))
        val yApex = (1f - lift) * hf - (lift * lift) * (98f * u)
        val yLeft = yApex + sagLeft
        val yRight = yApex + sagRight

        val blurRamp = (lift / 0.10f).coerceIn(0f, 1f)
        val blurAbovePx = BLUR_ABOVE_U * u * blurRamp
        val blurBelowPx = BLUR_BELOW_U * u * blurRamp
        val layerBottom = (max(yLeft, yRight) + blurBelowPx + 2f).coerceIn(0f, hf)
        if (layerBottom <= 0.5f) return

        val layerSave = canvas.saveLayer(0f, 0f, wf, layerBottom, null)

        // 1. Stationary Lockscreen Wallpaper (translateY = 0f, zero top vignette per S1-S3)
        val drewStaticWallpaper = drawStationaryWallpaperBase(canvas, wf, hf)

        // 2. Diffuse Upper-Wallpaper Self-Glow (PorterDuff.Mode.ADD, 58% peak) naturally
        //    silhouetting the lifted Bezier contour without a white rim line.
        val sIn = (lift / 0.20f).coerceIn(0f, 1f)
        val sOut = ((1f - lift) / 0.16f).coerceIn(0f, 1f)
        val glowMaster = sIn * sIn * (3f - 2f * sIn) * sOut * sOut * (3f - 2f * sOut)
        val glowBottom = (max(yLeft, yRight) + 0.55f * blurBelowPx).coerceIn(0f, layerBottom)

        if (glowMaster > 0.005f && glowBottom > 4f) {
            val glowSave = canvas.saveLayer(0f, 0f, wf, glowBottom, addCompositePaint)

            if (drewStaticWallpaper && wallpaperBitmap != null) {
                glowBitmapPaint.alpha = (0.58f * glowMaster * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(wallpaperBitmap!!, wallpaperMatrix, glowBitmapPaint)
            } else {
                val fbAlpha = (44f * glowMaster).roundToInt().coerceIn(0, 255)
                glowFallbackPaint.color = Color.argb(fbAlpha, 0xDC, 0xE8, 0xEE)
                canvas.drawRect(0f, 0f, wf, glowBottom, glowFallbackPaint)
            }

            glowVertMatrix.reset()
            glowVertMatrix.setScale(1f, glowBottom)
            unitVertGlowShader.setLocalMatrix(glowVertMatrix)
            canvas.drawRect(0f, 0f, wf, glowBottom, vertGlowDstInPaint)

            glowHorizMatrix.reset()
            glowHorizMatrix.setScale(wf.coerceAtLeast(1f), 1f)
            glowHorizMatrix.postTranslate(xApex, 0f)
            unitHorizGlowShader.setLocalMatrix(glowHorizMatrix)
            canvas.drawRect(0f, 0f, wf, glowBottom, horizGlowDstInPaint)

            canvas.restoreToCount(glowSave)
        }

        // 3. Defined yet graceful 168u (-76u .. +92u) C2 quintic-smootherstep GPU mesh dissolve
        val totalBlurPx = blurAbovePx + blurBelowPx
        if (totalBlurPx > 1f) {
            val row1Base = (MESH_COLS + 1) * 2
            for (col in 0..MESH_COLS) {
                val x = wf * (col.toFloat() / MESH_COLS.toFloat())
                val yc = evaluateCurveY(x, wf, xApex, yApex, sagLeft, sagRight)
                val topIdx = col * 2
                meshVerts[topIdx] = x
                meshVerts[topIdx + 1] = yc - blurAbovePx
                val botIdx = row1Base + topIdx
                meshVerts[botIdx] = x
                meshVerts[botIdx + 1] = yc + blurBelowPx
            }
            canvas.drawBitmapMesh(
                ERASE_GRAD_BITMAP,
                MESH_COLS,
                1,
                meshVerts,
                0,
                null,
                0,
                dstOutBitmapPaint,
            )
        }

        // Solid alpha=255 DST_OUT erase everywhere below y_curve(x) + blurBelowPx
        buildLowerHalfPlanePath(
            out = bezierScratchPath,
            wf = wf,
            xApex = xApex,
            yLeft = yLeft,
            sagLeft = sagLeft,
            yApex = yApex,
            yRight = yRight,
            sagRight = sagRight,
            dy = (blurBelowPx - 1.5f).coerceAtLeast(0f),
            closeY = layerBottom + 4f,
        )
        canvas.drawPath(bezierScratchPath, dstOutSolidPaint)

        canvas.restoreToCount(layerSave)
    }

    private fun evaluateCurveY(
        x: Float,
        wf: Float,
        xApex: Float,
        yApex: Float,
        sagLeft: Float,
        sagRight: Float,
    ): Float {
        return if (x <= xApex) {
            val s = (x / xApex.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val inv = 1f - s
            yApex + sagLeft * inv * inv * (1f + 2f * s)
        } else {
            val t = ((x - xApex) / (wf - xApex).coerceAtLeast(1f)).coerceIn(0f, 1f)
            yApex + sagRight * t * t * (3f - 2f * t)
        }
    }

    private fun buildLowerHalfPlanePath(
        out: Path,
        wf: Float,
        xApex: Float,
        yLeft: Float,
        sagLeft: Float,
        yApex: Float,
        yRight: Float,
        sagRight: Float,
        dy: Float,
        closeY: Float,
    ) {
        val yl = yLeft + dy
        val ya = yApex + dy
        val yr = yRight + dy
        val rightSpan = wf - xApex

        out.reset()
        out.fillType = Path.FillType.WINDING
        out.moveTo(0f, yl)
        out.cubicTo(
            xApex * 0.35f,
            yl - sagLeft * 0.15f,
            xApex * 0.65f,
            ya,
            xApex,
            ya,
        )
        out.cubicTo(
            xApex + rightSpan * 0.35f,
            ya,
            wf - rightSpan * 0.35f,
            yr - sagRight * 0.15f,
            wf,
            yr,
        )
        out.lineTo(wf, closeY)
        out.lineTo(0f, closeY)
        out.close()
    }

    private fun drawStationaryClockAndDate(
        canvas: Canvas,
        wf: Float,
        u: Float,
        alpha: Float,
    ) {
        val alphaInt = (alpha * 255f).roundToInt().coerceIn(0, 255)
        val clockShadowAlpha = (alpha * 175f).roundToInt().coerceIn(0, 175) // #AF000000 peak
        val dateShadowAlpha = (alpha * 168f).roundToInt().coerceIn(0, 168) // #A8000000 peak
        val clockShadowColor = Color.argb(clockShadowAlpha, 0, 0, 0)

        val digitSize = 214f * u
        clockDigitPaint.textSize = digitSize
        clockDigitPaint.alpha = alphaInt
        clockDigitShadowPaint.textSize = digitSize
        clockDigitShadowPaint.color = clockShadowColor

        colonFillPaint.alpha = alphaInt
        colonShadowPaint.color = clockShadowColor

        val amPmSize = 58f * u
        clockAmPmPaint.textSize = amPmSize
        clockAmPmPaint.alpha = alphaInt
        clockAmPmShadowPaint.textSize = amPmSize
        clockAmPmShadowPaint.color = clockShadowColor

        datePaint.textSize = 61f * u
        datePaint.color = Color.argb(alphaInt, 0xF5, 0xF5, 0xF5)
        if (dateShadowAlpha > 4) {
            datePaint.setShadowLayer(
                2.2f * u,
                0f,
                1.0f * u,
                Color.argb(dateShadowAlpha, 0, 0, 0),
            )
        } else {
            datePaint.clearShadowLayer()
        }

        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val is24Hour = DateFormat.is24HourFormat(context)
        val now = Date(clockEpochMs)

        val hourStr = SimpleDateFormat(if (is24Hour) "HH" else "h", locale).format(now)
        val minStr = SimpleDateFormat("mm", locale).format(now)

        val digitBaseline = (300f * u).roundToInt().toFloat()
        val colonSlotW = 60f * u
        val cx = wf * 0.5f

        val hourAdv = clockDigitPaint.measureText(hourStr)
        val minAdv = clockDigitPaint.measureText(minStr)
        clockDigitPaint.getTextBounds(hourStr, 0, hourStr.length, hourBoundsRect)
        clockDigitPaint.getTextBounds(minStr, 0, minStr.length, minBoundsRect)

        // Center true ink bounds [hourInkLeft .. minInkRight] cleanly at cx = 0.5f * wf
        val inkLeftRel = hourBoundsRect.left.toFloat()
        val inkRightRel =
            if (minBoundsRect.right > 0) {
                hourAdv + colonSlotW + minBoundsRect.right.toFloat()
            } else {
                hourAdv + colonSlotW + minAdv
            }
        val hourDrawX = (cx - (inkLeftRel + inkRightRel) * 0.5f).roundToInt().toFloat()
        val colonCx = hourDrawX + hourAdv + 30f * u
        val minDrawX = (hourDrawX + hourAdv + colonSlotW).roundToInt().toFloat()

        val colonR = 9.0f * u
        val cyTop = digitBaseline - 119.5f * u
        val cyBot = digitBaseline - 30.5f * u
        val shadowDy = 1.0f * u

        var amPm = ""
        var amPmDrawX = 0f
        val amPmBaseline = (299f * u).roundToInt().toFloat()
        if (!is24Hour) {
            amPm = SimpleDateFormat("a", locale).format(now)
            clockAmPmPaint.getTextBounds(amPm, 0, amPm.length, amPmBoundsRect)
            val lang = locale.language
            val amPmLeftOfDigits =
                lang.equals("zh", ignoreCase = true) ||
                    lang.equals("ja", ignoreCase = true) ||
                    lang.equals("ko", ignoreCase = true)
            amPmDrawX =
                if (amPmLeftOfDigits) {
                    ((hourDrawX + hourBoundsRect.left) - 33f * u - amPmBoundsRect.right)
                        .roundToInt()
                        .toFloat()
                } else {
                    ((minDrawX + minBoundsRect.right) + 33f * u - amPmBoundsRect.left)
                        .roundToInt()
                        .toFloat()
                }
        }

        // Pass 1: 4-sided dark shadow (shader = null + cached BlurMaskFilter, dy = +1.0u)
        if (clockShadowAlpha > 4) {
            canvas.drawText(hourStr, hourDrawX, digitBaseline + shadowDy, clockDigitShadowPaint)
            canvas.drawCircle(colonCx, cyTop + shadowDy, colonR, colonShadowPaint)
            canvas.drawCircle(colonCx, cyBot + shadowDy, colonR, colonShadowPaint)
            canvas.drawText(minStr, minDrawX, digitBaseline + shadowDy, clockDigitShadowPaint)
            if (amPm.isNotEmpty()) {
                canvas.drawText(amPm, amPmDrawX, amPmBaseline + shadowDy, clockAmPmShadowPaint)
            }
        }

        // Pass 2: Razor-sharp #ECECEC -> #D0D0D0 gradient fill at integer-snapped coordinates
        canvas.drawText(hourStr, hourDrawX, digitBaseline, clockDigitPaint)
        canvas.drawCircle(colonCx, cyTop, colonR, colonFillPaint)
        canvas.drawCircle(colonCx, cyBot, colonR, colonFillPaint)
        canvas.drawText(minStr, minDrawX, digitBaseline, clockDigitPaint)
        if (amPm.isNotEmpty()) {
            canvas.drawText(amPm, amPmDrawX, amPmBaseline, clockAmPmPaint)
        }

        val dateStr = formatLockscreenShortDate(now, locale)
        val dateBaseline = (372f * u).roundToInt().toFloat()
        canvas.drawText(dateStr, cx.roundToInt().toFloat(), dateBaseline, datePaint)
    }

    private fun drawLeftNotificationRail(
        canvas: Canvas,
        u: Float,
        fastFadeAlpha: Float,
    ) {
        val categories = notifState.activeCategories
        if (categories.isEmpty()) return

        val pressW = RAIL_PRESS_WIDTH_U * u
        val tileH = RAIL_TILE_HEIGHT_U * u
        var tileTop = RAIL_START_Y_U * u

        val fgAlphaInt = (fastFadeAlpha * 255f).roundToInt().coerceIn(0, 255)
        val baseShadowAlpha = (fastFadeAlpha * 140f).roundToInt().coerceIn(0, 140)
        if (baseShadowAlpha > 6) {
            val sc = Color.argb(baseShadowAlpha, 0, 0, 0)
            glyphFillPaint.setShadowLayer(2.6f * u, 0f, 1.4f * u, sc)
            glyphStrokePaint.setShadowLayer(2.6f * u, 0f, 1.4f * u, sc)
            railCountPaint.setShadowLayer(2.6f * u, 0f, 1.4f * u, sc)
        } else {
            glyphFillPaint.clearShadowLayer()
            glyphStrokePaint.clearShadowLayer()
            railCountPaint.clearShadowLayer()
        }

        railCountPaint.textSize = 50f * u
        railCountPaint.color = 0xFFF5F5F5.toInt()
        railCountPaint.alpha = fgAlphaInt

        val sparkCategories = notifState.sparkCategories

        for (cat in categories) {
            val tileBottom = tileTop + tileH

            // Resting & Selected tile backgrounds are 100% transparent; subtle tactile press only
            // while finger is actively holding ACTION_DOWN on this tile.
            if (cat == pressedTileCategory) {
                val pressAlpha = (38f * fastFadeAlpha).roundToInt().coerceIn(0, 255) // 0x26
                if (pressAlpha > 0) {
                    tilePressPaint.color = Color.argb(pressAlpha, 255, 255, 255)
                    canvas.drawRect(0f, tileTop, pressW, tileBottom, tilePressPaint)
                }
            }

            BB10CategoryGlyphRenderer.drawCategoryGlyph(
                canvas = canvas,
                category = cat,
                cx = RAIL_ICON_CX_U * u,
                iconTop = tileTop + 13f * u,
                scaleU = u,
                fillPaint = glyphFillPaint,
                strokePaint = glyphStrokePaint,
                alphaInt = fgAlphaInt,
            )

            if (sparkCategories.contains(cat)) {
                BB10CategoryGlyphRenderer.drawSparkBadge(
                    canvas = canvas,
                    cx = 141.5f * u,
                    cy = tileTop + 7.5f * u,
                    scaleU = u,
                    circlePaint = sparkCirclePaint,
                    spokePaint = sparkSpokePaint,
                    alphaInt = fgAlphaInt,
                )
            }

            val count = notifState.counts[cat] ?: 0
            val countText = if (count > 99) "99+" else count.toString()
            canvas.drawText(countText, RAIL_ICON_CX_U * u, tileTop + 134f * u, railCountPaint)

            tileTop = tileBottom
        }
    }

    private fun drawPreviewCalloutSpine(
        canvas: Canvas,
        hf: Float,
        u: Float,
        previewAlpha: Float,
    ) {
        val spineX = CALLOUT_SPINE_X_U * u
        val spineTop = CALLOUT_SPINE_TOP_U * u

        val categories = notifState.activeCategories
        val activeIdx =
            selectedCategory?.let { categories.indexOf(it) }?.takeIf { it >= 0 }
                ?: lastSelectedTileIndex.coerceIn(0, (categories.size - 1).coerceAtLeast(0))
        val selectedTileTop = RAIL_START_Y_U * u + activeIdx * (RAIL_TILE_HEIGHT_U * u)
        val caretCy = selectedTileTop + 41f * u

        val previewContentBottom = computePreviewContentBottomPx(u)
        val maxSpineBottom = min(hf - 16f * u, 1360f * u)
        val spineBottom =
            max(previewContentBottom + 16f * u, caretCy + 42f * u)
                .coerceIn(caretCy + 32f * u, maxSpineBottom.coerceAtLeast(caretCy + 32f * u))

        calloutSpinePath.reset()
        calloutSpinePath.moveTo(spineX, spineTop)
        calloutSpinePath.lineTo(spineX, caretCy - 27f * u)
        calloutSpinePath.lineTo(spineX - 27f * u, caretCy)
        calloutSpinePath.lineTo(spineX, caretCy + 27f * u)
        calloutSpinePath.lineTo(spineX, spineBottom)

        previewSpinePaint.strokeWidth = (4.0f * u).coerceAtLeast(1.5f)
        previewSpinePaint.color = Color.WHITE
        previewSpinePaint.alpha = (previewAlpha * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawPath(calloutSpinePath, previewSpinePaint)
    }

    private fun computePreviewContentBottomPx(u: Float): Float {
        val childCount = previewRecyclerView.childCount
        if (childCount > 0 && previewRecyclerView.height > 0) {
            var maxBottom = 0
            for (i in 0 until childCount) {
                val child = previewRecyclerView.getChildAt(i)
                if (child.bottom > maxBottom) {
                    maxBottom = child.bottom
                }
            }
            val rvTop = previewRecyclerView.top
            val clampedBottom = min(maxBottom, previewRecyclerView.height)
            return (rvTop + clampedBottom).toFloat()
        }
        val itemCount = previewAdapter.itemCount.coerceAtLeast(1)
        val estPx =
            PREVIEW_RV_TOP_U * u +
                itemCount * (98f * u) +
                (itemCount - 1).coerceAtLeast(0) * (96f * u)
        return min(estPx, PREVIEW_RV_BOTTOM_U * u)
    }

    private fun drawCameraShortcut(
        canvas: Canvas,
        wf: Float,
        hf: Float,
        u: Float,
        camFadeAlpha: Float,
    ) {
        val dx = cameraDragOffsetX
        val dy = cameraBounceOffsetY + cameraDragOffsetY

        // 1. 144u x 144u #24000000 backing square at [wf - 160u .. wf - 16u] x [hf - 144u .. hf]
        val tileBgAlpha = (36f * camFadeAlpha).roundToInt().coerceIn(0, 255) // 0x24
        if (tileBgAlpha > 0) {
            cameraTileBgPaint.color = Color.argb(tileBgAlpha, 0, 0, 0)
            cameraTileRect.set(
                wf - 160f * u + dx,
                hf - 144f * u + dy,
                wf - 16f * u + dx,
                hf + dy,
            )
            canvas.drawRect(cameraTileRect, cameraTileBgPaint)
        }

        // 2. 100% #FFFFFFFF rangefinder glyph centered at (wf - 88u, hf - 78.5u)
        val drawCx = wf - 88f * u + dx
        val drawCy = hf - 78.5f * u + dy
        val camAlphaInt = (camFadeAlpha * 255f).roundToInt().coerceIn(0, 255)

        val shadowAlpha = (camFadeAlpha * 136f).roundToInt().coerceIn(0, 136)
        if (shadowAlpha > 6) {
            cameraFillPaint.setShadowLayer(
                2.5f * u,
                0f,
                1.5f * u,
                Color.argb(shadowAlpha, 0, 0, 0),
            )
        } else {
            cameraFillPaint.clearShadowLayer()
        }

        if (cameraHoldProgress > 0.015f && !cameraLaunchedForTouch) {
            val ringRadius = 52f * u
            cameraArcRect.set(
                drawCx - ringRadius,
                drawCy - ringRadius,
                drawCx + ringRadius,
                drawCy + ringRadius,
            )
            cameraRingTrackPaint.strokeWidth = 2.6f * u
            cameraRingTrackPaint.alpha = (54f * camFadeAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawOval(cameraArcRect, cameraRingTrackPaint)

            cameraRingArcPaint.strokeWidth = 3.2f * u
            cameraRingArcPaint.alpha = (242f * camFadeAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawArc(
                cameraArcRect,
                -90f,
                360f * cameraHoldProgress.coerceIn(0f, 1f),
                false,
                cameraRingArcPaint,
            )
        }

        BB10CategoryGlyphRenderer.drawCameraGlyph(
            canvas = canvas,
            cx = drawCx,
            cy = drawCy,
            scaleU = u,
            fillPaint = cameraFillPaint,
            alphaInt = camAlphaInt,
        )
    }

    private fun onCategoryTileTapped(category: BB10LockscreenCategory) {
        if (isPreviewExpanded && selectedCategory == category) {
            collapsePreview(animated = true)
            return
        }
        val switchingCategory = selectedCategory != category
        selectedCategory = category
        val idx = notifState.activeCategories.indexOf(category)
        if (idx >= 0) {
            lastSelectedTileIndex = idx
        }
        previewAdapter.submitItems(
            notifState.itemsByCategory[category].orEmpty(),
            computeScaleU(),
            preserveArmedIfPresent = !switchingCategory,
        )
        if (switchingCategory) {
            previewAdapter.clearArmedItem()
            previewRecyclerView.scrollToPosition(0)
        }
        expandPreview()
        scheduleAutoCollapseTimer()
    }

    private fun expandPreview() {
        isPreviewExpanded = true
        animatePreviewTo(1f)
    }

    private fun collapsePreview(animated: Boolean) {
        pauseAutoCollapseTimer()
        if (!animated) {
            collapsePreviewImmediate()
            return
        }
        isPreviewExpanded = false
        previewAdapter.clearArmedItem()
        animatePreviewTo(0f)
    }

    private fun animatePreviewTo(target: Float) {
        previewAnimator?.cancel()
        val start = previewProgress
        if (abs(target - start) < 0.005f) {
            previewProgress = target
            if (target <= 0f) {
                selectedCategory = null
            }
            updateChildVisibilitiesAndAlphas()
            invalidate()
            return
        }
        previewAnimator =
            ValueAnimator.ofFloat(start, target).apply {
                duration = PREVIEW_FADE_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    previewProgress = anim.animatedValue as Float
                    updateChildVisibilitiesAndAlphas()
                    invalidate()
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (previewAnimator === animation) {
                                previewAnimator = null
                            }
                            if (!cancelled) {
                                previewProgress = target
                                if (target <= 0f) {
                                    selectedCategory = null
                                }
                                updateChildVisibilitiesAndAlphas()
                                invalidate()
                            }
                        }
                    }
                )
                start()
            }
    }

    private fun pauseAutoCollapseTimer() {
        uiHandler.removeCallbacks(autoCollapseRunnable)
    }

    private fun scheduleAutoCollapseTimer() {
        uiHandler.removeCallbacks(autoCollapseRunnable)
        if (isPreviewExpanded) {
            uiHandler.postDelayed(autoCollapseRunnable, PREVIEW_AUTO_COLLAPSE_MS)
        }
    }

    private fun startCameraTouchGesture() {
        cameraLaunchedForTouch = false
        cameraBounceAnimator?.cancel()
        cameraBounceOffsetY = 0f
        cameraDragOffsetX = 0f
        cameraDragOffsetY = 0f
        cameraHoldProgress = 0f

        cameraHoldAnimator?.cancel()
        cameraHoldAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CAMERA_HOLD_DURATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    cameraHoldProgress = anim.animatedValue as Float
                    invalidate()
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (cameraHoldAnimator === animation) {
                                cameraHoldAnimator = null
                            }
                            if (!cancelled && !cameraLaunchedForTouch) {
                                triggerCameraLaunch()
                            }
                        }
                    }
                )
                start()
            }
        invalidate()
    }

    private fun updateCameraTouchMove(x: Float, y: Float) {
        if (cameraLaunchedForTouch) return
        val dx = x - downX
        val dy = y - downY

        if (dx > 20f * density || dy > 20f * density) {
            cameraHoldAnimator?.cancel()
            cameraHoldAnimator = null
            cameraHoldProgress = 0f
            cameraDragOffsetX = 0f
            cameraDragOffsetY = 0f
            invalidate()
            return
        }

        val inwardLeft = max(0f, downX - x)
        val inwardUp = max(0f, downY - y)
        val inwardDist = hypot(inwardLeft, inwardUp)
        val launchDragThresholdPx = CAMERA_DRAG_LAUNCH_DP * density

        if (inwardDist >= launchDragThresholdPx) {
            triggerCameraLaunch()
            return
        }

        val maxVisualFollowPx = 18f * density
        cameraDragOffsetX = (-inwardLeft * 0.35f).coerceAtLeast(-maxVisualFollowPx)
        cameraDragOffsetY = (-inwardUp * 0.35f).coerceAtLeast(-maxVisualFollowPx)
        invalidate()
    }

    private fun finishCameraTouchUp(x: Float, y: Float, eventTime: Long) {
        val alreadyLaunched = cameraLaunchedForTouch
        cancelCameraGestureVisuals()
        if (alreadyLaunched) return

        val elapsedMs = eventTime - downEventTime
        val totalDrag = hypot(x - downX, y - downY)
        if (elapsedMs < CAMERA_HOLD_DURATION_MS && totalDrag < CAMERA_TAP_MAX_DRAG_DP * density) {
            playCameraAntiPocketBounce()
        }
    }

    private fun triggerCameraLaunch() {
        cameraLaunchedForTouch = true
        cancelCameraGestureVisuals()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onLaunchCamera?.invoke()
    }

    private fun cancelCameraGestureVisuals() {
        cameraHoldAnimator?.cancel()
        cameraHoldAnimator = null
        cameraHoldProgress = 0f
        cameraDragOffsetX = 0f
        cameraDragOffsetY = 0f
        invalidate()
    }

    private fun playCameraAntiPocketBounce() {
        cameraBounceAnimator?.cancel()
        val peakPx = -CAMERA_BOUNCE_PEAK_DP * density
        val reboundPx = 2.0f * density
        val holder =
            PropertyValuesHolder.ofKeyframe(
                "bounceY",
                Keyframe.ofFloat(0f, 0f),
                Keyframe.ofFloat(0.38f, peakPx),
                Keyframe.ofFloat(0.76f, reboundPx),
                Keyframe.ofFloat(1f, 0f),
            )
        cameraBounceAnimator =
            ValueAnimator.ofPropertyValuesHolder(holder).apply {
                duration = CAMERA_BOUNCE_DURATION_MS
                addUpdateListener { anim ->
                    cameraBounceOffsetY = anim.animatedValue as Float
                    invalidate()
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (cameraBounceAnimator === animation) {
                                cameraBounceAnimator = null
                            }
                            cameraBounceOffsetY = 0f
                            invalidate()
                        }
                    }
                )
                start()
            }
    }

    private fun findCategoryAt(
        x: Float,
        y: Float,
        u: Float,
    ): BB10LockscreenCategory? {
        if (!notifState.showNotifications) return null
        val categories = notifState.activeCategories
        if (categories.isEmpty()) return null
        if (x < 0f || x > RAIL_PRESS_WIDTH_U * u) return null
        val startY = RAIL_START_Y_U * u
        val tileH = RAIL_TILE_HEIGHT_U * u
        if (y < startY) return null
        val idx = ((y - startY) / tileH).toInt()
        return if (idx in categories.indices) categories[idx] else null
    }

    private fun updateMediaStripContent() {
        val state = mediaState
        if (!state.active) {
            mediaStripContainer.visibility = GONE
            return
        }
        val u = computeScaleU()
        mediaTitleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 32f * u)
        val t = state.title.trim()
        val a = state.artist.trim()
        mediaTitleView.text =
            when {
                t.isNotEmpty() && a.isNotEmpty() -> "$t \u00B7 $a"
                t.isNotEmpty() -> t
                a.isNotEmpty() -> a
                else -> ""
            }
        mediaPlayPauseBtn.kind =
            if (state.isPlaying) {
                BB10MediaGlyphButton.Kind.PAUSE
            } else {
                BB10MediaGlyphButton.Kind.PLAY
            }
        mediaPlayPauseBtn.contentDescription =
            context.getString(
                if (state.isPlaying) {
                    R.string.bb10_lockscreen_media_pause
                } else {
                    R.string.bb10_lockscreen_media_play
                }
            )
    }

    private fun updateChildVisibilitiesAndAlphas() {
        val statusLiftFade =
            if (liftFraction <= 0.62f) {
                1f
            } else {
                1f - ((liftFraction - 0.62f) / (0.92f - 0.62f)).coerceIn(0f, 1f)
            }
        // Keep Lockscreen Row 1 status bar stationary and un-faded during Quick Settings pull-down
        // (QS drawer slides out strictly below statusBarHeight and naturally covers Row 2 '%').
        statusBarView.alpha = statusLiftFade.coerceIn(0f, 1f)

        val fastFade = computeFastForegroundAlpha()
        val showMedia = mediaState.active && fastFade > 0.01f && qsExpansionFraction < 0.25f
        mediaStripContainer.visibility = if (showMedia) VISIBLE else GONE
        mediaStripContainer.alpha = fastFade

        val previewAlpha = (previewProgress * fastFade).coerceIn(0f, 1f)
        previewRecyclerView.alpha = previewAlpha
        val showPreview =
            previewAlpha > 0.01f && (selectedCategory != null || previewProgress > 0.01f)
        previewRecyclerView.visibility = if (showPreview) VISIBLE else GONE
        cameraA11yAnchor.visibility = if (previewProgress > 0.1f) GONE else VISIBLE
    }

    /** Left notification rail, inline preview, and media strip fade out 0.00..0.16. */
    private fun computeFastForegroundAlpha(): Float {
        val liftFade = 1f - (liftFraction / 0.16f).coerceIn(0f, 1f)
        val qsFade = 1f - (qsExpansionFraction / 0.25f).coerceIn(0f, 1f)
        return (liftFade * qsFade).coerceIn(0f, 1f)
    }

    /** Camera tile hides completely when preview is open and fades out over lift 0.00..0.10. */
    private fun computeCameraForegroundAlpha(): Float {
        val liftFade = 1f - (liftFraction / 0.10f).coerceIn(0f, 1f)
        val previewHide = (1f - previewProgress).coerceIn(0f, 1f)
        val qsFade = 1f - (qsExpansionFraction / 0.25f).coerceIn(0f, 1f)
        return (liftFade * previewHide * qsFade).coerceIn(0f, 1f)
    }

    /** Stationary large clock & date stay 1.0 up to 0.58, then fade 0.58..0.88 in both modes. */
    private fun computeClockAlpha(): Float {
        val liftFade =
            if (liftFraction <= 0.58f) {
                1f
            } else {
                1f - ((liftFraction - 0.58f) / (0.88f - 0.58f)).coerceIn(0f, 1f)
            }
        val qsFade = 1f - (qsExpansionFraction / 0.35f).coerceIn(0f, 1f)
        return (liftFade * qsFade).coerceIn(0f, 1f)
    }

    private fun computeScaleU(): Float {
        val w = width
        val h = height
        val shortSide =
            if (w > 0 && h > 0) {
                min(w, h).toFloat()
            } else {
                val dm = resources.displayMetrics
                min(dm.widthPixels, dm.heightPixels).toFloat()
            }
        return (shortSide / 1440f).coerceAtLeast(0.5f)
    }

    private fun ensureStaticShaders(w: Int, h: Int, u: Float) {
        if (cachedShaderW == w && cachedShaderH == h) return
        cachedShaderW = w
        cachedShaderH = h
        val hf = h.toFloat()

        fallbackCurtainPaint.shader =
            LinearGradient(
                0f,
                0f,
                0f,
                hf,
                0xFF14161A.toInt(),
                0xFF08090C.toInt(),
                Shader.TileMode.CLAMP,
            )

        val clockBlurMask =
            BlurMaskFilter((2.2f * u).coerceAtLeast(0.5f), BlurMaskFilter.Blur.NORMAL)
        clockDigitShadowPaint.shader = null
        clockDigitShadowPaint.maskFilter = clockBlurMask
        clockAmPmShadowPaint.shader = null
        clockAmPmShadowPaint.maskFilter = clockBlurMask
        colonShadowPaint.shader = null
        colonShadowPaint.maskFilter = clockBlurMask

        val clockShader =
            LinearGradient(
                0f,
                146f * u,
                0f,
                304f * u,
                0xFFECECEC.toInt(),
                0xFFD0D0D0.toInt(),
                Shader.TileMode.CLAMP,
            )
        clockDigitPaint.clearShadowLayer()
        clockDigitPaint.maskFilter = null
        clockDigitPaint.shader = clockShader
        clockAmPmPaint.clearShadowLayer()
        clockAmPmPaint.maskFilter = null
        clockAmPmPaint.shader = clockShader
        colonFillPaint.clearShadowLayer()
        colonFillPaint.maskFilter = null
        colonFillPaint.shader = clockShader
    }

    private fun updateWallpaperCenterCropMatrix(bmp: Bitmap, dstW: Float, dstH: Float) {
        val bw = bmp.width
        val bh = bmp.height
        if (
            cachedBmpRef === bmp &&
                cachedBmpW == dstW.toInt() &&
                cachedBmpH == dstH.toInt()
        ) {
            return
        }
        cachedBmpRef = bmp
        cachedBmpW = dstW.toInt()
        cachedBmpH = dstH.toInt()

        wallpaperMatrix.reset()
        if (bw <= 0 || bh <= 0) return
        val scale = max(dstW / bw.toFloat(), dstH / bh.toFloat())
        val dx = (dstW - bw * scale) * 0.5f
        val dy = (dstH - bh * scale) * 0.5f
        wallpaperMatrix.setScale(scale, scale)
        wallpaperMatrix.postTranslate(dx, dy)
    }

    private fun registerTimeReceiverIfNeeded() {
        if (timeReceiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
        runCatching {
            context.registerReceiver(timeReceiver, filter)
            timeReceiverRegistered = true
        }
    }

    private fun unregisterTimeReceiver() {
        if (!timeReceiverRegistered) return
        timeReceiverRegistered = false
        runCatching { context.unregisterReceiver(timeReceiver) }
    }

    companion object {
        private const val RAIL_START_Y_U = 574f
        private const val RAIL_TILE_HEIGHT_U = 173f
        private const val RAIL_ICON_CX_U = 104f
        private const val RAIL_PRESS_WIDTH_U = 192f

        private const val CALLOUT_SPINE_X_U = 236f
        private const val CALLOUT_SPINE_TOP_U = 440f

        private const val PREVIEW_RV_LEFT_U = 288f
        private const val PREVIEW_RV_RIGHT_U = 1281f
        private const val PREVIEW_RV_TOP_U = 456f
        private const val PREVIEW_RV_BOTTOM_U = 1340f

        private const val MAX_SAG_U = 78f
        private const val BLUR_ABOVE_U = 76f
        private const val BLUR_BELOW_U = 92f
        private const val MESH_COLS = 32

        /**
         * Pre-allocated `4 × 256` `ARGB_8888` mask texture with a `C2`-continuous quintic
         * smootherstep (`6t^5 - 15t^4 + 10t^3`) alpha ramp (`0` at top -> `255` at bottom).
         */
        private val ERASE_GRAD_BITMAP: Bitmap by lazy {
            val w = 4
            val h = 256
            val pixels = IntArray(w * h)
            for (r in 0 until h) {
                val t = r.toFloat() / (h - 1).toFloat()
                val quintic = t * t * t * (t * (t * 6f - 15f) + 10f)
                val a = (quintic * 255f).roundToInt().coerceIn(0, 255)
                val color = Color.argb(a, 255, 255, 255)
                val rowBase = r * w
                for (c in 0 until w) {
                    pixels[rowBase + c] = color
                }
            }
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        }

        private const val PREVIEW_FADE_DURATION_MS = 180L
        private const val PREVIEW_AUTO_COLLAPSE_MS = 3_500L

        private const val CAMERA_MIN_HIT_BOX_DP = 58f
        private const val CAMERA_HOLD_DURATION_MS = 400L
        private const val CAMERA_DRAG_LAUNCH_DP = 36f
        private const val CAMERA_TAP_MAX_DRAG_DP = 18f
        private const val CAMERA_BOUNCE_PEAK_DP = 14f
        private const val CAMERA_BOUNCE_DURATION_MS = 320L

        internal fun formatLockscreenShortDate(now: Date, locale: Locale): String {
            if (locale.language.equals("zh", ignoreCase = true)) {
                return SimpleDateFormat("M月d日E", locale)
                    .format(now)
                    .replace("星期", "周")
                    .replace(" ", "")
            }
            if (locale.language.equals("en", ignoreCase = true)) {
                return SimpleDateFormat("EEE, MMM d", locale).format(now)
            }
            val pattern = DateFormat.getBestDateTimePattern(locale, "MMMEd")
            return SimpleDateFormat(pattern, locale).format(now)
        }

        internal fun formatPreviewItemTimestamp(
            timestampMs: Long,
            nowMs: Long,
            is24Hour: Boolean,
            locale: Locale,
        ): String {
            if (timestampMs <= 0L) return ""
            val itemCal = Calendar.getInstance(locale).apply { timeInMillis = timestampMs }
            val nowCal = Calendar.getInstance(locale).apply { timeInMillis = nowMs }
            val sameYear = itemCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
            val sameDay =
                sameYear && itemCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)

            val itemDate = Date(timestampMs)
            if (sameDay) {
                if (is24Hour) {
                    return SimpleDateFormat("HH:mm", locale).format(itemDate)
                }
                val isCjk =
                    locale.language.equals("zh", ignoreCase = true) ||
                        locale.language.equals("ja", ignoreCase = true) ||
                        locale.language.equals("ko", ignoreCase = true)
                val pattern = if (isCjk) "ah:mm" else "h:mm a"
                return SimpleDateFormat(pattern, locale).format(itemDate)
            }

            if (!sameYear) {
                if (locale.language.equals("zh", ignoreCase = true)) {
                    return SimpleDateFormat("yyyy年M月d日", locale).format(itemDate)
                }
                val pattern = DateFormat.getBestDateTimePattern(locale, "yMMMd")
                return SimpleDateFormat(pattern, locale).format(itemDate)
            }

            if (locale.language.equals("zh", ignoreCase = true)) {
                return SimpleDateFormat("M月d日", locale).format(itemDate)
            }
            val pattern = DateFormat.getBestDateTimePattern(locale, "MMMd")
            return SimpleDateFormat(pattern, locale).format(itemDate)
        }
    }
}

/**
 * Crisp pure-white BB10 media transport icon button (`40dp × 40dp` hit target).
 */
private class BB10MediaGlyphButton(
    context: Context,
    kind: Kind,
) : View(context) {

    enum class Kind {
        PREVIOUS,
        PLAY,
        PAUSE,
        NEXT,
    }

    var kind: Kind = kind
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val d = resources.displayMetrics.density
    private val glyphPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(2.2f * d, 0f, 1.0f * d, 0x80000000.toInt())
        }
    private val pressBgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x28FFFFFF
            style = Paint.Style.FILL
        }
    private val glyphPath = Path()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun setPressed(pressed: Boolean) {
        val changed = isPressed != pressed
        super.setPressed(pressed)
        if (changed) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f

        if (isPressed) {
            val r = min(w, h) * 0.44f
            canvas.drawCircle(cx, cy, r, pressBgPaint)
        }

        glyphPath.reset()
        when (kind) {
            Kind.PREVIOUS -> {
                val barW = 2.0f * d
                val halfH = 6.5f * d
                val leftBarX = cx - 6.8f * d
                glyphPath.addRect(
                    leftBarX,
                    cy - halfH,
                    leftBarX + barW,
                    cy + halfH,
                    Path.Direction.CW,
                )
                glyphPath.moveTo(leftBarX + barW + 0.8f * d, cy)
                glyphPath.lineTo(cx + 6.8f * d, cy - halfH)
                glyphPath.lineTo(cx + 6.8f * d, cy + halfH)
                glyphPath.close()
            }
            Kind.PLAY -> {
                val halfH = 7.4f * d
                glyphPath.moveTo(cx - 4.8f * d, cy - halfH)
                glyphPath.lineTo(cx + 6.8f * d, cy)
                glyphPath.lineTo(cx - 4.8f * d, cy + halfH)
                glyphPath.close()
            }
            Kind.PAUSE -> {
                val barW = 3.2f * d
                val halfH = 6.8f * d
                val gap = 2.4f * d
                glyphPath.addRect(
                    cx - gap - barW,
                    cy - halfH,
                    cx - gap,
                    cy + halfH,
                    Path.Direction.CW,
                )
                glyphPath.addRect(
                    cx + gap,
                    cy - halfH,
                    cx + gap + barW,
                    cy + halfH,
                    Path.Direction.CW,
                )
            }
            Kind.NEXT -> {
                val barW = 2.0f * d
                val halfH = 6.5f * d
                val rightBarX = cx + 6.8f * d - barW
                glyphPath.moveTo(rightBarX - 0.8f * d, cy)
                glyphPath.lineTo(cx - 6.8f * d, cy - halfH)
                glyphPath.lineTo(cx - 6.8f * d, cy + halfH)
                glyphPath.close()
                glyphPath.addRect(
                    rightBarX,
                    cy - halfH,
                    rightBarX + barW,
                    cy + halfH,
                    Path.Direction.CW,
                )
            }
        }
        canvas.drawPath(glyphPath, glyphPaint)
    }
}

/**
 * Borderless BB10 notification preview adapter with in-place two-tap `点按打开` / `Tap to open`
 * confirmation (`S2` 1:1: preserves exact item height while dimming sibling rows to `0.30f`).
 */
private class PreviewNotifAdapter(
    private val onFirstTapArm: () -> Unit,
    private val onSecondTapOpen: (BB10LockscreenNotifItem) -> Unit,
) : RecyclerView.Adapter<PreviewNotifAdapter.Holder>() {

    private var items: List<BB10LockscreenNotifItem> = emptyList()
    private var scaleU: Float = 1f

    var armedItemId: String? = null
        private set

    fun submitItems(
        newItems: List<BB10LockscreenNotifItem>,
        u: Float,
        preserveArmedIfPresent: Boolean,
    ) {
        items = newItems
        scaleU = u
        if (!preserveArmedIfPresent || newItems.none { it.id == armedItemId }) {
            armedItemId = null
        }
        notifyDataSetChanged()
    }

    fun clearArmedItem() {
        if (armedItemId != null) {
            armedItemId = null
            notifyDataSetChanged()
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val root =
            FrameLayout(ctx).apply {
                isClickable = true
                isFocusable = true
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val normalContent =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = false
                isFocusable = false
                layoutParams =
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val topRow =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
                isFocusable = false
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val titleView =
            TextView(ctx).apply {
                setTextColor(0xFFF5F5F5.toInt())
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                isClickable = false
                isFocusable = false
                layoutParams =
                    LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
            }

        val timeView =
            TextView(ctx).apply {
                setTextColor(0xFFF0F0F0.toInt())
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                isSingleLine = true
                includeFontPadding = false
                isClickable = false
                isFocusable = false
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val bodyView =
            TextView(ctx).apply {
                setTextColor(0xFFF5F5F5.toInt())
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                isClickable = false
                isFocusable = false
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val tapToOpenView =
            TextView(ctx).apply {
                setTextColor(0xFFF5F5F5.toInt())
                typeface = Typeface.create("sans-serif", Typeface.ITALIC)
                isSingleLine = true
                includeFontPadding = false
                isClickable = false
                isFocusable = false
                visibility = View.GONE
                layoutParams =
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_VERTICAL or Gravity.START,
                    )
            }

        topRow.addView(titleView)
        topRow.addView(timeView)
        normalContent.addView(topRow)
        normalContent.addView(bodyView)
        root.addView(normalContent)
        root.addView(tapToOpenView)
        return Holder(root, normalContent, titleView, timeView, bodyView, tapToOpenView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val u = scaleU
        val ctx = holder.root.context
        val locale = ctx.resources.configuration.locales[0] ?: Locale.getDefault()
        val is24Hour = DateFormat.is24HourFormat(ctx)

        val rootLp = holder.root.layoutParams as RecyclerView.LayoutParams
        rootLp.topMargin = if (position == 0) 0 else (96f * u).roundToInt()
        rootLp.bottomMargin = 0
        holder.root.layoutParams = rootLp

        val shadowBlur = 2.4f * u
        val shadowDy = 1.2f * u
        val shadowColor = 0x99000000.toInt()

        holder.titleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * u)
        holder.titleView.setShadowLayer(shadowBlur, 0f, shadowDy, shadowColor)
        holder.titleView.text = item.title

        (holder.timeView.layoutParams as LinearLayout.LayoutParams).marginStart =
            (20f * u).roundToInt()
        holder.timeView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 38f * u)
        holder.timeView.setShadowLayer(shadowBlur, 0f, shadowDy, shadowColor)
        holder.timeView.text =
            BB10LockscreenContainerView.formatPreviewItemTimestamp(
                timestampMs = item.timestampMs,
                nowMs = System.currentTimeMillis(),
                is24Hour = is24Hour,
                locale = locale,
            )

        val bodyText = item.body.trim()
        if (bodyText.isNotEmpty()) {
            holder.bodyView.visibility = View.VISIBLE
            (holder.bodyView.layoutParams as LinearLayout.LayoutParams).topMargin =
                (18f * u).roundToInt()
            holder.bodyView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 38f * u)
            holder.bodyView.setLineSpacing(6f * u, 1f)
            holder.bodyView.setShadowLayer(shadowBlur, 0f, shadowDy, shadowColor)
            holder.bodyView.text = bodyText
        } else {
            holder.bodyView.visibility = View.GONE
            holder.bodyView.text = ""
        }

        val tapLp = holder.tapToOpenView.layoutParams as FrameLayout.LayoutParams
        tapLp.marginStart = (12f * u).roundToInt() // 288u + 12u = 300u matching S2 1:1
        holder.tapToOpenView.layoutParams = tapLp
        holder.tapToOpenView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * u)
        holder.tapToOpenView.setShadowLayer(shadowBlur, 0f, shadowDy, shadowColor)
        holder.tapToOpenView.text = ctx.getString(R.string.bb10_lockscreen_tap_to_open)

        val currentArmed = armedItemId
        val isArmed = (currentArmed == item.id)
        if (isArmed) {
            // INVISIBLE keeps the exact measured item height so rows below & spineBottom stay 0px fixed!
            holder.normalContent.visibility = View.INVISIBLE
            holder.normalContent.alpha = 1f
            holder.tapToOpenView.visibility = View.VISIBLE
        } else {
            holder.normalContent.visibility = View.VISIBLE
            holder.normalContent.alpha = if (currentArmed != null) 0.30f else 1.0f
            holder.tapToOpenView.visibility = View.GONE
        }

        holder.root.setOnClickListener {
            if (armedItemId == item.id) {
                armedItemId = null
                notifyDataSetChanged()
                onSecondTapOpen(item)
            } else {
                armedItemId = item.id
                notifyDataSetChanged()
                onFirstTapArm()
            }
        }
    }

    class Holder(
        val root: FrameLayout,
        val normalContent: LinearLayout,
        val titleView: TextView,
        val timeView: TextView,
        val bodyView: TextView,
        val tapToOpenView: TextView,
    ) : RecyclerView.ViewHolder(root)
}
