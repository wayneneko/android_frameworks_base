/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.statusbar

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import com.android.systemui.bb10.BB10PeekStatusBarState
import com.android.systemui.statusbar.window.StatusBarWindowController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Row 2 pure-black Peek date bar attached directly inside `StatusBarWindowView`.
 *
 * Uses `paddingTop = barHeight` + `clipToPadding = true` rather than `topMargin` so
 * `StatusBarWindowView.applyMargins()` cannot overwrite its Y offset, and so `status_bar_container`
 * stays strictly `1x barHeight` (never stretching `BarBackgroundDrawable` into Row 2).
 *
 * Coordinates symmetric slide-down enter and slide-up exit animations across:
 * - Row 1 opaque `#000000` backdrop (behind `PhoneStatusBarView`)
 * - Row 2 pure-black date strip sliding cleanly down from / back up behind Row 1 (`~180ms` DecelerateInterpolator)
 * - Row 1 pure `#FFFFFF` tint override (`forceWhite`)
 * - `StatusBarWindowController.setBB10PeekDateExpanded(expanded)`
 */
class BB10PeekDateBarView(
    context: Context,
    private val statusBarWindowController: StatusBarWindowController?,
    private val phoneStatusBarView: View,
    private val row1BlackBackdrop: View,
    private val batteryAnchorProvider: () -> View?,
    private val onForceWhiteChanged: (Boolean) -> Unit,
) : FrameLayout(context) {

    private val dateRowContainer: FrameLayout
    private val dateTextView: TextView

    private var barHeightPx: Int = resolveBarHeight()
    private var lastState: BB10PeekStatusBarState = BB10PeekStatusBarState()
    private var isHeaderShownOrAnimating: Boolean = false
    private var shadeOverrideActive: Boolean = false
    private var revealProgress: Float = 0f
    private var targetReveal: Float = 0f
    private var revealAnimator: ValueAnimator? = null

    /** True while the Peek Row 2 date bar is actively expanded or animating (when not overridden by QS). */
    val isShowingHeaderNow: Boolean
        get() = !shadeOverrideActive && (isHeaderShownOrAnimating || revealProgress > 0.001f)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = true
        clipToPadding = true
        setPadding(0, barHeightPx, 0, 0)
        visibility = GONE

        dateRowContainer =
            FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                isClickable = false
                isFocusable = false
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, barHeightPx)
            }

        dateTextView =
            TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, DATE_TEXT_SIZE_SP)
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                isSingleLine = true
                includeFontPadding = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                layoutParams =
                    LayoutParams(
                        LayoutParams.WRAP_CONTENT,
                        LayoutParams.MATCH_PARENT,
                        Gravity.CENTER_VERTICAL or Gravity.START,
                    )
            }

        dateRowContainer.addView(dateTextView)
        addView(dateRowContainer)
    }

    /**
     * Marks whether the BB10 Quick Settings shade currently owns Row 1 backdrop & foreground tint.
     * When `true`, snaps the Peek Row 2 date bar collapsed without touching [row1BlackBackdrop] or
     * resetting [onForceWhiteChanged].
     */
    fun setShadeOverrideActive(active: Boolean) {
        if (shadeOverrideActive == active) {
            return
        }
        shadeOverrideActive = active
        if (active) {
            cancelAnimators()
            isHeaderShownOrAnimating = false
            revealProgress = 0f
            targetReveal = 0f
            alpha = 1f
            dateRowContainer.alpha = 1f
            dateRowContainer.translationY = -barHeightPx.toFloat()
            visibility = GONE
            statusBarWindowController?.setBB10PeekStatusBarActive(false)
            statusBarWindowController?.setBB10PeekDateExpanded(false)
        }
    }

    /**
     * Applies a new [BB10PeekStatusBarState] emitted by `BB10PeekStatusBarController`.
     */
    fun onPeekStateChanged(newState: BB10PeekStatusBarState, isBB10UiEnabled: Boolean) {
        val prevState = lastState
        lastState = newState

        if (shadeOverrideActive) {
            cancelAnimators()
            isHeaderShownOrAnimating = false
            revealProgress = 0f
            targetReveal = 0f
            visibility = GONE
            statusBarWindowController?.setBB10PeekStatusBarActive(false)
            statusBarWindowController?.setBB10PeekDateExpanded(false)
            return
        }

        if (!isBB10UiEnabled || newState.immediateCollapse) {
            snapCollapsedImmediate()
            return
        }

        statusBarWindowController?.setBB10PeekStatusBarActive(
            newState.showBatteryPercent || newState.showBlackDateHeader
        )

        if (newState.showBlackDateHeader) {
            if (!prevState.showBlackDateHeader || !isHeaderShownOrAnimating || targetReveal < 1f) {
                animateToExpanded()
            } else {
                // Keep date text fresh across minute/day boundaries while lingering.
                updateDateTextAndAlignment()
            }
            return
        }

        // showBlackDateHeader became false (normal release): slide back up symmetrically.
        if (prevState.showBlackDateHeader || isHeaderShownOrAnimating || revealProgress > 0f) {
            animateToCollapsed()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        dateTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, DATE_TEXT_SIZE_SP)
        refreshBarHeight()
        if (visibility == VISIBLE) {
            updateDateTextAndAlignment()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (visibility == VISIBLE) {
            updateDateTextAndAlignment()
        }
    }

    fun cleanup() {
        cancelAnimators()
        snapCollapsedImmediate()
        (parent as? ViewGroup)?.removeView(this)
    }

    private fun animateToExpanded() {
        cancelAnimators()
        refreshBarHeight()
        updateDateTextAndAlignment()

        isHeaderShownOrAnimating = true
        targetReveal = 1f
        statusBarWindowController?.setBB10PeekDateExpanded(true)
        onForceWhiteChanged(true)

        row1BlackBackdrop.setBackgroundColor(Color.BLACK)
        row1BlackBackdrop.visibility = VISIBLE
        visibility = VISIBLE

        val startProgress = revealProgress.coerceIn(0f, 1f)
        if (startProgress >= 0.999f) {
            applyRevealProgress(1f)
            return
        }
        applyRevealProgress(startProgress)

        val durationMs = (SLIDE_DURATION_MS * (1f - startProgress)).toLong().coerceAtLeast(60L)
        revealAnimator =
            ValueAnimator.ofFloat(startProgress, 1f).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    applyRevealProgress(anim.animatedValue as Float)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (revealAnimator === animation) {
                                revealAnimator = null
                            }
                            if (!cancelled) {
                                applyRevealProgress(1f)
                            }
                        }
                    }
                )
                start()
            }
    }

    private fun animateToCollapsed() {
        cancelAnimators()
        val startProgress = revealProgress.coerceIn(0f, 1f)
        if (startProgress <= 0.001f) {
            finishCollapsedState()
            return
        }

        isHeaderShownOrAnimating = true
        targetReveal = 0f
        row1BlackBackdrop.visibility = VISIBLE
        visibility = VISIBLE
        applyRevealProgress(startProgress)

        val durationMs = (SLIDE_DURATION_MS * startProgress).toLong().coerceAtLeast(60L)
        revealAnimator =
            ValueAnimator.ofFloat(startProgress, 0f).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    applyRevealProgress(anim.animatedValue as Float)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var cancelled = false

                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (revealAnimator === animation) {
                                revealAnimator = null
                            }
                            if (!cancelled) {
                                finishCollapsedState()
                            }
                        }
                    }
                )
                start()
            }
    }

    private fun applyRevealProgress(progress: Float) {
        revealProgress = progress.coerceIn(0f, 1f)
        alpha = 1f
        dateRowContainer.alpha = 1f
        dateRowContainer.translationY = -barHeightPx * (1f - revealProgress)
        row1BlackBackdrop.alpha = (revealProgress / 0.45f).coerceIn(0f, 1f)
    }

    fun snapCollapsedImmediate() {
        cancelAnimators()
        statusBarWindowController?.setBB10PeekStatusBarActive(false)
        finishCollapsedState()
    }

    private fun finishCollapsedState() {
        isHeaderShownOrAnimating = false
        revealProgress = 0f
        targetReveal = 0f
        alpha = 1f
        dateRowContainer.alpha = 1f
        dateRowContainer.translationY = -barHeightPx.toFloat()
        visibility = GONE
        statusBarWindowController?.setBB10PeekDateExpanded(false)
        if (!shadeOverrideActive) {
            row1BlackBackdrop.setBackgroundColor(Color.BLACK)
            row1BlackBackdrop.alpha = 0f
            row1BlackBackdrop.visibility = GONE
            onForceWhiteChanged(false)
        }
    }

    private fun cancelAnimators() {
        revealAnimator?.cancel()
        revealAnimator = null
    }

    private fun refreshBarHeight() {
        val updated = resolveBarHeight()
        if (updated != barHeightPx && updated > 0) {
            barHeightPx = updated
            setPadding(0, barHeightPx, 0, 0)
            dateRowContainer.layoutParams =
                (dateRowContainer.layoutParams as LayoutParams).apply { height = barHeightPx }
            requestLayout()
        }
    }

    private fun resolveBarHeight(): Int {
        val fromController = statusBarWindowController?.statusBarHeight ?: 0
        if (fromController > 0) return fromController
        return context.resources.getDimensionPixelSize(
            com.android.internal.R.dimen.status_bar_height
        )
    }

    private fun updateDateTextAndAlignment() {
        dateTextView.text = formatPeekDate(Locale.getDefault())

        // Align Row 2 date text to the exact X coordinate of the Battery / "81%" view (~5dp start).
        val defaultStartPx = Math.round(5f * context.resources.displayMetrics.density)
        var alignedStartPx = defaultStartPx
        val anchor = batteryAnchorProvider()
        if (
            anchor != null &&
                anchor.isAttachedToWindow &&
                anchor.width > 0 &&
                phoneStatusBarView.isAttachedToWindow
        ) {
            val anchorLoc = IntArray(2)
            val barLoc = IntArray(2)
            anchor.getLocationInWindow(anchorLoc)
            phoneStatusBarView.getLocationInWindow(barLoc)
            val relativeX = anchorLoc[0] - barLoc[0]
            if (relativeX >= 0) {
                alignedStartPx = relativeX
            }
        }

        if (dateTextView.paddingStart != alignedStartPx) {
            dateTextView.setPaddingRelative(alignedStartPx, 0, defaultStartPx, 0)
        }
    }

    companion object {
        private const val DATE_TEXT_SIZE_SP = 13.5f
        private const val SLIDE_DURATION_MS = 180L

        /**
         * Formats the BB10 Peek Row 2 date string:
         * - Chinese locales (`zh`): `M月d日EEEE` (e.g. `2月25日星期五`)
         * - Other locales: `DateFormat.getBestDateTimePattern(locale, "MMMMEEEEd")`
         */
        @JvmStatic
        fun formatPeekDate(locale: Locale, now: Date = Date()): String {
            val pattern =
                if (locale.language.equals("zh", ignoreCase = true)) {
                    "M月d日EEEE"
                } else {
                    DateFormat.getBestDateTimePattern(locale, "MMMMEEEEd")
                }
            return SimpleDateFormat(pattern, locale).format(now)
        }
    }
}
