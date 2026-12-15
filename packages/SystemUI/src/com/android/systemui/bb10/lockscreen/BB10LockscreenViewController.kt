/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.StatusBarManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import com.android.systemui.CoreStartable
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.bb10.qs.BB10QuickSettingsDependencies
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.KeyguardUnlockAnimationController
import com.android.systemui.keyguard.KeyguardViewMediator
import com.android.systemui.keyguard.ScreenLifecycle
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.res.R
import com.android.systemui.shade.CameraLauncher
import com.android.systemui.statusbar.NotificationShadeWindowController
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.SysuiStatusBarStateController
import com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager
import com.android.systemui.statusbar.phone.StatusBarWindowCallback
import com.android.systemui.statusbar.policy.KeyguardStateController
import dagger.Lazy
import java.io.PrintWriter
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Coordinates the BB10 OS 10.3 Lockscreen lifecycle, data bindings, touch routing inside
 * `NotificationShadeWindowView`, `1:1` finger-tracked blurry dissolve peel physics, continuous-touch
 * display wake keepalive, keyboard unlock animation, and secure camera launch.
 */
@SysUISingleton
class BB10LockscreenViewController
@Inject
constructor(
    @Application private val context: Context,
    @Application private val applicationScope: CoroutineScope,
    @Main private val mainDispatcher: CoroutineDispatcher,
    @Main private val mainHandler: Handler,
    private val bb10UiModeRepository: BB10UiModeRepository,
    private val notifRepository: BB10LockscreenNotificationRepository,
    private val wallpaperController: BB10LockscreenWallpaperController,
    private val mediaController: BB10LockscreenMediaController,
    private val qsDependencies: BB10QuickSettingsDependencies,
    private val notificationShadeWindowController: NotificationShadeWindowController,
    private val statusBarStateController: SysuiStatusBarStateController,
    private val keyguardStateController: KeyguardStateController,
    private val statusBarKeyguardViewManagerLazy: Lazy<StatusBarKeyguardViewManager>,
    private val keyguardViewMediatorLazy: Lazy<KeyguardViewMediator>,
    private val keyguardUnlockAnimationControllerLazy: Lazy<KeyguardUnlockAnimationController>,
    private val cameraLauncherLazy: Lazy<CameraLauncher>,
    private val powerManager: PowerManager,
    private val screenLifecycle: ScreenLifecycle,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
) : CoreStartable {

    private enum class TouchMode {
        NONE,
        CURTAIN,
        CONTAINER,
    }

    private var started = false
    private var containerView: BB10LockscreenContainerView? = null
    private var attachRetryCount = 0

    private var qsExpansionFraction: Float = 0f
    private var currentLiftFraction: Float = 0f
    private var currentFingerXFraction: Float = DEFAULT_FINGER_X_FRACTION
    private var canDismissForCurrentGesture: Boolean = true

    private var activeTouchMode: TouchMode = TouchMode.NONE
    private var directTouchMode: TouchMode = TouchMode.NONE
    private var activeTouchDeviceId: Int = -1
    private var activeTouchDownTimeMs: Long = 0L
    private var isTouchDraggingCurtain: Boolean = false
    private var isCurtainSettling: Boolean = false
    private var isUnlockCompleting: Boolean = false

    private var curtainDownX: Float = 0f
    private var curtainDownY: Float = 0f
    private var curtainDragDenomPx: Float = 0f
    private var activeCurtainPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var activeContainerPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var pendingContainerDownX: Float = 0f
    private var pendingContainerDownY: Float = 0f
    private var containerBlocksCurtainPromotion: Boolean = false
    private var bouncerVerifyAttempt: Int = 0
    private var bouncerShownForCurrentRequest: Boolean = false
    private var lastUserActivityPokeUptimeMs: Long = 0L
    private var pendingSwipeWakeUptimeMs: Long = 0L
    private var swipeWakeAdoptWindowUntilUptimeMs: Long = 0L
    private var pendingSwipeWakeSawInteractive: Boolean = false
    private var pendingSwipeWakeFastCommit: Boolean = false
    private var isPlayingSwipeWakePeekHint: Boolean = false
    private var isCurrentCurtainFromSwipeWake: Boolean = false
    private var swipeWakePeakLiftFraction: Float = 0f
    private var lastCurtainRawLiftFraction: Float = 0f
    private var swipeWakePeekCheckScheduled: Boolean = false
    private var lastScreenTurnedOnUptimeMs: Long = 0L
    private var velocityTracker: VelocityTracker? = null
    private var curtainAnimator: ValueAnimator? = null

    private val touchSlopPx: Float by lazy {
        ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    }

    private val minFlingVelocityPxPerSec: Float by lazy {
        ViewConfiguration.get(context).scaledMinimumFlingVelocity * 2.5f
    }

    private val bouncerRetryRunnable: Runnable =
        object : Runnable {
            override fun run() {
                if (
                    !bb10UiModeRepository.isEnabledNow ||
                        !powerManager.isInteractive ||
                        statusBarStateController.isDozing ||
                        !keyguardStateController.isShowing ||
                        keyguardStateController.isOccluded ||
                        keyguardStateController.isKeyguardGoingAway ||
                        keyguardStateController.isKeyguardFadingAway ||
                        canDismissWithoutBouncerNow()
                ) {
                    bouncerVerifyAttempt = 0
                    return
                }
                val sbkvm = statusBarKeyguardViewManagerLazy.get()
                if (sbkvm.primaryBouncerIsOrWillBeShowing() || sbkvm.bouncerIsAnimatingAway()) {
                    bouncerShownForCurrentRequest = true
                    bouncerVerifyAttempt = 0
                    updateLockscreenVisibilityAndState()
                    return
                }
                if (bouncerShownForCurrentRequest) {
                    bouncerVerifyAttempt = 0
                    return
                }
                notificationShadeWindowController.windowRootView?.requestLayout()
                notificationShadeWindowController.windowRootView?.postInvalidateOnAnimation()
                runCatching {
                    sbkvm.showPrimaryBouncer(true, "BB10 curtain swipe retry")
                }
                updateLockscreenVisibilityAndState()
                if (bouncerVerifyAttempt < MAX_BOUNCER_VERIFY_ATTEMPTS) {
                    bouncerVerifyAttempt++
                    mainHandler.postDelayed(this, BOUNCER_SHOW_RETRY_INTERVAL_MS)
                }
            }
        }

    private val unlockFallbackRunnable = Runnable {
        if (
            !bb10UiModeRepository.isEnabledNow ||
                !powerManager.isInteractive ||
                statusBarStateController.isDozing ||
                !keyguardStateController.isShowing ||
                keyguardStateController.isOccluded ||
                !canDismissWithoutBouncerNow() ||
                keyguardUnlockAnimationControllerLazy.get().isPlayingCannedUnlockAnimation()
        ) {
            return@Runnable
        }
        val mediator = keyguardViewMediatorLazy.get()
        if (mediator.isAnimatingBetweenKeyguardAndSurfaceBehind) {
            runCatching {
                mediator.exitKeyguardAndFinishSurfaceBehindRemoteAnimation(false)
            }
            return@Runnable
        }
        runCatching {
            statusBarKeyguardViewManagerLazy.get().notifyKeyguardAuthenticated(false)
        }
    }

    private val clearUnlockCompletingRunnable = Runnable {
        if (isUnlockCompleting) {
            isUnlockCompleting = false
            updateLockscreenVisibilityAndState()
        }
    }

    private val clearPendingSwipeWakeRunnable = Runnable {
        clearPendingSwipeWake()
    }

    private val clearReSleepDimSafetyRunnable = Runnable {
        if (powerManager.isInteractive) {
            clearSwipeWakeDim()
        }
    }

    private val swipeWakePeekHintRunnable = Runnable {
        swipeWakePeekCheckScheduled = false
        if (!isPendingSwipeWakeActiveNow()) {
            return@Runnable
        }
        if (
            isTouchDraggingCurtain ||
                activeTouchMode != TouchMode.NONE ||
                directTouchMode != TouchMode.NONE
        ) {
            clearPendingSwipeWake()
            return@Runnable
        }
        if (
            !bb10UiModeRepository.isEnabledNow ||
                !powerManager.isInteractive ||
                statusBarStateController.isDozing ||
                !isLockscreenActiveNow
        ) {
            return@Runnable
        }
        Log.i(TAG, "Swipe wake finger already lifted -> playing BB10 curtain peek hint bounce")
        clearPendingSwipeWake(clearAdoptWindow = true)
        animatePeekHintFromSwipeWake()
    }

    private val attachRetryRunnable =
        object : Runnable {
            override fun run() {
                if (containerView == null && attachRetryCount < MAX_ATTACH_RETRIES) {
                    attachRetryCount++
                    tryBindContainerView()
                    if (containerView == null) {
                        mainHandler.postDelayed(this, ATTACH_RETRY_DELAY_MS)
                    }
                }
            }
        }

    /** Held strongly because [StatusBarWindowCallback] is `@WeaklyReferencedCallback`. */
    private val statusBarWindowCallback =
        StatusBarWindowCallback { keyguardShowing, keyguardOccluded, _, bouncerShowing, isDozing, _, _, _ ->
            tryBindContainerView()
            if (bouncerShowing) {
                bouncerShownForCurrentRequest = true
                clearPendingSwipeWake()
            }
            if (!keyguardShowing || keyguardOccluded || bouncerShowing || isDozing) {
                isTouchDraggingCurtain = false
                isCurrentCurtainFromSwipeWake = false
                swipeWakePeakLiftFraction = 0f
                lastCurtainRawLiftFraction = 0f
                clearSwipeWakeDim()
                activeTouchMode = TouchMode.NONE
                directTouchMode = TouchMode.NONE
                activeTouchDeviceId = -1
                activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                if (!isUnlockCompleting) {
                    cancelCurtainAnimatorAndReset(notifyDismissZero = false)
                }
                containerView?.collapsePreviewImmediate()
            }
            updateLockscreenVisibilityAndState()
            tryConsumePendingSwipeWake()
        }

    private val statusBarStateListener =
        object : StatusBarStateController.StateListener {
            override fun onStateChanged(newState: Int) {
                updateLockscreenVisibilityAndState()
            }

            override fun onDozingChanged(isDozing: Boolean) {
                if (isDozing) {
                    if (pendingSwipeWakeSawInteractive) {
                        clearPendingSwipeWake()
                    }
                    mainHandler.removeCallbacks(unlockFallbackRunnable)
                    mainHandler.removeCallbacks(clearUnlockCompletingRunnable)
                    mainHandler.removeCallbacks(bouncerRetryRunnable)
                    bouncerVerifyAttempt = 0
                    bouncerShownForCurrentRequest = false
                    isUnlockCompleting = false
                    qsExpansionFraction = 0f
                    containerView?.setQsExpansionFraction(0f)
                    cancelCurtainGestureAndReset()
                    containerView?.resetTransientInteractions()
                    updateLockscreenVisibilityAndState()
                } else {
                    updateLockscreenVisibilityAndState()
                    tryConsumePendingSwipeWake()
                }
            }
        }

    private val keyguardStateCallback =
        object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() {
                if (!keyguardStateController.isShowing) {
                    clearPendingSwipeWake()
                    mainHandler.removeCallbacks(unlockFallbackRunnable)
                    mainHandler.removeCallbacks(clearUnlockCompletingRunnable)
                    mainHandler.removeCallbacks(bouncerRetryRunnable)
                    bouncerVerifyAttempt = 0
                    bouncerShownForCurrentRequest = false
                    isUnlockCompleting = false
                    isTouchDraggingCurtain = false
                    isCurrentCurtainFromSwipeWake = false
                    swipeWakePeakLiftFraction = 0f
                    lastCurtainRawLiftFraction = 0f
                    clearSwipeWakeDim()
                    activeTouchMode = TouchMode.NONE
                    directTouchMode = TouchMode.NONE
                    activeTouchDeviceId = -1
                    activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                    recycleVelocityTracker()
                    cancelCurtainAnimatorAndReset(notifyDismissZero = false)
                    containerView?.resetTransientInteractions()
                } else if (!isCurtainTrackingTouchNow) {
                    qsExpansionFraction = 0f
                    containerView?.setQsExpansionFraction(0f)
                }
                updateLockscreenVisibilityAndState()
                tryConsumePendingSwipeWake()
            }

            override fun onUnlockedChanged() {
                updateLockscreenVisibilityAndState()
                tryConsumePendingSwipeWake()
            }

            override fun onPrimaryBouncerShowingChanged() {
                if (isBouncerShowingNow()) {
                    bouncerShownForCurrentRequest = true
                    clearPendingSwipeWake()
                    isTouchDraggingCurtain = false
                    isCurrentCurtainFromSwipeWake = false
                    swipeWakePeakLiftFraction = 0f
                    lastCurtainRawLiftFraction = 0f
                    clearSwipeWakeDim()
                    activeTouchMode = TouchMode.NONE
                    directTouchMode = TouchMode.NONE
                    activeTouchDeviceId = -1
                    activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                    cancelCurtainAnimatorAndReset(notifyDismissZero = false)
                    containerView?.collapsePreviewImmediate()
                } else if (bouncerShownForCurrentRequest) {
                    mainHandler.removeCallbacks(bouncerRetryRunnable)
                    bouncerVerifyAttempt = 0
                }
                updateLockscreenVisibilityAndState()
            }

            override fun onKeyguardGoingAwayChanged() {
                updateLockscreenVisibilityAndState()
            }
        }

    private val screenObserver =
        object : ScreenLifecycle.Observer {
            override fun onScreenTurnedOn() {
                clearSwipeWakeDim()
                lastScreenTurnedOnUptimeMs = SystemClock.uptimeMillis()
                if (pendingSwipeWakeUptimeMs > 0L || swipeWakeAdoptWindowUntilUptimeMs > 0L) {
                    pendingSwipeWakeSawInteractive = true
                }
                tryConsumePendingSwipeWake()
            }

            override fun onScreenTurningOff() {
                if (pendingSwipeWakeSawInteractive) {
                    clearPendingSwipeWake()
                }
            }

            override fun onScreenTurnedOff() {
                clearSwipeWakeDim()
                if (pendingSwipeWakeSawInteractive) {
                    clearPendingSwipeWake()
                }
            }
        }

    private val wakefulnessObserver =
        object : WakefulnessLifecycle.Observer {
            override fun onStartedWakingUp() {
                clearSwipeWakeDim()
            }

            override fun onFinishedWakingUp() {
                clearSwipeWakeDim()
                if (pendingSwipeWakeUptimeMs > 0L || swipeWakeAdoptWindowUntilUptimeMs > 0L) {
                    pendingSwipeWakeSawInteractive = true
                }
                tryConsumePendingSwipeWake()
            }

            override fun onStartedGoingToSleep() {
                if (pendingSwipeWakeSawInteractive) {
                    clearPendingSwipeWake()
                }
            }

            override fun onFinishedGoingToSleep() {
                clearSwipeWakeDim()
                if (pendingSwipeWakeSawInteractive) {
                    clearPendingSwipeWake()
                }
            }
        }

    private val uiModeListener =
        BB10UiModeRepository.Listener { enabled ->
            if (enabled) {
                ensureBackendsStarted()
                tryBindContainerView()
            } else {
                clearPendingSwipeWake()
                mainHandler.removeCallbacks(unlockFallbackRunnable)
                mainHandler.removeCallbacks(clearUnlockCompletingRunnable)
                mainHandler.removeCallbacks(bouncerRetryRunnable)
                isUnlockCompleting = false
                cancelCurtainGestureAndReset()
                containerView?.resetTransientInteractions()
            }
            updateLockscreenVisibilityAndState()
        }

    init {
        instance = this
    }

    /**
     * True when BB10 UI Mode is enabled and the BB10 Lockscreen should be active on screen
     * (`KEYGUARD` or `SHADE_LOCKED`, keyguard showing, not dozing, bouncer not showing, and not
     * occluded by a `showWhenLocked` activity).
     */
    val isLockscreenActiveNow: Boolean
        get() {
            if (!bb10UiModeRepository.isEnabledNow) return false
            if (!keyguardStateController.isShowing || keyguardStateController.isOccluded) {
                return false
            }
            if (statusBarStateController.isDozing) return false
            val barState = statusBarStateController.state
            if (barState != StatusBarState.KEYGUARD && barState != StatusBarState.SHADE_LOCKED) {
                return false
            }
            if (isBouncerShowingNow()) return false
            return true
        }

    /**
     * True while the user is actively dragging the bottom-edge BB10 curtain veil or while its
     * release settle animation (`0f` or `1f`) is in flight.
     */
    val isCurtainTrackingTouchNow: Boolean
        get() = isTouchDraggingCurtain || isCurtainSettling

    override fun start() {
        mainHandler.post {
            if (started) return@post
            started = true

            bb10UiModeRepository.addListener(uiModeListener)
            statusBarStateController.addCallback(statusBarStateListener)
            keyguardStateController.addCallback(keyguardStateCallback)
            notificationShadeWindowController.registerCallback(statusBarWindowCallback)
            screenLifecycle.addObserver(screenObserver)
            wakefulnessLifecycle.addObserver(wakefulnessObserver)

            if (bb10UiModeRepository.isEnabledNow) {
                ensureBackendsStarted()
            }

            tryBindContainerView()
            if (containerView == null) {
                mainHandler.postDelayed(attachRetryRunnable, ATTACH_RETRY_DELAY_MS)
            }

            applicationScope.launch(mainDispatcher) {
                notifRepository.state.collect { state ->
                    containerView?.setNotifState(state)
                }
            }

            applicationScope.launch(mainDispatcher) {
                combine(
                    wallpaperController.wallpaperBitmap,
                    wallpaperController.useFallbackCurtain,
                ) { bmp, fallback ->
                    bmp to fallback
                }.collect { (bmp, fallback) ->
                    containerView?.setWallpaperState(bmp, fallback)
                }
            }

            applicationScope.launch(mainDispatcher) {
                mediaController.state.collect { state ->
                    containerView?.setMediaState(state)
                }
            }

            updateLockscreenVisibilityAndState()
        }
    }

    internal fun onContainerViewAttached(view: BB10LockscreenContainerView) {
        if (containerView !== view) {
            bindContainerInstance(view)
        }
        updateLockscreenVisibilityAndState()
        tryConsumePendingSwipeWake()
    }

    fun isPendingSwipeWakeActiveNow(): Boolean {
        val reqTime = pendingSwipeWakeUptimeMs
        return reqTime > 0L && (SystemClock.uptimeMillis() - reqTime) <= SWIPE_WAKE_PENDING_TTL_MS
    }

    fun isSwipeWakeTouchAdoptableNow(): Boolean {
        if (isPendingSwipeWakeActiveNow()) {
            return true
        }
        val until = swipeWakeAdoptWindowUntilUptimeMs
        return until > 0L && SystemClock.uptimeMillis() <= until
    }

    /**
     * Invoked by `CentralSurfacesCommandQueueCallbacks` when `PhoneWindowManager` intercepts a
     * valid screen-off bottom-edge swipe-up (`KEY_BB10_SWIPE_WAKE` / scancode `297`) before
     * requesting `wakeUpWithProximityCheck`.
     */
    fun onScreenOffSwipeWakeRequested() {
        if (Looper.myLooper() == mainHandler.looper) {
            handleScreenOffSwipeWakeRequestedOnMain()
        } else {
            mainHandler.post { handleScreenOffSwipeWakeRequestedOnMain() }
        }
    }

    /**
     * Invoked by `CentralSurfacesCommandQueueCallbacks` when `PhoneWindowManager` validates a
     * genuine hardware `KEY_BB10_SWIPE_COMMIT` (scancode `298`) from an early-lift screen-off
     * fast swipe. Strictly honors `canDismissWithoutBouncerNow()` so secured devices always open
     * the Primary Bouncer (never bypassing lockscreen authentication).
     */
    fun onScreenOffSwipeFastCommitRequested() {
        if (Looper.myLooper() == mainHandler.looper) {
            handleScreenOffSwipeFastCommitRequestedOnMain()
        } else {
            mainHandler.post { handleScreenOffSwipeFastCommitRequestedOnMain() }
        }
    }

    private fun handleScreenOffSwipeWakeRequestedOnMain() {
        if (!bb10UiModeRepository.isEnabledNow) {
            Log.i(TAG, "Ignoring screen-off swipe wake: BB10 UI mode disabled")
            return
        }
        val now = SystemClock.uptimeMillis()
        pendingSwipeWakeUptimeMs = now
        swipeWakeAdoptWindowUntilUptimeMs = now + SWIPE_WAKE_ADOPT_WINDOW_MS
        pendingSwipeWakeSawInteractive = powerManager.isInteractive
        pendingSwipeWakeFastCommit = false
        swipeWakePeekCheckScheduled = false
        mainHandler.removeCallbacks(swipeWakePeekHintRunnable)
        Log.i(
            TAG,
            "Screen-off swipe wake requested (interactive=$pendingSwipeWakeSawInteractive)",
        )
        mainHandler.removeCallbacks(clearPendingSwipeWakeRunnable)
        mainHandler.postDelayed(clearPendingSwipeWakeRunnable, SWIPE_WAKE_PENDING_TTL_MS)
        tryConsumePendingSwipeWake()
    }

    private fun handleScreenOffSwipeFastCommitRequestedOnMain() {
        if (!bb10UiModeRepository.isEnabledNow || !powerManager.isInteractive) {
            return
        }
        if (
            !keyguardStateController.isShowing ||
                keyguardStateController.isOccluded ||
                isBouncerShowingNow()
        ) {
            return
        }
        if (
            isTouchDraggingCurtain ||
                isUnlockCompleting ||
                (isCurtainSettling && !isPlayingSwipeWakePeekHint)
        ) {
            return
        }
        val now = SystemClock.uptimeMillis()
        if (pendingSwipeWakeUptimeMs <= 0L) {
            pendingSwipeWakeUptimeMs = now
            pendingSwipeWakeSawInteractive = true
            mainHandler.removeCallbacks(clearPendingSwipeWakeRunnable)
            mainHandler.postDelayed(clearPendingSwipeWakeRunnable, SWIPE_WAKE_PENDING_TTL_MS)
        }
        pendingSwipeWakeFastCommit = true
        swipeWakePeekCheckScheduled = false
        mainHandler.removeCallbacks(swipeWakePeekHintRunnable)
        Log.i(
            TAG,
            "Screen-off swipe fast-commit requested (canDismiss=${canDismissWithoutBouncerNow()}, peekHint=$isPlayingSwipeWakePeekHint)",
        )
        tryConsumePendingSwipeWake()
    }

    private fun clearPendingSwipeWake(clearAdoptWindow: Boolean = true) {
        pendingSwipeWakeUptimeMs = 0L
        pendingSwipeWakeFastCommit = false
        if (clearAdoptWindow) {
            swipeWakeAdoptWindowUntilUptimeMs = 0L
            pendingSwipeWakeSawInteractive = false
            mainHandler.removeCallbacks(clearPendingSwipeWakeRunnable)
        }
        swipeWakePeekCheckScheduled = false
        mainHandler.removeCallbacks(swipeWakePeekHintRunnable)
    }

    private fun clearSwipeWakeDim() {
        mainHandler.removeCallbacks(clearReSleepDimSafetyRunnable)
        containerView?.setSwipeWakeDimFraction(0f)
    }

    private fun isPanelReadyForSwipeWakePeel(): Boolean {
        return wakefulnessLifecycle.wakefulness == WakefulnessLifecycle.WAKEFULNESS_AWAKE &&
            screenLifecycle.screenState == ScreenLifecycle.SCREEN_ON
    }

    private fun tryConsumePendingSwipeWake() {
        if (pendingSwipeWakeUptimeMs <= 0L) return
        if (!isPendingSwipeWakeActiveNow()) {
            clearPendingSwipeWake()
            return
        }
        if (!bb10UiModeRepository.isEnabledNow) {
            clearPendingSwipeWake()
            return
        }
        if (!powerManager.isInteractive) {
            if (pendingSwipeWakeSawInteractive) {
                clearPendingSwipeWake()
            }
            return
        }
        pendingSwipeWakeSawInteractive = true

        if (
            wakefulnessLifecycle.wakefulness == WakefulnessLifecycle.WAKEFULNESS_AWAKE &&
                wakefulnessLifecycle.lastWakeReason != PowerManager.WAKE_REASON_GESTURE
        ) {
            clearPendingSwipeWake()
            return
        }

        if (statusBarStateController.isDozing) {
            return
        }

        if (!keyguardStateController.isShowing || keyguardStateController.isOccluded) {
            clearPendingSwipeWake()
            return
        }

        if (!isLockscreenActiveNow || !isPanelReadyForSwipeWakePeel()) {
            return
        }

        if (isTouchDraggingCurtain) {
            clearPendingSwipeWake()
            return
        }

        if (pendingSwipeWakeFastCommit) {
            clearPendingSwipeWake()
            executeSwipeWakeFastCommit()
            return
        }

        if (!swipeWakePeekCheckScheduled) {
            swipeWakePeekCheckScheduled = true
            mainHandler.removeCallbacks(swipeWakePeekHintRunnable)
            mainHandler.postDelayed(
                swipeWakePeekHintRunnable,
                SWIPE_WAKE_TOUCH_HANDOFF_GRACE_MS,
            )
        }
    }

    private fun executeSwipeWakeFastCommit(): Boolean {
        if (
            !bb10UiModeRepository.isEnabledNow ||
                !powerManager.isInteractive ||
                statusBarStateController.isDozing ||
                !isLockscreenActiveNow ||
                isTouchDraggingCurtain ||
                isUnlockCompleting
        ) {
            return false
        }
        if (isCurtainSettling && !isPlayingSwipeWakePeekHint) {
            return false
        }
        pokeUserActivity(force = true)
        tryBindContainerView()
        containerView?.collapsePreviewImmediate()

        val startLift =
            if (isPlayingSwipeWakePeekHint) max(currentLiftFraction, 0.04f) else 0.04f
        curtainAnimator?.cancel()
        isPlayingSwipeWakePeekHint = false
        clearSwipeWakeDim()

        val canDismiss = canDismissWithoutBouncerNow()
        canDismissForCurrentGesture = canDismiss

        val now = SystemClock.uptimeMillis()
        val sinceScreenOnMs =
            if (lastScreenTurnedOnUptimeMs > 0L) {
                (now - lastScreenTurnedOnUptimeMs).coerceAtLeast(0L)
            } else {
                SWIPE_WAKE_FAST_COMMIT_SYNC_DELAY_MS
            }
        val syncDelayMs =
            (SWIPE_WAKE_FAST_COMMIT_SYNC_DELAY_MS - sinceScreenOnMs).coerceIn(
                0L,
                SWIPE_WAKE_FAST_COMMIT_SYNC_DELAY_MS,
            )

        if (canDismiss) {
            Log.i(
                TAG,
                "Executing BB10 swipe-wake fast-commit unlock (startLift=$startLift, delay=$syncDelayMs)",
            )
            applyCurtainLift(startLift, DEFAULT_FINGER_X_FRACTION, canDismiss = true)
            updateLockscreenVisibilityAndState()
            animateUnsecuredCurtainCommit(
                fromLift = startLift,
                fromFingerX = DEFAULT_FINGER_X_FRACTION,
                startDelayMs = syncDelayMs,
            )
        } else {
            Log.i(
                TAG,
                "Executing BB10 swipe-wake fast-commit to Primary Bouncer (startLift=$startLift)",
            )
            commitSecureCurtainToBouncer(
                fromLift = max(startLift, 0.08f),
                fromFingerX = DEFAULT_FINGER_X_FRACTION,
            )
        }
        return true
    }

    /**
     * Plays a crisp BB10 Curtain Peek Hint Bounce (`0f -> 0.18f -> 0f` over `340ms`) and settles
     * cleanly onto the resting BB10 Lockscreen when the user performed a quick screen-off flick and
     * lifted their finger before `synaptics_rmi4_resume()` completed.
     */
    private fun animatePeekHintFromSwipeWake(): Boolean {
        if (
            !bb10UiModeRepository.isEnabledNow ||
                !powerManager.isInteractive ||
                statusBarStateController.isDozing ||
                !isLockscreenActiveNow
        ) {
            return false
        }
        if (isTouchDraggingCurtain || isCurtainSettling || isUnlockCompleting) {
            return true
        }
        pokeUserActivity(force = true)
        tryBindContainerView()
        containerView?.collapsePreviewImmediate()

        curtainAnimator?.cancel()
        isTouchDraggingCurtain = false
        isCurrentCurtainFromSwipeWake = false
        isCurtainSettling = true
        isPlayingSwipeWakePeekHint = true
        val canDismiss = canDismissWithoutBouncerNow()
        canDismissForCurrentGesture = canDismiss

        applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismiss)
        updateLockscreenVisibilityAndState()

        val now = SystemClock.uptimeMillis()
        val sinceScreenOnMs =
            if (lastScreenTurnedOnUptimeMs > 0L) {
                (now - lastScreenTurnedOnUptimeMs).coerceAtLeast(0L)
            } else {
                SWIPE_WAKE_BACKLIGHT_SYNC_DELAY_MS
            }
        val syncDelayMs =
            (SWIPE_WAKE_BACKLIGHT_SYNC_DELAY_MS - sinceScreenOnMs).coerceIn(
                0L,
                SWIPE_WAKE_BACKLIGHT_SYNC_DELAY_MS,
            )

        val anim =
            ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = syncDelayMs
                duration = SWIPE_WAKE_PEEK_HINT_DURATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    val f =
                        (sin(Math.PI * t).toFloat() * SWIPE_WAKE_PEEK_HINT_MAX_FRACTION).coerceIn(
                            0f,
                            SWIPE_WAKE_PEEK_HINT_MAX_FRACTION,
                        )
                    applyCurtainLift(f, DEFAULT_FINGER_X_FRACTION, canDismiss)
                    if (canDismiss) {
                        keyguardStateController.notifyKeyguardDismissAmountChanged(f, t < 0.5f)
                    }
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (curtainAnimator === animation) {
                                curtainAnimator = null
                            }
                            isPlayingSwipeWakePeekHint = false
                            if (!cancelled) {
                                val canDismissEnd = canDismissWithoutBouncerNow()
                                applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismissEnd)
                                if (canDismiss || canDismissEnd) {
                                    keyguardStateController.notifyKeyguardDismissAmountChanged(
                                        0f,
                                        false,
                                    )
                                }
                            }
                            isCurtainSettling = false
                        }
                    }
                )
            }
        curtainAnimator = anim
        anim.start()
        return true
    }

    fun onQsExpansionChanged(qsExpansionFraction: Float) {
        val clamped =
            if (qsExpansionFraction.isFinite()) qsExpansionFraction.coerceIn(0f, 1f) else 0f
        this.qsExpansionFraction = clamped
        tryBindContainerView()
        containerView?.setQsExpansionFraction(clamped)
    }

    /**
     * Smoothly peels the centered BB10 lockscreen curtain (`0f -> 1f` over `250ms`) when
     * the user presses `Space` or `Enter` on P26's physical keyboard while unlocked/trusted.
     */
    fun animateUnlockFromKeyboard(): Boolean {
        if (!isLockscreenActiveNow || !canDismissWithoutBouncerNow()) {
            return false
        }
        clearPendingSwipeWake()
        if (isCurtainSettling || isUnlockCompleting) {
            return true
        }
        pokeUserActivity(force = true)
        tryBindContainerView()
        containerView?.collapsePreviewImmediate()

        curtainAnimator?.cancel()
        isTouchDraggingCurtain = false
        isCurtainSettling = true
        canDismissForCurrentGesture = true

        val startLift = max(currentLiftFraction, 0.03f)
        applyCurtainLift(startLift, DEFAULT_FINGER_X_FRACTION, canDismiss = true)
        keyguardStateController.notifyKeyguardDismissAmountChanged(startLift, true)

        curtainAnimator =
            ValueAnimator.ofFloat(startLift, 1.0f).apply {
                duration = KEYBOARD_UNLOCK_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    applyCurtainLift(f, DEFAULT_FINGER_X_FRACTION, canDismiss = true)
                    keyguardStateController.notifyKeyguardDismissAmountChanged(
                        f.coerceAtMost(0.97f),
                        true,
                    )
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (curtainAnimator === animation) {
                                curtainAnimator = null
                            }
                            isCurtainSettling = false
                            if (!cancelled) {
                                completeUnsecuredUnlock()
                            }
                        }
                    }
                )
                start()
            }
        return true
    }

    /**
     * Called at the start of `NotificationShadeWindowViewController.handleDispatchTouchEvent` on
     * any non-`touch_kbd` `ACTION_DOWN` so any orphaned touch state from a previously swallowed
     * `ACTION_UP` / `ACTION_CANCEL` (e.g. activity launch or canned fingerprint animation) is
     * cleared before top-strip QS interception checks [isCurtainTrackingTouchNow].
     */
    fun onShadeWindowTouchDown(ev: MotionEvent) {
        if (isTouchKeyboardEvent(ev)) return
        if (isForeignDeviceDuringActiveGesture(ev, activeTouchMode)) return
        clearSwipeWakeDim()
        activeTouchMode = TouchMode.NONE
        directTouchMode = TouchMode.NONE
        activeTouchDeviceId = -1
        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
        if (isTouchDraggingCurtain) {
            isTouchDraggingCurtain = false
            isCurrentCurtainFromSwipeWake = false
            swipeWakePeakLiftFraction = 0f
            lastCurtainRawLiftFraction = 0f
            recycleVelocityTracker()
            cancelCurtainAnimatorAndReset(notifyDismissZero = canDismissForCurrentGesture)
        }
    }

    private fun isTouchKeyboardEvent(ev: MotionEvent): Boolean {
        return ev.device?.name == TOUCH_KEYBOARD_DEVICE_NAME
    }

    private fun isForeignDeviceDuringActiveGesture(
        ev: MotionEvent,
        currentMode: TouchMode,
    ): Boolean {
        if (currentMode == TouchMode.NONE || activeTouchDeviceId == -1) {
            return false
        }
        if (ev.deviceId == activeTouchDeviceId) {
            return false
        }
        if (ev.actionMasked != MotionEvent.ACTION_DOWN) {
            return true
        }
        return abs(ev.downTime - activeTouchDownTimeMs) < STALE_TOUCH_DEVICE_LOCK_MS
    }

    fun shouldInterceptShadeWindowTouch(ev: MotionEvent): Boolean {
        if (isTouchKeyboardEvent(ev)) {
            return false
        }
        tryBindContainerView()
        if (isForeignDeviceDuringActiveGesture(ev, activeTouchMode)) {
            return true
        }
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            activeTouchMode = TouchMode.NONE
        } else if (activeTouchMode != TouchMode.NONE) {
            return true
        }
        val swipeWakeAdoptable = isSwipeWakeTouchAdoptableNow()
        if (
            action != MotionEvent.ACTION_DOWN &&
                !(action == MotionEvent.ACTION_MOVE && swipeWakeAdoptable)
        ) {
            return false
        }
        if (!isLockscreenActiveNow || isUnlockCompleting) {
            return false
        }
        if (qsExpansionFraction > 0.01f) {
            return false
        }
        // Always leave top status bar strip unintercepted so QuickSettingsController can pull
        // down BB10 QS and swipe-wake adoption can never hijack top-edge touches.
        if (ev.y <= getTopQsStripHeightPx()) {
            return false
        }
        return containerView != null
    }

    fun handleShadeWindowTouch(ev: MotionEvent): Boolean {
        if (isTouchKeyboardEvent(ev)) {
            return false
        }
        tryBindContainerView()
        val view = containerView ?: return false
        if (isForeignDeviceDuringActiveGesture(ev, activeTouchMode)) {
            return true
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                recycleVelocityTracker()
                val swipeWakeAdoptable = isSwipeWakeTouchAdoptableNow()
                if (
                    !isLockscreenActiveNow ||
                        isUnlockCompleting ||
                        qsExpansionFraction > 0.01f ||
                        ev.y <= getTopQsStripHeightPx()
                ) {
                    activeTouchMode = TouchMode.NONE
                    activeTouchDeviceId = -1
                    return false
                }

                activeTouchDeviceId = ev.deviceId
                activeTouchDownTimeMs = ev.downTime

                if (swipeWakeAdoptable) {
                    activeTouchMode = TouchMode.CURTAIN
                    isCurrentCurtainFromSwipeWake = true
                    startCurtainTouch(
                        ev,
                        pointerId = ev.getPointerId(0),
                        anchorX = ev.x,
                        anchorY = getContainerHeightPx().toFloat(),
                        preserveVelocityTracker = false,
                        fromSwipeWake = true,
                    )
                    updateCurtainProgressFromEvent(ev, isRelease = false)
                    Log.i(
                        TAG,
                        "Adopted screen-off swipe into live BB10 curtain peek (y=${ev.y}, lift=$currentLiftFraction)",
                    )
                    return true
                }

                if (isInBottomCurtainZone(view, ev.x, ev.y)) {
                    activeTouchMode = TouchMode.CURTAIN
                    startCurtainTouch(
                        ev,
                        pointerId = ev.getPointerId(0),
                        anchorX = ev.x,
                        anchorY = ev.y,
                        preserveVelocityTracker = false,
                    )
                    return true
                }

                velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                activeContainerPointerId = ev.getPointerId(0)
                pendingContainerDownX = ev.x
                pendingContainerDownY = ev.y
                containerBlocksCurtainPromotion = view.shouldBlockCurtainPromotionAt(ev.x, ev.y)
                activeTouchMode = TouchMode.CONTAINER
                view.dispatchTouchFromShadeWindow(ev)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                return when (activeTouchMode) {
                    TouchMode.CURTAIN -> {
                        velocityTracker?.addMovement(ev)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        onContainerPointerDown(view, ev)
                        view.dispatchTouchFromShadeWindow(ev)
                        true
                    }
                    TouchMode.NONE -> false
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                return when (activeTouchMode) {
                    TouchMode.CURTAIN -> {
                        velocityTracker?.addMovement(ev)
                        onCurtainPointerUp(ev)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        onContainerPointerUp(view, ev)
                        view.dispatchTouchFromShadeWindow(ev)
                        true
                    }
                    TouchMode.NONE -> false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                return when (activeTouchMode) {
                    TouchMode.CURTAIN -> {
                        onCurtainTouchMove(ev, addMovement = true)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        val promotedPointerId = findPromotingPointerId(ev)
                        if (promotedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            cancelDispatchedContainerTouch(view, ev)
                            activeTouchMode = TouchMode.CURTAIN
                            startCurtainTouch(
                                ev,
                                pointerId = promotedPointerId,
                                anchorX = pendingContainerDownX,
                                anchorY = pendingContainerDownY,
                                preserveVelocityTracker = true,
                            )
                            onCurtainTouchMove(ev, addMovement = false)
                            true
                        } else {
                            view.dispatchTouchFromShadeWindow(ev)
                            true
                        }
                    }
                    TouchMode.NONE -> {
                        if (
                            isSwipeWakeTouchAdoptableNow() &&
                                isLockscreenActiveNow &&
                                !isUnlockCompleting &&
                                qsExpansionFraction <= 0.01f
                        ) {
                            activeTouchDeviceId = ev.deviceId
                            activeTouchDownTimeMs = ev.downTime
                            activeTouchMode = TouchMode.CURTAIN
                            isCurrentCurtainFromSwipeWake = true
                            startCurtainTouch(
                                ev,
                                pointerId = ev.getPointerId(0),
                                anchorX = ev.x,
                                anchorY = getContainerHeightPx().toFloat(),
                                preserveVelocityTracker = false,
                                fromSwipeWake = true,
                            )
                            updateCurtainProgressFromEvent(ev, isRelease = false)
                            Log.i(
                                TAG,
                                "Adopted screen-off swipe into live BB10 curtain peek (y=${ev.y}, lift=$currentLiftFraction)",
                            )
                            true
                        } else {
                            false
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                val mode = activeTouchMode
                activeTouchMode = TouchMode.NONE
                activeTouchDeviceId = -1
                return when (mode) {
                    TouchMode.CURTAIN -> {
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        onCurtainTouchUp(ev, addMovement = true)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        val promotedPointerId = findPromotingPointerId(ev)
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        if (promotedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            cancelDispatchedContainerTouch(view, ev)
                            startCurtainTouch(
                                ev,
                                pointerId = promotedPointerId,
                                anchorX = pendingContainerDownX,
                                anchorY = pendingContainerDownY,
                                preserveVelocityTracker = true,
                            )
                            onCurtainTouchUp(ev, addMovement = false)
                            true
                        } else {
                            recycleVelocityTracker()
                            view.dispatchTouchFromShadeWindow(ev)
                            true
                        }
                    }
                    TouchMode.NONE -> {
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        false
                    }
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                val mode = activeTouchMode
                activeTouchMode = TouchMode.NONE
                activeTouchDeviceId = -1
                activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                return when (mode) {
                    TouchMode.CURTAIN -> {
                        onCurtainTouchCancel()
                        true
                    }
                    TouchMode.CONTAINER -> {
                        recycleVelocityTracker()
                        view.dispatchTouchFromShadeWindow(ev)
                        true
                    }
                    TouchMode.NONE -> false
                }
            }
        }
        return false
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("BB10LockscreenViewController:")
        pw.println("  started=$started")
        pw.println("  containerBound=${containerView != null}")
        pw.println("  containerVisibility=${containerView?.visibility}")
        pw.println("  isLockscreenActiveNow=$isLockscreenActiveNow")
        pw.println("  isCurtainTrackingTouchNow=$isCurtainTrackingTouchNow")
        pw.println("  currentLiftFraction=$currentLiftFraction")
        pw.println("  currentFingerXFraction=$currentFingerXFraction")
        pw.println("  qsExpansionFraction=$qsExpansionFraction")
        pw.println("  pendingSwipeWakeUptimeMs=$pendingSwipeWakeUptimeMs")
        pw.println("  swipeWakeAdoptWindowUntilUptimeMs=$swipeWakeAdoptWindowUntilUptimeMs")
        pw.println("  isPendingSwipeWakeActiveNow=${isPendingSwipeWakeActiveNow()}")
        pw.println("  isSwipeWakeTouchAdoptableNow=${isSwipeWakeTouchAdoptableNow()}")
        pw.println("  isCurrentCurtainFromSwipeWake=$isCurrentCurtainFromSwipeWake")
        pw.println("  pendingSwipeWakeFastCommit=$pendingSwipeWakeFastCommit")
        pw.println("  swipeWakePeakLiftFraction=$swipeWakePeakLiftFraction")
        pw.println("  swipeWakePeekCheckScheduled=$swipeWakePeekCheckScheduled")
    }

    private fun handleDirectContainerTouch(ev: MotionEvent): Boolean {
        if (isTouchKeyboardEvent(ev)) {
            return false
        }
        val view = containerView ?: return false
        if (activeTouchMode != TouchMode.NONE) {
            return false
        }
        if (isForeignDeviceDuringActiveGesture(ev, directTouchMode)) {
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                recycleVelocityTracker()
                val swipeWakeAdoptable = isSwipeWakeTouchAdoptableNow()
                if (
                    !isLockscreenActiveNow ||
                        isUnlockCompleting ||
                        qsExpansionFraction > 0.01f ||
                        ev.y <= getTopQsStripHeightPx()
                ) {
                    directTouchMode = TouchMode.NONE
                    activeTouchDeviceId = -1
                    return false
                }
                activeTouchDeviceId = ev.deviceId
                activeTouchDownTimeMs = ev.downTime
                if (swipeWakeAdoptable) {
                    directTouchMode = TouchMode.CURTAIN
                    isCurrentCurtainFromSwipeWake = true
                    startCurtainTouch(
                        ev,
                        pointerId = ev.getPointerId(0),
                        anchorX = ev.x,
                        anchorY = getContainerHeightPx().toFloat(),
                        preserveVelocityTracker = false,
                        fromSwipeWake = true,
                    )
                    updateCurtainProgressFromEvent(ev, isRelease = false)
                    Log.i(
                        TAG,
                        "Adopted screen-off swipe into live BB10 curtain peek (y=${ev.y}, lift=$currentLiftFraction)",
                    )
                    return true
                }
                if (isInBottomCurtainZone(view, ev.x, ev.y)) {
                    directTouchMode = TouchMode.CURTAIN
                    startCurtainTouch(
                        ev,
                        pointerId = ev.getPointerId(0),
                        anchorX = ev.x,
                        anchorY = ev.y,
                        preserveVelocityTracker = false,
                    )
                    return true
                }
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                activeContainerPointerId = ev.getPointerId(0)
                pendingContainerDownX = ev.x
                pendingContainerDownY = ev.y
                containerBlocksCurtainPromotion = view.shouldBlockCurtainPromotionAt(ev.x, ev.y)
                directTouchMode = TouchMode.CONTAINER
                return view.dispatchTouchFromShadeWindow(ev)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                return when (directTouchMode) {
                    TouchMode.CURTAIN -> {
                        velocityTracker?.addMovement(ev)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        onContainerPointerDown(view, ev)
                        view.dispatchTouchFromShadeWindow(ev)
                    }
                    TouchMode.NONE -> false
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                return when (directTouchMode) {
                    TouchMode.CURTAIN -> {
                        velocityTracker?.addMovement(ev)
                        onCurtainPointerUp(ev)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        onContainerPointerUp(view, ev)
                        view.dispatchTouchFromShadeWindow(ev)
                    }
                    TouchMode.NONE -> false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                return when (directTouchMode) {
                    TouchMode.CURTAIN -> {
                        onCurtainTouchMove(ev, addMovement = true)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        val promotedPointerId = findPromotingPointerId(ev)
                        if (promotedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            cancelDispatchedContainerTouch(view, ev)
                            directTouchMode = TouchMode.CURTAIN
                            startCurtainTouch(
                                ev,
                                pointerId = promotedPointerId,
                                anchorX = pendingContainerDownX,
                                anchorY = pendingContainerDownY,
                                preserveVelocityTracker = true,
                            )
                            onCurtainTouchMove(ev, addMovement = false)
                            true
                        } else {
                            view.dispatchTouchFromShadeWindow(ev)
                        }
                    }
                    TouchMode.NONE -> {
                        if (
                            isSwipeWakeTouchAdoptableNow() &&
                                isLockscreenActiveNow &&
                                !isUnlockCompleting &&
                                qsExpansionFraction <= 0.01f
                        ) {
                            activeTouchDeviceId = ev.deviceId
                            activeTouchDownTimeMs = ev.downTime
                            directTouchMode = TouchMode.CURTAIN
                            isCurrentCurtainFromSwipeWake = true
                            startCurtainTouch(
                                ev,
                                pointerId = ev.getPointerId(0),
                                anchorX = ev.x,
                                anchorY = getContainerHeightPx().toFloat(),
                                preserveVelocityTracker = false,
                                fromSwipeWake = true,
                            )
                            updateCurtainProgressFromEvent(ev, isRelease = false)
                            Log.i(
                                TAG,
                                "Adopted screen-off swipe into live BB10 curtain peek (y=${ev.y}, lift=$currentLiftFraction)",
                            )
                            true
                        } else {
                            false
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val mode = directTouchMode
                directTouchMode = TouchMode.NONE
                activeTouchDeviceId = -1
                return when (mode) {
                    TouchMode.CURTAIN -> {
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        onCurtainTouchUp(ev, addMovement = true)
                        true
                    }
                    TouchMode.CONTAINER -> {
                        velocityTracker?.addMovement(ev)
                        val promotedPointerId = findPromotingPointerId(ev)
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        if (promotedPointerId != MotionEvent.INVALID_POINTER_ID) {
                            cancelDispatchedContainerTouch(view, ev)
                            startCurtainTouch(
                                ev,
                                pointerId = promotedPointerId,
                                anchorX = pendingContainerDownX,
                                anchorY = pendingContainerDownY,
                                preserveVelocityTracker = true,
                            )
                            onCurtainTouchUp(ev, addMovement = false)
                            true
                        } else {
                            recycleVelocityTracker()
                            view.dispatchTouchFromShadeWindow(ev)
                        }
                    }
                    TouchMode.NONE -> {
                        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                        false
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val mode = directTouchMode
                directTouchMode = TouchMode.NONE
                activeTouchDeviceId = -1
                activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
                return when (mode) {
                    TouchMode.CURTAIN -> {
                        onCurtainTouchCancel()
                        true
                    }
                    TouchMode.CONTAINER -> {
                        recycleVelocityTracker()
                        view.dispatchTouchFromShadeWindow(ev)
                    }
                    TouchMode.NONE -> false
                }
            }
        }
        return false
    }

    private fun onContainerPointerDown(
        view: BB10LockscreenContainerView,
        ev: MotionEvent,
    ) {
        if (!containerBlocksCurtainPromotion) return
        val idx = ev.actionIndex
        if (idx < 0 || idx >= ev.pointerCount) return
        val nx = ev.getX(idx)
        val ny = ev.getY(idx)
        if (!view.shouldBlockCurtainPromotionAt(nx, ny) && ny > getTopQsStripHeightPx()) {
            activeContainerPointerId = ev.getPointerId(idx)
            pendingContainerDownX = nx
            pendingContainerDownY = ny
            containerBlocksCurtainPromotion = false
        }
    }

    private fun onContainerPointerUp(
        view: BB10LockscreenContainerView,
        ev: MotionEvent,
    ) {
        val upIdx = ev.actionIndex
        val upId = ev.getPointerId(upIdx)
        if (upId == activeContainerPointerId && ev.pointerCount > 1) {
            val newIdx = if (upIdx == 0) 1 else 0
            activeContainerPointerId = ev.getPointerId(newIdx)
            pendingContainerDownX = ev.getX(newIdx)
            pendingContainerDownY = ev.getY(newIdx)
            containerBlocksCurtainPromotion =
                view.shouldBlockCurtainPromotionAt(pendingContainerDownX, pendingContainerDownY) ||
                    pendingContainerDownY <= getTopQsStripHeightPx()
        }
    }

    private fun findPromotingPointerId(ev: MotionEvent): Int {
        if (containerBlocksCurtainPromotion) return MotionEvent.INVALID_POINTER_ID
        val idx =
            ev.findPointerIndex(activeContainerPointerId).let { found ->
                if (found >= 0 && found < ev.pointerCount) found else 0
            }
        val px = ev.getX(idx)
        val py = ev.getY(idx)
        val dyUp = pendingContainerDownY - py
        val dxAbs = abs(px - pendingContainerDownX)
        return if (dyUp > touchSlopPx && dyUp > dxAbs * PROMOTION_SLOPE_RATIO) {
            ev.getPointerId(idx)
        } else {
            MotionEvent.INVALID_POINTER_ID
        }
    }

    private fun cancelDispatchedContainerTouch(
        view: BB10LockscreenContainerView,
        ev: MotionEvent,
    ) {
        val cancelEv = MotionEvent.obtain(ev)
        cancelEv.action = MotionEvent.ACTION_CANCEL
        try {
            view.dispatchTouchFromShadeWindow(cancelEv)
        } finally {
            cancelEv.recycle()
        }
    }

    private fun startCurtainTouch(
        ev: MotionEvent,
        pointerId: Int,
        anchorX: Float,
        anchorY: Float,
        preserveVelocityTracker: Boolean,
        fromSwipeWake: Boolean = false,
    ) {
        pokeUserActivity(force = true)
        isCurrentCurtainFromSwipeWake = fromSwipeWake
        swipeWakePeakLiftFraction = 0f
        lastCurtainRawLiftFraction = 0f
        clearSwipeWakeDim()
        clearPendingSwipeWake()
        mainHandler.removeCallbacks(bouncerRetryRunnable)
        bouncerVerifyAttempt = 0
        bouncerShownForCurrentRequest = false
        curtainAnimator?.cancel()
        curtainAnimator = null
        isPlayingSwipeWakePeekHint = false
        isCurtainSettling = false
        isTouchDraggingCurtain = true

        val h = getContainerHeightPx().toFloat().coerceAtLeast(1f)
        activeCurtainPointerId = pointerId
        curtainDownX = anchorX
        curtainDownY = anchorY
        curtainDragDenomPx = (anchorY * 0.92f).coerceIn(0.28f * h, 0.88f * h)
        canDismissForCurrentGesture = canDismissWithoutBouncerNow()

        val w = getContainerWidthPx().toFloat()
        val fx =
            if (w > 0f) {
                (anchorX / w).coerceIn(MIN_FINGER_X_FRACTION, MAX_FINGER_X_FRACTION)
            } else {
                DEFAULT_FINGER_X_FRACTION
            }

        containerView?.collapsePreviewImmediate()
        applyCurtainLift(0f, fx, canDismissForCurrentGesture)

        if (!preserveVelocityTracker || velocityTracker == null) {
            recycleVelocityTracker()
            velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
        }
    }

    private fun onCurtainPointerUp(ev: MotionEvent) {
        if (!isTouchDraggingCurtain) return
        val upIdx = ev.actionIndex
        val upId = ev.getPointerId(upIdx)
        if (upId == activeCurtainPointerId && ev.pointerCount > 1) {
            val newIdx = if (upIdx == 0) 1 else 0
            val denom = curtainDragDenomPx.coerceAtLeast(1f)
            curtainDownY = ev.getY(newIdx) + currentLiftFraction * denom
            curtainDownX = ev.getX(newIdx)
            activeCurtainPointerId = ev.getPointerId(newIdx)
        }
    }

    private fun onCurtainTouchMove(ev: MotionEvent, addMovement: Boolean) {
        if (!isTouchDraggingCurtain) {
            return
        }
        pokeUserActivity(force = false)
        if (addMovement) {
            velocityTracker?.addMovement(ev)
        }
        updateCurtainProgressFromEvent(ev, isRelease = false)
    }

    private fun updateCurtainProgressFromEvent(ev: MotionEvent, isRelease: Boolean) {
        val h = getContainerHeightPx().toFloat()
        if (h <= 0f) return
        val w = getContainerWidthPx().toFloat()
        val ptrIdx =
            ev.findPointerIndex(activeCurtainPointerId).let { idx ->
                if (idx >= 0 && idx < ev.pointerCount) idx else 0
            }
        val px = ev.getX(ptrIdx)
        val py = ev.getY(ptrIdx)
        val fx =
            if (w > 0f) {
                (px / w).coerceIn(MIN_FINGER_X_FRACTION, MAX_FINGER_X_FRACTION)
            } else {
                currentFingerXFraction
            }

        val denom =
            if (curtainDragDenomPx > 0f) {
                curtainDragDenomPx
            } else {
                (curtainDownY * 0.92f).coerceIn(0.28f * h, 0.88f * h)
            }
        val rawLift = ((curtainDownY - py) / denom).coerceIn(0f, 1f)
        lastCurtainRawLiftFraction = rawLift
        val preserveUpwardOnRelease =
            isRelease && !(isCurrentCurtainFromSwipeWake && rawLift < currentLiftFraction)
        val lift = if (preserveUpwardOnRelease) max(currentLiftFraction, rawLift) else rawLift

        if (isCurrentCurtainFromSwipeWake) {
            if (!isRelease && rawLift > swipeWakePeakLiftFraction) {
                swipeWakePeakLiftFraction = rawLift
            }
            val dimFrac =
                if (
                    swipeWakePeakLiftFraction >= SWIPE_WAKE_DIM_ARM_PEAK_FRACTION &&
                        rawLift < SWIPE_WAKE_DIM_START_FRACTION
                ) {
                    val span =
                        (SWIPE_WAKE_DIM_START_FRACTION - SWIPE_WAKE_RESLEEP_MAX_LIFT_FRACTION)
                            .coerceAtLeast(0.01f)
                    (((SWIPE_WAKE_DIM_START_FRACTION - rawLift) / span).coerceIn(0f, 1f)) *
                        SWIPE_WAKE_DIM_MAX_ALPHA_FRACTION
                } else {
                    0f
                }
            containerView?.setSwipeWakeDimFraction(dimFrac)
        }

        applyCurtainLift(lift, fx, canDismissForCurrentGesture)
        if (canDismissForCurrentGesture && (!isRelease || lift > 0f)) {
            keyguardStateController.notifyKeyguardDismissAmountChanged(
                lift.coerceAtMost(0.95f),
                true,
            )
        }
    }

    private fun onCurtainTouchUp(ev: MotionEvent, addMovement: Boolean) {
        val fromSwipeWake = isCurrentCurtainFromSwipeWake
        val peakLift = swipeWakePeakLiftFraction
        if (!isTouchDraggingCurtain) {
            isCurrentCurtainFromSwipeWake = false
            swipeWakePeakLiftFraction = 0f
            lastCurtainRawLiftFraction = 0f
            clearSwipeWakeDim()
            activeCurtainPointerId = MotionEvent.INVALID_POINTER_ID
            recycleVelocityTracker()
            return
        }

        if (addMovement) {
            velocityTracker?.addMovement(ev)
        }
        updateCurtainProgressFromEvent(ev, isRelease = true)
        isCurrentCurtainFromSwipeWake = false
        swipeWakePeakLiftFraction = 0f
        velocityTracker?.computeCurrentVelocity(1000)
        val vy =
            if (activeCurtainPointerId != MotionEvent.INVALID_POINTER_ID) {
                velocityTracker?.getYVelocity(activeCurtainPointerId) ?: 0f
            } else {
                velocityTracker?.yVelocity ?: 0f
            }
        activeCurtainPointerId = MotionEvent.INVALID_POINTER_ID
        recycleVelocityTracker()

        isTouchDraggingCurtain = false
        val lift = currentLiftFraction
        val rawLift = lastCurtainRawLiftFraction
        lastCurtainRawLiftFraction = 0f
        val releaseFingerX = currentFingerXFraction
        val isUpwardFling = vy < -minFlingVelocityPxPerSec

        val shouldReSleep =
            fromSwipeWake &&
                peakLift >= SWIPE_WAKE_RESLEEP_MIN_PEAK_FRACTION &&
                rawLift <= SWIPE_WAKE_RESLEEP_MAX_LIFT_FRACTION &&
                (lift <= SWIPE_WAKE_RESLEEP_MAX_LIFT_FRACTION || (vy > 0f && lift <= 0.08f)) &&
                !isUpwardFling &&
                vy >= -minFlingVelocityPxPerSec * 0.25f &&
                !isBouncerShowingNow() &&
                powerManager.isInteractive &&
                isLockscreenActiveNow
        if (shouldReSleep) {
            Log.i(
                TAG,
                "BB10 swipe-wake curtain pushed back to bottom (peak=$peakLift, rawLift=$rawLift, lift=$lift, vy=$vy) -> goToSleep",
            )
            applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismissWithoutBouncerNow())
            if (canDismissForCurrentGesture) {
                keyguardStateController.notifyKeyguardDismissAmountChanged(0f, false)
            }
            containerView?.setSwipeWakeDimFraction(1f)
            mainHandler.removeCallbacks(clearReSleepDimSafetyRunnable)
            mainHandler.postDelayed(clearReSleepDimSafetyRunnable, RESLEEP_DIM_SAFETY_CLEAR_MS)
            runCatching { powerManager.goToSleep(SystemClock.uptimeMillis()) }
            return
        }

        clearSwipeWakeDim()

        if (canDismissForCurrentGesture) {
            val commitThreshold =
                if (fromSwipeWake) {
                    SWIPE_WAKE_UNSECURED_COMMIT_FRACTION
                } else {
                    UNSECURED_COMMIT_FRACTION
                }
            val flingMinThreshold =
                if (fromSwipeWake) {
                    SWIPE_WAKE_FLING_MIN_FRACTION
                } else {
                    UNSECURED_FLING_MIN_FRACTION
                }
            val shouldUnlock =
                lift >= commitThreshold || (isUpwardFling && lift >= flingMinThreshold)
            if (shouldUnlock) {
                animateUnsecuredCurtainCommit(fromLift = lift, fromFingerX = releaseFingerX)
            } else {
                animateCurtainReset(
                    fromLift = lift,
                    fromFingerX = releaseFingerX,
                    notifyKeyguardDismiss = true,
                )
            }
        } else {
            val commitThreshold =
                if (fromSwipeWake) {
                    SWIPE_WAKE_SECURE_COMMIT_FRACTION
                } else {
                    SECURE_BOUNCER_COMMIT_FRACTION
                }
            val flingMinThreshold =
                if (fromSwipeWake) {
                    SWIPE_WAKE_FLING_MIN_FRACTION
                } else {
                    SECURE_BOUNCER_FLING_MIN_FRACTION
                }
            val shouldOpenBouncer =
                lift >= commitThreshold || (isUpwardFling && lift >= flingMinThreshold)
            if (shouldOpenBouncer) {
                commitSecureCurtainToBouncer(fromLift = lift, fromFingerX = releaseFingerX)
            } else {
                animateCurtainReset(
                    fromLift = lift,
                    fromFingerX = releaseFingerX,
                    notifyKeyguardDismiss = false,
                )
            }
        }
    }

    private fun onCurtainTouchCancel() {
        val wasDragging = isTouchDraggingCurtain
        isTouchDraggingCurtain = false
        isCurrentCurtainFromSwipeWake = false
        swipeWakePeakLiftFraction = 0f
        lastCurtainRawLiftFraction = 0f
        clearSwipeWakeDim()
        activeCurtainPointerId = MotionEvent.INVALID_POINTER_ID
        recycleVelocityTracker()
        if (wasDragging) {
            animateCurtainReset(
                fromLift = currentLiftFraction,
                fromFingerX = currentFingerXFraction,
                notifyKeyguardDismiss = canDismissForCurrentGesture,
            )
        }
    }

    private fun animateUnsecuredCurtainCommit(
        fromLift: Float,
        fromFingerX: Float,
        startDelayMs: Long = 0L,
    ) {
        curtainAnimator?.cancel()
        val clampedStart = fromLift.coerceIn(0f, 1f)
        if (clampedStart >= 0.995f) {
            isCurtainSettling = false
            completeUnsecuredUnlock()
            return
        }

        isCurtainSettling = true
        curtainAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                if (startDelayMs > 0L) {
                    startDelay = startDelayMs
                }
                duration = CURTAIN_COMMIT_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val f = clampedStart + (1f - clampedStart) * t
                    val fx = fromFingerX + (DEFAULT_FINGER_X_FRACTION - fromFingerX) * (t * 0.5f)
                    applyCurtainLift(f, fx, canDismiss = true)
                    keyguardStateController.notifyKeyguardDismissAmountChanged(
                        f.coerceAtMost(0.97f),
                        true,
                    )
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (curtainAnimator === animation) {
                                curtainAnimator = null
                            }
                            isCurtainSettling = false
                            if (!cancelled) {
                                completeUnsecuredUnlock()
                            }
                        }
                    }
                )
                start()
            }
    }

    private fun completeUnsecuredUnlock() {
        if (!canDismissWithoutBouncerNow()) {
            commitSecureCurtainToBouncer(
                fromLift = max(currentLiftFraction, 0.08f),
                fromFingerX = DEFAULT_FINGER_X_FRACTION,
            )
            return
        }
        applyCurtainLift(1.0f, DEFAULT_FINGER_X_FRACTION, canDismiss = true)
        isUnlockCompleting = true
        keyguardStateController.notifyKeyguardDismissAmountChanged(1.0f, false)
        mainHandler.removeCallbacks(unlockFallbackRunnable)
        mainHandler.postDelayed(unlockFallbackRunnable, UNLOCK_FALLBACK_DELAY_MS)
        mainHandler.removeCallbacks(clearUnlockCompletingRunnable)
        mainHandler.postDelayed(clearUnlockCompletingRunnable, UNLOCK_COMPLETE_SAFETY_RESET_MS)
    }

    private fun commitSecureCurtainToBouncer(fromLift: Float, fromFingerX: Float) {
        curtainAnimator?.cancel()
        isCurtainSettling = true
        bouncerShownForCurrentRequest = false
        bouncerVerifyAttempt = 0
        if (statusBarStateController.state == StatusBarState.SHADE_LOCKED) {
            statusBarStateController.setState(StatusBarState.KEYGUARD)
        }
        notificationShadeWindowController.windowRootView?.requestLayout()
        notificationShadeWindowController.windowRootView?.postInvalidateOnAnimation()
        statusBarKeyguardViewManagerLazy.get().showPrimaryBouncer(true, "BB10 curtain swipe")
        mainHandler.removeCallbacks(bouncerRetryRunnable)
        mainHandler.postDelayed(bouncerRetryRunnable, BOUNCER_SHOW_VERIFY_DELAY_MS)

        val start = fromLift.coerceIn(0f, 1f)
        if (start >= 0.99f || isBouncerShowingNow()) {
            isCurtainSettling = false
            applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismiss = false)
            updateLockscreenVisibilityAndState()
            return
        }

        curtainAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = SECURE_BOUNCER_SETTLE_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val f = start + (1f - start) * t
                    val fx = fromFingerX + (DEFAULT_FINGER_X_FRACTION - fromFingerX) * (t * 0.5f)
                    applyCurtainLift(f, fx, canDismiss = false)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (curtainAnimator === animation) {
                                curtainAnimator = null
                            }
                            isCurtainSettling = false
                            applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismiss = false)
                            updateLockscreenVisibilityAndState()
                        }
                    }
                )
                start()
            }
    }

    private fun animateCurtainReset(
        fromLift: Float,
        fromFingerX: Float,
        notifyKeyguardDismiss: Boolean,
    ) {
        curtainAnimator?.cancel()
        val start = fromLift.coerceIn(0f, 1f)
        if (abs(start) < 0.004f) {
            isCurtainSettling = false
            applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismissWithoutBouncerNow())
            if (notifyKeyguardDismiss) {
                keyguardStateController.notifyKeyguardDismissAmountChanged(0f, false)
            }
            return
        }

        isCurtainSettling = true
        val canDismiss = canDismissWithoutBouncerNow()
        curtainAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CURTAIN_RESET_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val f = start * (1f - t)
                    val fx = fromFingerX + (DEFAULT_FINGER_X_FRACTION - fromFingerX) * (t * 0.35f)
                    applyCurtainLift(f, fx, canDismiss)
                    if (notifyKeyguardDismiss) {
                        keyguardStateController.notifyKeyguardDismissAmountChanged(f, false)
                    }
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (curtainAnimator === animation) {
                                curtainAnimator = null
                            }
                            isCurtainSettling = false
                            if (!cancelled) {
                                applyCurtainLift(
                                    0f,
                                    DEFAULT_FINGER_X_FRACTION,
                                    canDismissWithoutBouncerNow(),
                                )
                                if (notifyKeyguardDismiss) {
                                    keyguardStateController.notifyKeyguardDismissAmountChanged(
                                        0f,
                                        false,
                                    )
                                }
                            }
                        }
                    }
                )
                start()
            }
    }

    private fun applyCurtainLift(fraction: Float, fingerXFraction: Float, canDismiss: Boolean) {
        currentLiftFraction = fraction.coerceIn(0f, 1f)
        currentFingerXFraction =
            fingerXFraction.coerceIn(MIN_FINGER_X_FRACTION, MAX_FINGER_X_FRACTION)
        containerView?.setLiftState(currentLiftFraction, currentFingerXFraction, canDismiss)
    }

    private fun cancelCurtainGestureAndReset() {
        activeTouchMode = TouchMode.NONE
        directTouchMode = TouchMode.NONE
        activeTouchDeviceId = -1
        activeContainerPointerId = MotionEvent.INVALID_POINTER_ID
        val hadActiveDismiss = isTouchDraggingCurtain || isCurtainSettling || currentLiftFraction > 0f
        isTouchDraggingCurtain = false
        isCurrentCurtainFromSwipeWake = false
        swipeWakePeakLiftFraction = 0f
        lastCurtainRawLiftFraction = 0f
        clearSwipeWakeDim()
        recycleVelocityTracker()
        cancelCurtainAnimatorAndReset(
            notifyDismissZero = hadActiveDismiss && canDismissForCurrentGesture
        )
    }

    private fun cancelCurtainAnimatorAndReset(notifyDismissZero: Boolean) {
        curtainAnimator?.cancel()
        curtainAnimator = null
        isPlayingSwipeWakePeekHint = false
        isCurtainSettling = false
        applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismissWithoutBouncerNow())
        if (notifyDismissZero && keyguardStateController.isShowing) {
            keyguardStateController.notifyKeyguardDismissAmountChanged(0f, false)
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun tryBindContainerView() {
        if (containerView != null) return
        val root = notificationShadeWindowController.windowRootView ?: return
        val found = root.findViewById<BB10LockscreenContainerView>(R.id.bb10_lockscreen_container)
        if (found != null) {
            bindContainerInstance(found)
        }
    }

    private fun bindContainerInstance(view: BB10LockscreenContainerView) {
        containerView = view
        ensureBackendsStarted()

        view.bindDependencies(qsDependencies)
        view.setNotifState(notifRepository.state.value)
        view.setWallpaperState(
            wallpaperController.wallpaperBitmap.value,
            wallpaperController.useFallbackCurtain.value,
        )
        view.setMediaState(mediaController.state.value)
        view.setQsExpansionFraction(qsExpansionFraction)
        view.setLiftState(
            currentLiftFraction,
            currentFingerXFraction,
            canDismissWithoutBouncerNow(),
        )

        view.onMediaPrev = { mediaController.skipToPrevious() }
        view.onMediaTogglePlayPause = { mediaController.togglePlayPause() }
        view.onMediaNext = { mediaController.skipToNext() }
        view.onLaunchCamera = { launchCameraFromLockscreen() }
        view.onOpenNotificationItem = { item -> openNotificationFromLockscreen(item) }
        view.onUserInteraction = { force -> pokeUserActivity(force = force) }
        view.directTouchDelegate = { ev -> handleDirectContainerTouch(ev) }

        updateLockscreenVisibilityAndState()
    }

    private fun updateLockscreenVisibilityAndState() {
        val view = containerView ?: return
        val keyguardEligibleForCurtain =
            keyguardStateController.isShowing &&
                !keyguardStateController.isOccluded &&
                !statusBarStateController.isDozing
        val shouldShow =
            bb10UiModeRepository.isEnabledNow &&
                (isLockscreenActiveNow ||
                    (keyguardEligibleForCurtain && (isCurtainSettling || isTouchDraggingCurtain))) &&
                !isBouncerShowingNow()

        if (shouldShow) {
            ensureBackendsStarted()
            if (!isTouchDraggingCurtain && !isCurtainSettling && !isUnlockCompleting) {
                applyCurtainLift(0f, DEFAULT_FINGER_X_FRACTION, canDismissWithoutBouncerNow())
            }
            if (view.visibility != View.VISIBLE) {
                view.visibility = View.VISIBLE
            }
        } else {
            if (view.visibility != View.GONE) {
                view.visibility = View.GONE
            }
            if (!isUnlockCompleting) {
                currentLiftFraction = 0f
                currentFingerXFraction = DEFAULT_FINGER_X_FRACTION
                view.setLiftState(0f, DEFAULT_FINGER_X_FRACTION, canDismissWithoutBouncerNow())
            }
        }
    }

    private fun ensureBackendsStarted() {
        if (bb10UiModeRepository.isEnabledNow) {
            wallpaperController.ensureStarted()
            mediaController.ensureStarted()
        }
    }

    private fun launchCameraFromLockscreen() {
        pokeUserActivity(force = true)
        runCatching {
            cameraLauncherLazy
                .get()
                .launchCamera(
                    StatusBarManager.CAMERA_LAUNCH_SOURCE_QUICK_AFFORDANCE,
                    /* isShadeFullyCollapsed= */ true,
                )
        }.onFailure { e ->
            Log.e(TAG, "Failed to launch camera from BB10 lockscreen shortcut", e)
        }
    }

    private fun openNotificationFromLockscreen(item: BB10LockscreenNotifItem) {
        pokeUserActivity(force = true)
        notifRepository.clearSparkForCategory(item.category)
        containerView?.collapsePreviewImmediate()

        val pendingIntent = item.contentIntent
        if (pendingIntent != null) {
            runCatching {
                qsDependencies.activityStarter.postStartActivityDismissingKeyguard(pendingIntent)
            }.onFailure { e ->
                Log.w(TAG, "Failed to start PendingIntent for lockscreen notification", e)
            }
            return
        }

        val pm = context.packageManager
        val targetPkg = item.packageName.ifBlank { BB10_LAUNCHER_PKG }
        val launchIntent =
            (pm.getLaunchIntentForPackage(targetPkg)
                ?: pm.getLaunchIntentForPackage(BB10_LAUNCHER_PKG))
                ?.apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
                }
        if (launchIntent != null) {
            runCatching {
                qsDependencies.activityStarter.postStartActivityDismissingKeyguard(
                    launchIntent,
                    /* delay= */ 0,
                )
            }.onFailure { e ->
                Log.w(TAG, "Failed to start fallback package intent for $targetPkg", e)
            }
        }
    }

    /**
     * Keeps the lockscreen awake during continuous sliding (`ACTION_MOVE` throttled to every
     * `800ms`) as well as immediate discrete interactions (`force = true` on `ACTION_DOWN` / taps).
     */
    private fun pokeUserActivity(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastUserActivityPokeUptimeMs < USER_ACTIVITY_POKE_INTERVAL_MS) {
            return
        }
        lastUserActivityPokeUptimeMs = now
        runCatching {
            powerManager.userActivity(
                now,
                PowerManager.USER_ACTIVITY_EVENT_TOUCH,
                0,
            )
        }
    }

    private fun canDismissWithoutBouncerNow(): Boolean {
        return keyguardStateController.canDismissLockScreen() &&
            !keyguardViewMediatorLazy.get().isAnySimPinSecure
    }

    private fun isBouncerShowingNow(): Boolean {
        if (keyguardStateController.isPrimaryBouncerShowing) {
            return true
        }
        return if (started) {
            statusBarKeyguardViewManagerLazy.get().isBouncerShowing
        } else {
            false
        }
    }

    private fun isInBottomCurtainZone(
        view: BB10LockscreenContainerView,
        x: Float,
        y: Float,
    ): Boolean {
        val h = getContainerHeightPx().toFloat()
        if (h <= 0f) return false
        if (y < CURTAIN_START_ZONE_TOP_RATIO * h) return false
        if (view.isInInteractiveTapTargetAt(x, y)) return false
        return true
    }

    private fun getTopQsStripHeightPx(): Float {
        val fromContainer = containerView?.getTopQsPassthroughHeightPx() ?: 0f
        if (fromContainer > 0f) return fromContainer
        val sbH =
            context.resources.getDimensionPixelSize(com.android.internal.R.dimen.status_bar_height)
        return sbH * 1.4f
    }

    private fun getContainerWidthPx(): Int {
        val w = containerView?.width ?: 0
        if (w > 0) return w
        val rootW = notificationShadeWindowController.windowRootView?.width ?: 0
        if (rootW > 0) return rootW
        return context.resources.displayMetrics.widthPixels
    }

    private fun getContainerHeightPx(): Int {
        val h = containerView?.height ?: 0
        if (h > 0) return h
        val rootH = notificationShadeWindowController.windowRootView?.height ?: 0
        if (rootH > 0) return rootH
        return context.resources.displayMetrics.heightPixels
    }

    companion object {
        private const val TAG = "BB10LockscreenVC"
        private const val BB10_LAUNCHER_PKG = "org.p26.bb10launcher"
        private const val TOUCH_KEYBOARD_DEVICE_NAME = "touch_kbd"

        private const val MIN_FINGER_X_FRACTION = 0.15f
        private const val MAX_FINGER_X_FRACTION = 0.85f
        private const val DEFAULT_FINGER_X_FRACTION = 0.50f

        private const val CURTAIN_START_ZONE_TOP_RATIO = 0.78f
        private const val PROMOTION_SLOPE_RATIO = 0.85f
        private const val USER_ACTIVITY_POKE_INTERVAL_MS = 800L
        private const val STALE_TOUCH_DEVICE_LOCK_MS = 2500L

        private const val UNSECURED_COMMIT_FRACTION = 0.22f
        private const val UNSECURED_FLING_MIN_FRACTION = 0.06f
        private const val SECURE_BOUNCER_COMMIT_FRACTION = 0.16f
        private const val SECURE_BOUNCER_FLING_MIN_FRACTION = 0.05f

        private const val SWIPE_WAKE_SECURE_COMMIT_FRACTION = 0.34f
        private const val SWIPE_WAKE_UNSECURED_COMMIT_FRACTION = 0.38f
        private const val SWIPE_WAKE_FLING_MIN_FRACTION = 0.20f
        private const val SWIPE_WAKE_DIM_ARM_PEAK_FRACTION = 0.08f
        private const val SWIPE_WAKE_DIM_START_FRACTION = 0.16f
        private const val SWIPE_WAKE_DIM_MAX_ALPHA_FRACTION = 0.78f
        private const val SWIPE_WAKE_RESLEEP_MIN_PEAK_FRACTION = 0.10f
        private const val SWIPE_WAKE_RESLEEP_MAX_LIFT_FRACTION = 0.045f
        private const val RESLEEP_DIM_SAFETY_CLEAR_MS = 600L

        private const val CURTAIN_COMMIT_DURATION_MS = 210L
        private const val CURTAIN_RESET_DURATION_MS = 220L
        private const val SECURE_BOUNCER_SETTLE_MS = 160L
        private const val KEYBOARD_UNLOCK_DURATION_MS = 250L
        private const val SWIPE_WAKE_TOUCH_HANDOFF_GRACE_MS = 230L
        private const val SWIPE_WAKE_ADOPT_WINDOW_MS = 900L
        private const val SWIPE_WAKE_PEEK_HINT_DURATION_MS = 340L
        private const val SWIPE_WAKE_PEEK_HINT_MAX_FRACTION = 0.18f
        private const val SWIPE_WAKE_BACKLIGHT_SYNC_DELAY_MS = 140L
        private const val SWIPE_WAKE_FAST_COMMIT_SYNC_DELAY_MS = 80L
        private const val SWIPE_WAKE_PENDING_TTL_MS = 1800L

        private const val UNLOCK_FALLBACK_DELAY_MS = 400L
        private const val UNLOCK_COMPLETE_SAFETY_RESET_MS = 650L
        private const val BOUNCER_SHOW_VERIFY_DELAY_MS = 100L
        private const val BOUNCER_SHOW_RETRY_INTERVAL_MS = 160L
        private const val MAX_BOUNCER_VERIFY_ATTEMPTS = 4

        private const val ATTACH_RETRY_DELAY_MS = 200L
        private const val MAX_ATTACH_RETRIES = 25

        @Volatile
        private var instance: BB10LockscreenViewController? = null

        @JvmStatic
        fun getInstanceOrNull(): BB10LockscreenViewController? = instance
    }
}
