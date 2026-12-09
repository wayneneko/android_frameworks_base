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
package com.android.wm.shell.common.split

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.annotation.DrawableRes
import android.annotation.StringRes
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.android.internal.annotations.VisibleForTesting
import com.android.internal.protolog.ProtoLog
import com.android.wm.shell.R
import com.android.wm.shell.common.split.DividerSnapAlgorithm.SnapTarget
import com.android.wm.shell.protolog.ShellProtoLogGroup
import kotlin.math.abs

/** A popup menu containing accessibility and quick-action buttons for split screen. */
class DividerResizeMenu(context: Context) : FrameLayout(context) {
    @VisibleForTesting val prevButton: ImageView = ImageView(context)

    @VisibleForTesting val nextButton: ImageView = ImageView(context)

    @VisibleForTesting val capsuleContainer: LinearLayout = LinearLayout(context)

    @VisibleForTesting val orientationButton: ImageView = ImageView(context)

    @VisibleForTesting val swapButton: ImageView = ImageView(context)

    @VisibleForTesting val thirdActionButton: ImageView = ImageView(context)

    @VisibleForTesting val fourthActionButton: ImageView = ImageView(context)

    private val mCapsuleButtons: List<ImageView> =
        listOf(orientationButton, swapButton, thirdActionButton, fourthActionButton)

    private data class CapsuleButtonState(
        @DrawableRes val iconRes: Int,
        @StringRes val descriptionRes: Int,
        val isActive: Boolean,
        val uiMode: Int,
    )

    private val mCapsuleButtonStates = arrayOfNulls<CapsuleButtonState>(CAPSULE_BUTTON_COUNT)
    private var mConfiguredCapsuleLeftRight: Boolean? = null
    private var mConfiguredCapsuleUiMode: Int = 0

    /** @return `true` if the menu is currently visible or animating in. */
    var isShowing: Boolean = false
        private set

    private var mSplitLayout: SplitLayout? = null
    private val mTempRect = Rect()
    private var mButtonSize = 0
    private var mButtonGap = 0
    private var mCapsuleThickness = 0
    private var mCapsuleMainPadding = 0
    private var mCapsuleCrossPadding = 0
    private var mCapsuleButtonSize = 0
    private var mCapsuleButtonIconPadding = 0
    private var mCapsuleButtonGap = 0
    private var mCapsuleTouchSlopPadding = 0
    private var mSnapTolerancePx = 0
    private var mVisibilityCallback: (() -> Unit)? = null
    private var mCurrentAnimator: AnimatorSet? = null
    private var mIsHiding = false
    private var mConsumingHaloTouch = false
    private val mHideRunnable = Runnable { hide() }

    init {
        setupButton(prevButton)
        setupButton(nextButton)
        addView(prevButton)
        addView(nextButton)

        setupCapsule()
        addView(
            capsuleContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )

        clipChildren = false
        clipToPadding = false

        prevButton.setOnClickListener { snapToPrev() }
        nextButton.setOnClickListener { snapToNext() }
        orientationButton.setOnClickListener { onOrientationButtonClicked() }
        swapButton.setOnClickListener { onSwapButtonClicked() }
        thirdActionButton.setOnClickListener { onThirdActionButtonClicked() }
        fourthActionButton.setOnClickListener { onFourthActionButtonClicked() }
    }

    private fun setupCapsule() {
        capsuleContainer.setBackgroundResource(R.drawable.square_split_capsule_background)
        capsuleContainer.outlineProvider = ViewOutlineProvider.BACKGROUND
        capsuleContainer.clipToOutline = false
        capsuleContainer.clipChildren = false
        capsuleContainer.clipToPadding = false
        capsuleContainer.layoutDirection = LAYOUT_DIRECTION_LTR
        // Consume taps on the 4dp gaps/padding inside the capsule so they neither dismiss the pill
        // via DividerView's DoubleTapListener nor leak touches through to underlying apps.
        capsuleContainer.isClickable = true
        capsuleContainer.isSoundEffectsEnabled = false
        capsuleContainer.setOnClickListener { resetHideTimer() }
        capsuleContainer.visibility = GONE
        capsuleContainer.alpha = 0f

        for (button in mCapsuleButtons) {
            button.scaleType = ImageView.ScaleType.FIT_CENTER
            button.isFocusable = true
            button.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            capsuleContainer.addView(button, LinearLayout.LayoutParams(0, 0))
        }
    }

    /**
     * Initializes the menu with the necessary dependencies.
     *
     * @param splitLayout The [SplitLayout] used to calculate snap targets and execute snaps.
     */
    fun setup(splitLayout: SplitLayout?, callback: (() -> Unit)?) {
        mSplitLayout = splitLayout
        mVisibilityCallback = callback
        mButtonSize = resources.getDimensionPixelSize(R.dimen.split_divider_button_size)
        mButtonGap = resources.getDimensionPixelSize(R.dimen.split_divider_button_margin)
        updateButtonSize(prevButton)
        updateButtonSize(nextButton)

        mCapsuleThickness = resources.getDimensionPixelSize(R.dimen.square_split_capsule_thickness)
        mCapsuleMainPadding =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_main_padding)
        mCapsuleCrossPadding =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_cross_padding)
        mCapsuleButtonSize =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_button_size)
        mCapsuleButtonIconPadding =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_button_icon_padding)
        mCapsuleButtonGap = resources.getDimensionPixelSize(R.dimen.square_split_capsule_button_gap)
        mCapsuleTouchSlopPadding =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_touch_slop_padding)
        mSnapTolerancePx = resources.getDimensionPixelSize(R.dimen.square_split_snap_match_tolerance)
        capsuleContainer.elevation =
            resources.getDimensionPixelSize(R.dimen.square_split_capsule_elevation).toFloat()

        for (button in mCapsuleButtons) {
            button.setPadding(
                mCapsuleButtonIconPadding,
                mCapsuleButtonIconPadding,
                mCapsuleButtonIconPadding,
                mCapsuleButtonIconPadding,
            )
        }

        mConfiguredCapsuleLeftRight = null
        mConfiguredCapsuleUiMode = 0
        mCapsuleButtonStates.fill(null)
        if (splitLayout?.isSquareSplitEnhancementsEnabled() == true) {
            ensureSquareCapsuleLayout(splitLayout.isLeftRightSplit)
        }
    }

    private fun isSquareCapsuleEnabled(): Boolean =
        mSplitLayout?.isSquareSplitEnhancementsEnabled() == true

    private fun setupButton(button: ImageView) {
        button.scaleType = ImageView.ScaleType.FIT_CENTER
        val a =
            context.obtainStyledAttributes(
                intArrayOf(android.R.attr.selectableItemBackgroundBorderless)
            )
        button.background = a.getDrawable(0)
        a.recycle()
        button.visibility = GONE
        button.alpha = 0f
    }

    private fun updateButtonSize(button: ImageView) {
        if (mButtonSize > 0) {
            val lp = button.layoutParams as LayoutParams
            lp.width = mButtonSize
            lp.height = mButtonSize
            lp.gravity = Gravity.CENTER
            button.layoutParams = lp
        }
    }

    /** Updates button positions and fades in the resize menu buttons. */
    fun show() {
        if (isShowing && !mIsHiding) {
            resetHideTimer()
            return
        }
        val wasHiding = mIsHiding
        mCurrentAnimator?.cancel()
        mCurrentAnimator = null
        mIsHiding = false

        ProtoLog.d(ShellProtoLogGroup.WM_SHELL_SPLIT_SCREEN, "Showing DividerResizeMenu")
        val useCapsule = isSquareCapsuleEnabled()
        updateButtons()

        val set = AnimatorSet()
        isShowing = true
        if (useCapsule) {
            prevButton.visibility = GONE
            nextButton.visibility = GONE
            val startAlpha = if (wasHiding) capsuleContainer.alpha else 0f
            capsuleContainer.alpha = startAlpha
            capsuleContainer.visibility = VISIBLE
            set.playTogether(ObjectAnimator.ofFloat(capsuleContainer, ALPHA, startAlpha, 1f))
        } else {
            capsuleContainer.visibility = GONE
            val prevStartAlpha = if (wasHiding) prevButton.alpha else 0f
            val nextStartAlpha = if (wasHiding) nextButton.alpha else 0f
            prevButton.alpha = prevStartAlpha
            nextButton.alpha = nextStartAlpha
            prevButton.visibility = VISIBLE
            nextButton.visibility = VISIBLE
            set.playTogether(
                ObjectAnimator.ofFloat(prevButton, ALPHA, prevStartAlpha, 1f),
                ObjectAnimator.ofFloat(nextButton, ALPHA, nextStartAlpha, 1f),
            )
        }
        mVisibilityCallback?.invoke()
        resetHideTimer()
        set.setDuration(TOUCH_ANIMATION_DURATION)
        set.addListener(
            object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (mCurrentAnimator === set) {
                        mCurrentAnimator = null
                    }
                }
            }
        )
        mCurrentAnimator = set
        set.start()
    }

    /** Fades out the resize menu buttons. */
    fun hide() {
        if (!isShowing || mIsHiding) return
        removeCallbacks(mHideRunnable)
        mCurrentAnimator?.cancel()
        mCurrentAnimator = null
        mIsHiding = true
        mConsumingHaloTouch = false
        ProtoLog.d(ShellProtoLogGroup.WM_SHELL_SPLIT_SCREEN, "Hiding DividerResizeMenu")

        val useCapsule = capsuleContainer.visibility == VISIBLE
        val set = AnimatorSet()
        if (useCapsule) {
            set.playTogether(
                ObjectAnimator.ofFloat(capsuleContainer, ALPHA, capsuleContainer.alpha, 0f)
            )
        } else {
            set.playTogether(
                ObjectAnimator.ofFloat(prevButton, ALPHA, prevButton.alpha, 0f),
                ObjectAnimator.ofFloat(nextButton, ALPHA, nextButton.alpha, 0f),
            )
        }
        set.setDuration(TOUCH_ANIMATION_DURATION)
        set.addListener(
            object : AnimatorListenerAdapter() {
                private var mCancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    mCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (mCurrentAnimator === set) {
                        mCurrentAnimator = null
                    }
                    mIsHiding = false
                    if (!mCancelled) {
                        capsuleContainer.visibility = GONE
                        prevButton.visibility = GONE
                        nextButton.visibility = GONE
                        isShowing = false
                        mVisibilityCallback?.invoke()
                    }
                }
            }
        )
        mCurrentAnimator = set
        set.start()
    }

    /** Immediately hides and resets the menu without waiting for fade-out animation. */
    fun hideImmediate() {
        removeCallbacks(mHideRunnable)
        val wasShowing = isShowing || mCurrentAnimator != null
        mCurrentAnimator?.cancel()
        mCurrentAnimator = null
        mIsHiding = false
        mConsumingHaloTouch = false
        isShowing = false
        capsuleContainer.visibility = GONE
        capsuleContainer.alpha = 0f
        prevButton.visibility = GONE
        prevButton.alpha = 0f
        nextButton.visibility = GONE
        nextButton.alpha = 0f
        if (wasShowing && isAttachedToWindow) {
            mVisibilityCallback?.invoke()
        }
    }

    /**
     * Recalculates the positions and icons of the resize buttons based on the current split state.
     */
    fun updateButtons() {
        val layout = mSplitLayout ?: return
        if (layout.isSquareSplitEnhancementsEnabled()) {
            updateSquareCapsuleButtons(layout)
            return
        }
        resetHideTimer()

        val isLeftRightSplit = layout.isLeftRightSplit
        val position = layout.dividerPosition
        val snapAlgorithm = layout.mDividerSnapAlgorithm

        val prevTarget = snapAlgorithm.snapToPrev(position)
        val nextTarget = snapAlgorithm.snapToNext(position)

        updateButtonIcon(prevButton, prevTarget, true, /* isPrev */ isLeftRightSplit)
        updateButtonIcon(nextButton, nextTarget, false, /* isPrev */ isLeftRightSplit)

        val handleWidth =
            resources.getDimensionPixelSize(
                if (isLeftRightSplit) R.dimen.split_divider_handle_height
                else R.dimen.split_divider_handle_width
            )
        val handleHeight =
            resources.getDimensionPixelSize(
                if (isLeftRightSplit) R.dimen.split_divider_handle_width
                else R.dimen.split_divider_handle_height
            )

        if (isLeftRightSplit) {
            // Vertical divider: place buttons left and right of the handle
            prevButton.translationX = -handleWidth / 2f - mButtonSize / 2f - mButtonGap
            prevButton.translationY = 0f
            nextButton.translationX = handleWidth / 2f + mButtonSize / 2f + mButtonGap
            nextButton.translationY = 0f
        } else {
            // Horizontal divider: place buttons above and below the handle
            prevButton.translationX = 0f
            prevButton.translationY = -handleHeight / 2f - mButtonSize / 2f - mButtonGap
            nextButton.translationX = 0f
            nextButton.translationY = handleHeight / 2f + mButtonSize / 2f + mButtonGap
        }
    }

    private fun ensureSquareCapsuleLayout(isLeftRightSplit: Boolean) {
        val currentUiMode = resources.configuration.uiMode
        if (mConfiguredCapsuleUiMode != currentUiMode && !isInLayout) {
            mConfiguredCapsuleUiMode = currentUiMode
            capsuleContainer.setBackgroundResource(R.drawable.square_split_capsule_background)
        }
        if (mConfiguredCapsuleLeftRight == isLeftRightSplit) {
            return
        }
        mConfiguredCapsuleLeftRight = isLeftRightSplit

        val containerLp = capsuleContainer.layoutParams as LayoutParams
        containerLp.gravity = Gravity.CENTER
        if (isLeftRightSplit) {
            capsuleContainer.orientation = LinearLayout.VERTICAL
            containerLp.width = mCapsuleThickness
            containerLp.height = LayoutParams.WRAP_CONTENT
            capsuleContainer.setPadding(
                mCapsuleCrossPadding,
                mCapsuleMainPadding,
                mCapsuleCrossPadding,
                mCapsuleMainPadding,
            )
            for ((index, button) in mCapsuleButtons.withIndex()) {
                val lp = button.layoutParams as LinearLayout.LayoutParams
                lp.width = mCapsuleButtonSize
                lp.height = mCapsuleButtonSize
                lp.gravity = Gravity.CENTER_HORIZONTAL
                lp.setMargins(0, if (index == 0) 0 else mCapsuleButtonGap, 0, 0)
                button.layoutParams = lp
            }
        } else {
            capsuleContainer.orientation = LinearLayout.HORIZONTAL
            containerLp.width = LayoutParams.WRAP_CONTENT
            containerLp.height = mCapsuleThickness
            capsuleContainer.setPadding(
                mCapsuleMainPadding,
                mCapsuleCrossPadding,
                mCapsuleMainPadding,
                mCapsuleCrossPadding,
            )
            for ((index, button) in mCapsuleButtons.withIndex()) {
                val lp = button.layoutParams as LinearLayout.LayoutParams
                lp.width = mCapsuleButtonSize
                lp.height = mCapsuleButtonSize
                lp.gravity = Gravity.CENTER_VERTICAL
                lp.setMargins(if (index == 0) 0 else mCapsuleButtonGap, 0, 0, 0)
                button.layoutParams = lp
            }
        }
        capsuleContainer.layoutParams = containerLp
    }

    /**
     * Resolves the 68:32 (L/R) or 16:9 (T/B) target with defensive fallback to [lastSplitTarget] if
     * [secondLastSplitTarget] collapsed onto [middleTarget].
     */
    private fun resolveSecondLastPresetTarget(snapAlgorithm: DividerSnapAlgorithm?): SnapTarget? {
        if (snapAlgorithm == null) return null
        val middle = snapAlgorithm.middleTarget ?: return null
        val secondLast = snapAlgorithm.secondLastSplitTarget
        if (secondLast != null && secondLast !== middle) {
            return secondLast
        }
        val last = snapAlgorithm.lastSplitTarget
        if (last != null && last !== middle && last !== snapAlgorithm.dismissEndTarget) {
            return last
        }
        return middle
    }

    /**
     * Resolves the 32:68 (L/R) or 33:67 (T/B) target with defensive fallback to [firstSplitTarget]
     * if [secondSplitTarget] collapsed onto [middleTarget].
     */
    private fun resolveSecondPresetTarget(snapAlgorithm: DividerSnapAlgorithm?): SnapTarget? {
        if (snapAlgorithm == null) return null
        val middle = snapAlgorithm.middleTarget ?: return null
        val second = snapAlgorithm.secondSplitTarget
        if (second != null && second !== middle) {
            return second
        }
        val first = snapAlgorithm.firstSplitTarget
        if (first != null && first !== middle && first !== snapAlgorithm.dismissStartTarget) {
            return first
        }
        return middle
    }

    private fun updateSquareCapsuleButtons(layout: SplitLayout) {
        val isLeftRightSplit = layout.isLeftRightSplit
        ensureSquareCapsuleLayout(isLeftRightSplit)

        val position = layout.dividerPosition
        val snapAlgorithm = layout.mDividerSnapAlgorithm
        val middleTarget = snapAlgorithm?.middleTarget
        val secondLastTarget = resolveSecondLastPresetTarget(snapAlgorithm)
        val secondTarget = resolveSecondPresetTarget(snapAlgorithm)

        val isAtSecondLast =
            secondLastTarget != null &&
                middleTarget != null &&
                secondLastTarget !== middleTarget &&
                abs(position - secondLastTarget.position) <= mSnapTolerancePx
        val isAtSecond =
            secondTarget != null &&
                middleTarget != null &&
                secondTarget !== middleTarget &&
                abs(position - secondTarget.position) <= mSnapTolerancePx

        if (isLeftRightSplit) {
            configureCapsuleButton(
                index = 0,
                button = orientationButton,
                iconRes = R.drawable.ic_square_split_to_top_bottom,
                descriptionRes = R.string.square_split_action_switch_to_top_bottom,
                isActive = false,
            )
            configureCapsuleButton(
                index = 1,
                button = swapButton,
                iconRes = R.drawable.ic_square_split_swap_horiz,
                descriptionRes = R.string.square_split_action_swap_left_right,
                isActive = false,
            )
            configureCapsuleButton(
                index = 2,
                button = thirdActionButton,
                iconRes = R.drawable.ic_square_split_ratio_68_32,
                descriptionRes =
                    if (isAtSecondLast) R.string.square_split_action_snap_68_32_active
                    else R.string.square_split_action_snap_68_32,
                isActive = isAtSecondLast,
            )
            configureCapsuleButton(
                index = 3,
                button = fourthActionButton,
                iconRes = R.drawable.ic_square_split_ratio_32_68,
                descriptionRes =
                    if (isAtSecond) R.string.square_split_action_snap_32_68_active
                    else R.string.square_split_action_snap_32_68,
                isActive = isAtSecond,
            )
        } else {
            configureCapsuleButton(
                index = 0,
                button = orientationButton,
                iconRes = R.drawable.ic_square_split_to_left_right,
                descriptionRes = R.string.square_split_action_switch_to_left_right,
                isActive = false,
            )
            configureCapsuleButton(
                index = 1,
                button = swapButton,
                iconRes = R.drawable.ic_square_split_swap_vert,
                descriptionRes = R.string.square_split_action_swap_top_bottom,
                isActive = false,
            )
            configureCapsuleButton(
                index = 2,
                button = thirdActionButton,
                iconRes = R.drawable.ic_square_split_video_16_9,
                descriptionRes =
                    if (isAtSecondLast) R.string.square_split_action_video_16_9_active
                    else R.string.square_split_action_video_16_9,
                isActive = isAtSecondLast,
            )
            configureCapsuleButton(
                index = 3,
                button = fourthActionButton,
                iconRes = R.drawable.ic_square_split_ratio_33_67,
                descriptionRes =
                    if (isAtSecond) R.string.square_split_action_ref_33_67_active
                    else R.string.square_split_action_ref_33_67,
                isActive = isAtSecond,
            )
        }
    }

    private fun configureCapsuleButton(
        index: Int,
        button: ImageView,
        @DrawableRes iconRes: Int,
        @StringRes descriptionRes: Int,
        isActive: Boolean,
    ) {
        val currentUiMode = resources.configuration.uiMode
        val newState = CapsuleButtonState(iconRes, descriptionRes, isActive, currentUiMode)
        val prevState = mCapsuleButtonStates[index]
        if (prevState == newState) {
            return
        }
        mCapsuleButtonStates[index] = newState

        if (prevState?.iconRes != iconRes) {
            button.setImageResource(iconRes)
        }
        if (prevState?.isActive != isActive || prevState.uiMode != currentUiMode) {
            button.setBackgroundResource(
                if (isActive) R.drawable.square_split_capsule_button_bg_active
                else R.drawable.square_split_capsule_button_bg
            )
            val tintColor =
                context.getColor(
                    if (isActive) com.android.internal.R.color.materialColorOnPrimaryContainer
                    else com.android.internal.R.color.materialColorOnSurface
                )
            button.imageTintList = ColorStateList.valueOf(tintColor)
            button.isSelected = isActive
        }
        if (prevState?.descriptionRes != descriptionRes) {
            val label = context.getString(descriptionRes)
            button.contentDescription = label
            button.tooltipText = label
        }
    }

    private fun onOrientationButtonClicked() {
        if (mIsHiding) return
        val layout = mSplitLayout ?: return
        hideImmediate()
        layout.onRequestToggleSplitOrientation()
    }

    private fun onSwapButtonClicked() {
        if (mIsHiding) return
        val layout = mSplitLayout ?: return
        hide()
        layout.onDoubleTappedDivider()
    }

    /**
     * Button 3: Left-Wide `68:32` in Left/Right split, or Top `16:9` full-width video in Top/Bottom
     * split (`secondLastSplitTarget` <-> `middleTarget`).
     */
    private fun onThirdActionButtonClicked() {
        if (mIsHiding) return
        val layout = mSplitLayout ?: return
        val snapAlgorithm = layout.mDividerSnapAlgorithm ?: return
        val middleTarget = snapAlgorithm.middleTarget ?: return
        val presetTarget = resolveSecondLastPresetTarget(snapAlgorithm) ?: middleTarget
        val position = layout.dividerPosition
        val isAtPreset =
            presetTarget !== middleTarget &&
                abs(position - presetTarget.position) <= mSnapTolerancePx
        val target = if (isAtPreset) middleTarget else presetTarget
        hide()
        layout.snapToTarget(position, target)
    }

    /**
     * Button 4: Right-Wide `32:68` in Left/Right split, or Top `33:67` reference in Top/Bottom
     * split (`secondSplitTarget` <-> `middleTarget`).
     */
    private fun onFourthActionButtonClicked() {
        if (mIsHiding) return
        val layout = mSplitLayout ?: return
        val snapAlgorithm = layout.mDividerSnapAlgorithm ?: return
        val middleTarget = snapAlgorithm.middleTarget ?: return
        val presetTarget = resolveSecondPresetTarget(snapAlgorithm) ?: middleTarget
        val position = layout.dividerPosition
        val isAtPreset =
            presetTarget !== middleTarget &&
                abs(position - presetTarget.position) <= mSnapTolerancePx
        val target = if (isAtPreset) middleTarget else presetTarget
        hide()
        layout.snapToTarget(position, target)
    }

    /** Returns the parallel-axis capsule touch width in pixels (including 12dp forgiveness halo). */
    fun getCapsuleTouchWidth(): Int {
        val layout = mSplitLayout ?: return 0
        val expectedLength =
            2 * mCapsuleMainPadding +
                CAPSULE_BUTTON_COUNT * mCapsuleButtonSize +
                (CAPSULE_BUTTON_COUNT - 1) * mCapsuleButtonGap
        val expectedWidth = if (layout.isLeftRightSplit) mCapsuleThickness else expectedLength
        return maxOf(capsuleContainer.width, expectedWidth) + 2 * mCapsuleTouchSlopPadding
    }

    /** Returns the parallel-axis capsule touch height in pixels (including 12dp forgiveness halo). */
    fun getCapsuleTouchHeight(): Int {
        val layout = mSplitLayout ?: return 0
        val expectedLength =
            2 * mCapsuleMainPadding +
                CAPSULE_BUTTON_COUNT * mCapsuleButtonSize +
                (CAPSULE_BUTTON_COUNT - 1) * mCapsuleButtonGap
        val expectedHeight = if (layout.isLeftRightSplit) expectedLength else mCapsuleThickness
        return maxOf(capsuleContainer.height, expectedHeight) + 2 * mCapsuleTouchSlopPadding
    }

    /**
     * Unions the laid-out capsule container bounds (expanded by [mCapsuleTouchSlopPadding]) in
     * [rootView] coordinates into [outRect].
     */
    fun unionCapsuleBoundsInRoot(rootView: View, outRect: Rect) {
        if (!isShowing || capsuleContainer.visibility != VISIBLE) return
        if (capsuleContainer.width <= 0 || capsuleContainer.height <= 0) return
        var offsetX = 0
        var offsetY = 0
        var current: View? = capsuleContainer
        while (current != null && current !== rootView) {
            offsetX += current.left + current.translationX.toInt()
            offsetY += current.top + current.translationY.toInt()
            current = current.parent as? View
        }
        if (current === rootView) {
            val left = (offsetX - mCapsuleTouchSlopPadding).coerceAtLeast(0)
            val top = (offsetY - mCapsuleTouchSlopPadding).coerceAtLeast(0)
            val right =
                (offsetX + capsuleContainer.width + mCapsuleTouchSlopPadding)
                    .coerceAtMost(rootView.width)
            val bottom =
                (offsetY + capsuleContainer.height + mCapsuleTouchSlopPadding)
                    .coerceAtMost(rootView.height)
            if (left < right && top < bottom) {
                outRect.union(left, top, right, bottom)
            }
        }
    }

    /** Resets the auto-hide timer when a tap lands inside the capsule forgiveness halo. */
    fun onCapsuleHaloTouch() {
        if (isShowing) {
            resetHideTimer()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isShowing || !isSquareCapsuleEnabled()) {
            mConsumingHaloTouch = false
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isTouchInside(event.x, event.y)) {
                    mConsumingHaloTouch = true
                    resetHideTimer()
                    return true
                }
                mConsumingHaloTouch = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (mConsumingHaloTouch) {
                    return true
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (mConsumingHaloTouch) {
                    mConsumingHaloTouch = false
                    resetHideTimer()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateButtonIcon(
        button: ImageView,
        target: SnapTarget,
        isPrev: Boolean,
        isLeftRightSplit: Boolean,
    ) {
        val layout = mSplitLayout ?: return
        val snapAlgorithm = layout.mDividerSnapAlgorithm
        val isDismiss =
            target === snapAlgorithm.dismissStartTarget || target === snapAlgorithm.dismissEndTarget

        if (isDismiss) {
            button.setImageResource(R.drawable.split_ic_divider_menu_close)
            button.rotation = 0f
        } else {
            button.setImageResource(R.drawable.split_ic_divider_menu_arrow)
            if (isLeftRightSplit) {
                button.rotation = (if (isPrev) 0 else 180).toFloat()
            } else {
                button.rotation = (if (isPrev) 90 else 270).toFloat()
            }
        }
    }

    /** Snaps the divider to the previous valid split target (e.g., left or top). */
    private fun snapToPrev() {
        resetHideTimer()
        val layout = mSplitLayout ?: return
        ProtoLog.d(ShellProtoLogGroup.WM_SHELL_SPLIT_SCREEN, "DividerResizeMenu: Snap to previous")
        val position = layout.dividerPosition
        val target = layout.mDividerSnapAlgorithm.snapToPrev(position)
        layout.snapToTarget(position, target)
    }

    /** Snaps the divider to the next valid split target (e.g., right or bottom). */
    private fun snapToNext() {
        resetHideTimer()
        val layout = mSplitLayout ?: return
        ProtoLog.d(ShellProtoLogGroup.WM_SHELL_SPLIT_SCREEN, "DividerResizeMenu: Snap to next")
        val position = layout.dividerPosition
        val target = layout.mDividerSnapAlgorithm.snapToNext(position)
        layout.snapToTarget(position, target)
    }

    /**
     * Checks if the given window-relative coordinates fall within the bounds of the visible menu
     * (including the 12dp touch-slop forgiveness halo in square capsule mode).
     *
     * @param x The window-relative X coordinate.
     * @param y The window-relative Y coordinate.
     * @return `true` if the touch is inside the capsule container/halo (or AOSP menu buttons).
     */
    fun isTouchInside(x: Float, y: Float): Boolean {
        if (!isShowing) return false
        if (isSquareCapsuleEnabled()) {
            return isTouchInView(capsuleContainer, x, y, mCapsuleTouchSlopPadding)
        }
        return isTouchInView(prevButton, x, y, 0) || isTouchInView(nextButton, x, y, 0)
    }

    private fun isTouchInView(view: View?, x: Float, y: Float, slopPx: Int): Boolean {
        if (view == null || view.visibility != VISIBLE) return false
        view.getGlobalVisibleRect(mTempRect)
        if (slopPx > 0) {
            mTempRect.inset(-slopPx, -slopPx)
        }
        return mTempRect.contains(x.toInt(), y.toInt())
    }

    private fun resetHideTimer() {
        removeCallbacks(mHideRunnable)
        val timeoutMs =
            if (isSquareCapsuleEnabled()) SQUARE_CAPSULE_HIDE_TIMEOUT_MS else HIDE_TIMEOUT_MS
        postDelayed(mHideRunnable, timeoutMs)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        hideImmediate()
    }

    @VisibleForTesting
    fun setVisible(visible: Boolean) {
        isShowing = visible
    }

    companion object {
        private const val CAPSULE_BUTTON_COUNT = 4
        private const val TOUCH_ANIMATION_DURATION: Long = 150
        private const val HIDE_TIMEOUT_MS: Long = 3000
        private const val SQUARE_CAPSULE_HIDE_TIMEOUT_MS: Long = 5000
    }
}
