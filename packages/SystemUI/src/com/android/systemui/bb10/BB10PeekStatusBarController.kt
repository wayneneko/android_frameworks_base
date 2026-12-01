/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import java.io.PrintWriter
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 3-state foreground tint override for the BB10 status bar (Peek header & non-immersive QS). */
enum class BB10StatusBarTintOverride {
    NONE,
    FORCE_LIGHT_CONTENT,
    FORCE_DARK_CONTENT,
}

/**
 * Snapshot of the non-immersive BB10 Quick Settings / EditMode status bar backdrop & theme state.
 */
data class BB10ShadeStatusBarState(
    val active: Boolean = false,
    val isDarkTheme: Boolean = true,
    val panelBgArgb: Int = Color.BLACK,
)

/**
 * Snapshot of the BB10 bottom-edge Peek status bar presentation state.
 *
 * @property showBatteryPercent Stage 1+: replace horizontal battery icon with white percentage text.
 * @property showBlackDateHeader Stage 2: expand status bar visually to 2x pure black date header.
 * @property isLingeringCancel True while holding Stage 2 after a cancelled peek before fading out.
 * @property activeGeneration Monotonic generation incremented on every effective state transition.
 */
data class BB10PeekStatusBarState(
    val showBatteryPercent: Boolean = false,
    val showBlackDateHeader: Boolean = false,
    val isLingeringCancel: Boolean = false,
    val immediateCollapse: Boolean = false,
    val activeGeneration: Long = 0L,
)

/**
 * Coordinates two-stage BB10 bottom-edge Peek status bar state (both home-screen and in-app
 * Flow/Peek gestures) via [com.android.systemui.LauncherProxyService] (`ISystemUiProxy`).
 *
 * All state transitions, linger timers, and watchdog resets are serialized on the main thread.
 */
@SysUISingleton
class BB10PeekStatusBarController
@Inject
constructor(
    private val bb10UiModeRepository: BB10UiModeRepository,
    @Main private val mainHandler: Handler,
) {

    /** Source process owning the active BB10 peek status bar transition. */
    enum class Source {
        HOME_SERVICE,
        LAUNCHER_PROXY,
    }

    /** Java- and Kotlin-friendly listener for peek status bar state updates. */
    fun interface Listener {
        fun onPeekStateChanged(state: BB10PeekStatusBarState)
    }

    /** Synchronous main-thread listener for non-immersive QS shade status bar state updates. */
    fun interface ShadeListener {
        fun onShadeStatusBarStateChanged(state: BB10ShadeStatusBarState)
    }

    private val _state = MutableStateFlow(BB10PeekStatusBarState())
    val state: StateFlow<BB10PeekStatusBarState> = _state.asStateFlow()

    val currentState: BB10PeekStatusBarState
        get() = _state.value

    private val _shadeStatusBarState = MutableStateFlow(BB10ShadeStatusBarState())
    val shadeStatusBarState: StateFlow<BB10ShadeStatusBarState> = _shadeStatusBarState.asStateFlow()

    val currentShadeStatusBarState: BB10ShadeStatusBarState
        get() = _shadeStatusBarState.value

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val shadeListeners = CopyOnWriteArraySet<ShadeListener>()
    private val timerTokenObj = Any()

    private var generationCounter = 0L
    private var timerToken = 0L
    private var isRevertScheduled = false
    private var activeSource: Source? = null

    private val modeListener =
        BB10UiModeRepository.Listener { enabled ->
            if (!enabled) {
                runOnMain {
                    publishShadeStateIfChanged(BB10ShadeStatusBarState())
                    resetImmediatelyOnMain()
                }
            }
        }

    init {
        instance = this
        bb10UiModeRepository.addListener(modeListener)
    }

    /**
     * Registers a listener notified on the main thread whenever [state] changes.
     * Read [currentState] for initial state upon registration.
     */
    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    /** Unregisters a previously registered [Listener]. */
    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** Registers a synchronous main-thread listener notified whenever [shadeStatusBarState] changes. */
    fun addShadeListener(listener: ShadeListener) {
        shadeListeners.add(listener)
    }

    /** Unregisters a previously registered [ShadeListener]. */
    fun removeShadeListener(listener: ShadeListener) {
        shadeListeners.remove(listener)
    }

    /**
     * Updates the non-immersive BB10 Quick Settings / EditMode status bar backdrop & tint state.
     *
     * Runs synchronously when already on the main thread so Compose `SideEffect` updates apply on
     * the exact same Choreographer frame with zero lag; marshals onto [mainHandler] if off-main.
     */
    fun updateShadeStatusBarState(
        active: Boolean,
        isDarkTheme: Boolean,
        panelBgArgb: Int,
    ) {
        runOnMain {
            if (!bb10UiModeRepository.isEnabledNow) {
                publishShadeStateIfChanged(BB10ShadeStatusBarState())
                return@runOnMain
            }
            publishShadeStateIfChanged(
                BB10ShadeStatusBarState(
                    active = active,
                    isDarkTheme = isDarkTheme,
                    panelBgArgb = panelBgArgb,
                )
            )
        }
    }

    /**
     * Updates the BB10 bottom-edge peek status bar state.
     *
     * Thread-safe: automatically marshals onto the main thread handler.
     */
    @JvmOverloads
    fun updatePeekState(
        showBatteryPercent: Boolean,
        showBlackDateHeader: Boolean,
        lingerOnCancel: Boolean,
        immediateClear: Boolean = false,
        source: Source? = null,
    ) {
        runOnMain {
            updatePeekStateOnMain(
                showBatteryPercent = showBatteryPercent,
                showBlackDateHeader = showBlackDateHeader,
                lingerOnCancel = lingerOnCancel,
                immediateClear = immediateClear,
                source = source,
            )
        }
    }

    /** Clears peek state immediately only if [source] currently owns the active peek/linger. */
    fun clearIfOwnedBy(source: Source) {
        runOnMain {
            if (activeSource == source) {
                resetImmediatelyOnMain()
            }
        }
    }

    /**
     * Deterministically clears stale BB10 shade status bar overrides whenever the notification/QS
     * shade collapses or Keyguard/Bouncer/Dozing takes over (even if Compose pauses recomposition
     * when `NotificationShadeWindowView` hides).
     */
    fun onStatusBarWindowStateChanged(
        panelExpanded: Boolean,
        keyguardShowingUnoccluded: Boolean,
        bouncerShowing: Boolean,
        isDozing: Boolean,
    ) {
        runOnMain {
            if (!panelExpanded || keyguardShowingUnoccluded || bouncerShowing || isDozing) {
                if (_shadeStatusBarState.value.active) {
                    publishShadeStateIfChanged(BB10ShadeStatusBarState())
                }
            }
            if (keyguardShowingUnoccluded || bouncerShowing || isDozing) {
                if (
                    _state.value.showBatteryPercent ||
                        _state.value.showBlackDateHeader ||
                        _state.value.isLingeringCancel
                ) {
                    resetImmediatelyOnMain()
                }
            }
        }
    }

    fun dump(pw: PrintWriter) {
        val s = _state.value
        val sh = _shadeStatusBarState.value
        pw.println("  BB10PeekStatusBarController:")
        pw.println(
            "    peekState=showBatteryPercent=${s.showBatteryPercent} " +
                "showBlackDateHeader=${s.showBlackDateHeader} " +
                "isLingeringCancel=${s.isLingeringCancel} " +
                "immediateCollapse=${s.immediateCollapse} " +
                "gen=${s.activeGeneration} source=$activeSource revertScheduled=$isRevertScheduled"
        )
        pw.println(
            "    shadeState=active=${sh.active} isDarkTheme=${sh.isDarkTheme} " +
                "panelBgArgb=0x${Integer.toHexString(sh.panelBgArgb)}"
        )
    }

    private fun updatePeekStateOnMain(
        showBatteryPercent: Boolean,
        showBlackDateHeader: Boolean,
        lingerOnCancel: Boolean,
        immediateClear: Boolean,
        source: Source?,
    ) {
        if (!bb10UiModeRepository.isEnabledNow) {
            resetImmediatelyOnMain()
            return
        }

        if (immediateClear) {
            if (source != null && activeSource != null && activeSource != source) {
                return
            }
            resetImmediatelyOnMain()
            return
        }

        if (showBatteryPercent || showBlackDateHeader) {
            activeSource = source
            cancelPendingTimers()
            scheduleWatchdog()
            publishStateIfChanged(
                showBatteryPercent = showBatteryPercent,
                showBlackDateHeader = showBlackDateHeader,
                isLingeringCancel = false,
            )
            return
        }

        // Clearing peek state (!showBatteryPercent && !showBlackDateHeader)
        if (source != null && activeSource != null && activeSource != source) {
            return
        }
        val prev = _state.value
        if (lingerOnCancel && prev.showBlackDateHeader) {
            if (prev.isLingeringCancel && isRevertScheduled) {
                // Already lingering from a previous cancel; do not extend the linger timer.
                return
            }
            cancelPendingTimers()
            publishStateIfChanged(
                showBatteryPercent = true,
                showBlackDateHeader = true,
                isLingeringCancel = true,
            )
            scheduleRevertAfter(LINGER_CANCEL_DURATION_MS)
        } else if (prev.showBatteryPercent) {
            if (!prev.showBlackDateHeader && !prev.isLingeringCancel && isRevertScheduled) {
                // Already running fast-flick battery percent linger; keep existing timer.
                return
            }
            cancelPendingTimers()
            publishStateIfChanged(
                showBatteryPercent = true,
                showBlackDateHeader = false,
                isLingeringCancel = false,
            )
            scheduleRevertAfter(FAST_FLICK_LINGER_DURATION_MS)
        } else {
            resetImmediatelyOnMain()
        }
    }

    private fun resetImmediatelyOnMain() {
        cancelPendingTimers()
        activeSource = null
        if (!bb10UiModeRepository.isEnabledNow) {
            publishShadeStateIfChanged(BB10ShadeStatusBarState())
        }
        publishStateIfChanged(
            showBatteryPercent = false,
            showBlackDateHeader = false,
            isLingeringCancel = false,
            immediateCollapse = true,
        )
    }

    private fun scheduleRevertAfter(delayMs: Long) {
        val scheduledToken = ++timerToken
        isRevertScheduled = true
        mainHandler.postDelayed(
            {
                if (timerToken != scheduledToken) {
                    return@postDelayed
                }
                isRevertScheduled = false
                activeSource = null
                publishStateIfChanged(
                    showBatteryPercent = false,
                    showBlackDateHeader = false,
                    isLingeringCancel = false,
                    immediateCollapse = false,
                )
            },
            timerTokenObj,
            delayMs,
        )
    }

    private fun scheduleWatchdog() {
        val scheduledToken = ++timerToken
        mainHandler.postDelayed(
            {
                if (timerToken != scheduledToken) {
                    return@postDelayed
                }
                Log.w(TAG, "Peek watchdog expired after ${WATCHDOG_TIMEOUT_MS}ms; resetting state")
                resetImmediatelyOnMain()
            },
            timerTokenObj,
            WATCHDOG_TIMEOUT_MS,
        )
    }

    private fun cancelPendingTimers() {
        timerToken++
        isRevertScheduled = false
        mainHandler.removeCallbacksAndMessages(timerTokenObj)
    }

    private fun publishStateIfChanged(
        showBatteryPercent: Boolean,
        showBlackDateHeader: Boolean,
        isLingeringCancel: Boolean,
        immediateCollapse: Boolean = false,
    ) {
        val prev = _state.value
        if (
            prev.showBatteryPercent == showBatteryPercent &&
                prev.showBlackDateHeader == showBlackDateHeader &&
                prev.isLingeringCancel == isLingeringCancel &&
                prev.immediateCollapse == immediateCollapse
        ) {
            return
        }
        val next =
            BB10PeekStatusBarState(
                showBatteryPercent = showBatteryPercent,
                showBlackDateHeader = showBlackDateHeader,
                isLingeringCancel = isLingeringCancel,
                immediateCollapse = immediateCollapse,
                activeGeneration = ++generationCounter,
            )
        _state.value = next
        for (listener in listeners) {
            try {
                listener.onPeekStateChanged(next)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying BB10PeekStatusBarController listener", e)
            }
        }
    }

    private fun publishShadeStateIfChanged(next: BB10ShadeStatusBarState) {
        if (_shadeStatusBarState.value == next) {
            return
        }
        _shadeStatusBarState.value = next
        for (listener in shadeListeners) {
            try {
                listener.onShadeStatusBarStateChanged(next)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying BB10PeekStatusBarController shade listener", e)
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "BB10PeekStatusBarCtrl"

        /** Linger duration for cancelled Stage 2 black date header after finger release. */
        const val LINGER_CANCEL_DURATION_MS = 600L

        /** Linger duration for fast upward flick battery percent after finger release. */
        const val FAST_FLICK_LINGER_DURATION_MS = 280L

        /** Dead-man watchdog reset in case remote gesture process dies mid-gesture. */
        const val WATCHDOG_TIMEOUT_MS = 15_000L

        @Volatile
        private var instance: BB10PeekStatusBarController? = null

        /**
         * Last-resort static accessor for legacy views that cannot receive constructor injection.
         * Prefer Dagger {@code @Inject} whenever possible.
         */
        @JvmStatic
        fun getInstanceOrNull(): BB10PeekStatusBarController? = instance
    }
}
