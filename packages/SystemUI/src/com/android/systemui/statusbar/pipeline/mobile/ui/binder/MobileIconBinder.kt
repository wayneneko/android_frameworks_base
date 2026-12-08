/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.systemui.statusbar.pipeline.mobile.ui.binder

import android.annotation.ColorInt
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Space
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.settingslib.graph.SignalDrawable
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.bb10.statusbar.BB10CellularBarsDrawable
import com.android.systemui.bb10.statusbar.BB10RatTextMapper
import com.android.systemui.common.ui.binder.IconViewBinder
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.DarkIconDispatcher
import com.android.systemui.res.R
import com.android.systemui.statusbar.StatusBarIconView
import com.android.systemui.statusbar.StatusBarIconView.STATE_HIDDEN
import com.android.systemui.statusbar.core.NewStatusBarIcons
import com.android.systemui.statusbar.pipeline.mobile.domain.model.SignalIconModel
import com.android.systemui.statusbar.pipeline.mobile.ui.MobileViewLogger
import com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.LocationBasedMobileViewModel
import com.android.systemui.statusbar.pipeline.shared.ui.binder.ModernStatusBarViewBinding
import com.android.systemui.statusbar.pipeline.shared.ui.binder.ModernStatusBarViewVisibilityHelper
import com.android.systemui.util.kotlin.pairwiseBy
import kotlin.math.roundToInt
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

data class MobileIconColors(@ColorInt val tint: Int, @ColorInt val contrast: Int)

object MobileIconBinder {
    /** Binds the view to the view-model, continuing to update the former based on the latter */
    @JvmStatic
    fun bind(
        view: ViewGroup,
        viewModel: LocationBasedMobileViewModel,
        @StatusBarIconView.VisibleState initialVisibilityState: Int = STATE_HIDDEN,
        logger: MobileViewLogger,
    ): ModernStatusBarViewBinding {
        val mobileGroupView = view.requireViewById<ViewGroup>(R.id.mobile_group)
        val activityContainer = view.requireViewById<View>(R.id.inout_container)
        val activityIn = view.requireViewById<ImageView>(R.id.mobile_in)
        val activityOut = view.requireViewById<ImageView>(R.id.mobile_out)
        val networkTypeView = view.requireViewById<ImageView>(R.id.mobile_type)
        val networkTypeContainer = view.requireViewById<FrameLayout>(R.id.mobile_type_container)
        val iconView = view.requireViewById<ImageView>(R.id.mobile_signal)
        val mobileDrawable = SignalDrawable(view.context)
        val bb10CellularDrawable = BB10CellularBarsDrawable(view.context)
        fun applyRatContainerLayout(tv: TextView, isBB10: Boolean) {
            val res = view.resources
            val u = BB10RatTextMapper.resolveGridUnit(res)
            tv.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                BB10RatTextMapper.BB10_STATUS_BAR_RAT_TEXT_SIZE_U * u,
            )
            tv.translationY =
                if (isBB10) BB10RatTextMapper.resolveStatusBarRatTranslationYPx(view.context) else 0f
            (mobileGroupView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { groupLp ->
                if (isBB10) {
                    groupLp.marginStart =
                        (BB10RatTextMapper.BB10_MOBILE_CONTAINER_MARGIN_START_U * u).roundToInt()
                    groupLp.marginEnd =
                        (BB10RatTextMapper.BB10_MOBILE_CONTAINER_MARGIN_END_U * u).roundToInt()
                } else if (NewStatusBarIcons.isEnabled) {
                    groupLp.marginStart =
                        res.getDimensionPixelSize(R.dimen.status_bar_mobile_container_margin_start)
                    groupLp.marginEnd =
                        res.getDimensionPixelSize(R.dimen.status_bar_mobile_container_margin_end)
                } else {
                    groupLp.marginStart = 0
                    groupLp.marginEnd = 0
                }
            }
            iconView.layoutParams?.let { signalLp ->
                signalLp.height =
                    if (isBB10) {
                        (BB10CellularBarsDrawable.ICON_HEIGHT_U * u).roundToInt().coerceAtLeast(8)
                    } else if (NewStatusBarIcons.isEnabled) {
                        res.getDimensionPixelSize(R.dimen.status_bar_mobile_signal_size_updated)
                    } else {
                        res.getDimensionPixelSize(R.dimen.status_bar_mobile_signal_size)
                    }
            }
            (networkTypeContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (isBB10) {
                    lp.marginStart = 0
                    lp.marginEnd = (BB10RatTextMapper.BB10_RAT_TO_BARS_GAP_U * u).roundToInt()
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                } else if (NewStatusBarIcons.isEnabled) {
                    lp.marginStart = 0
                    lp.marginEnd =
                        res.getDimensionPixelSize(
                            R.dimen.status_bar_mobile_type_container_margin_end
                        )
                    lp.height =
                        res.getDimensionPixelSize(
                            R.dimen.status_bar_mobile_container_height_updated
                        )
                } else {
                    val dm = res.displayMetrics
                    lp.marginStart =
                        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 2.5f, dm).roundToInt()
                    lp.marginEnd =
                        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, dm).roundToInt()
                    lp.height = res.getDimensionPixelSize(R.dimen.status_bar_mobile_container_height)
                }
            }
        }
        val bb10RatTextView =
            (networkTypeContainer.findViewWithTag<BB10RatTextView>("bb10_rat_text")
                ?: BB10RatTextView(view.context).also { tv ->
                    tv.tag = "bb10_rat_text"
                    tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    tv.isSingleLine = true
                    tv.includeFontPadding = false
                    tv.gravity = Gravity.CENTER_VERTICAL
                    tv.visibility = GONE
                    networkTypeContainer.addView(
                        tv,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER_VERTICAL,
                        ),
                    )
                }).also { tv ->
                applyRatContainerLayout(tv, BB10UiModeRepository.globalBB10UiEnabled.value)
                tv.onConfigUpdated = {
                    applyRatContainerLayout(tv, BB10UiModeRepository.globalBB10UiEnabled.value)
                    bb10CellularDrawable.invalidateSelf()
                    networkTypeContainer.requestLayout()
                    iconView.requestLayout()
                }
            }
        val roamingView = view.requireViewById<ImageView>(R.id.mobile_roaming)
        val roamingSpace = view.requireViewById<Space>(R.id.mobile_roaming_space)
        val endSideRoamingView = view.requireViewById<ImageView>(R.id.mobile_roaming_updated)
        val dotView = view.requireViewById<StatusBarIconView>(R.id.status_bar_dot)

        view.isVisible = viewModel.isVisible.value
        iconView.isVisible = true

        // TODO(b/238425913): We should log this visibility state.
        @StatusBarIconView.VisibleState
        val visibilityState: MutableStateFlow<Int> = MutableStateFlow(initialVisibilityState)

        val iconTint: MutableStateFlow<MobileIconColors> =
            MutableStateFlow(
                MobileIconColors(
                    tint = DarkIconDispatcher.DEFAULT_ICON_TINT,
                    contrast = DarkIconDispatcher.DEFAULT_INVERSE_ICON_TINT,
                )
            )
        val decorTint: MutableStateFlow<Int> = MutableStateFlow(viewModel.defaultColor)

        var isCollecting = false

        view.repeatWhenAttached {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.CREATED) {
                    // isVisible controls the visibility state of the outer group, and thus it needs
                    // to run in the CREATED lifecycle so it can continue to watch while invisible
                    // See (b/291031862) for details
                    launch {
                        viewModel.isVisible.collect { isVisible ->
                            viewModel.verboseLogger?.logBinderReceivedVisibility(
                                view,
                                viewModel.subscriptionId,
                                isVisible,
                            )
                            view.isVisible = isVisible
                            // [StatusIconContainer] can get out of sync sometimes. Make sure to
                            // request another layout when this changes.
                            view.requestLayout()
                        }
                    }
                }
            }

            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    logger.logCollectionStarted(view, viewModel)
                    isCollecting = true

                    launch {
                        visibilityState.collect { state ->
                            ModernStatusBarViewVisibilityHelper.setVisibilityState(
                                state,
                                mobileGroupView,
                                dotView,
                            )

                            view.requestLayout()
                        }
                    }

                    val isBB10Flow = BB10UiModeRepository.globalBB10UiEnabled

                    // Set the icon for the triangle (or BB10 stepped vertical bars)
                    launch {
                        combine(viewModel.icon, isBB10Flow) { icon, isBB10 -> icon to isBB10 }
                            .pairwiseBy(initialValue = null) { oldPair, newPair ->
                                val oldIcon = oldPair?.first
                                val oldBB10 = oldPair?.second
                                val (newIcon, newBB10) = newPair
                                // Make sure we requestLayout if the number of levels or style changes
                                val shouldRequestLayout =
                                    when {
                                        oldIcon == null -> true
                                        oldBB10 != newBB10 -> true
                                        oldIcon::class != newIcon::class &&
                                            (oldIcon is SignalIconModel.Satellite ||
                                                newIcon is SignalIconModel.Satellite) -> true
                                        oldIcon is SignalIconModel.CellularTypeIconModel &&
                                            newIcon is SignalIconModel.CellularTypeIconModel -> {
                                            oldIcon.numberOfLevels != newIcon.numberOfLevels
                                        }
                                        else -> false
                                    }
                                Triple(shouldRequestLayout, newIcon, newBB10)
                            }
                            .collect { (shouldRequestLayout, newIcon, isBB10) ->
                                if (newIcon is SignalIconModel.CellularTypeIconModel) {
                                    if (isBB10) {
                                        bb10CellularDrawable.setSignalState(
                                            newIcon.level,
                                            newIcon.numberOfLevels,
                                        )
                                        bb10CellularDrawable.setTint(iconTint.value.tint)
                                        iconView.setImageDrawable(bb10CellularDrawable)
                                    } else {
                                        val packedSignalDrawableState =
                                            newIcon.toSignalDrawableState()
                                        viewModel.verboseLogger
                                            ?.logBinderReceivedSignalCellularTypeIcon(
                                                parentView = view,
                                                subId = viewModel.subscriptionId,
                                                icon = newIcon,
                                                packedSignalDrawableState =
                                                    packedSignalDrawableState,
                                                shouldRequestLayout = shouldRequestLayout,
                                            )
                                        iconView.setImageDrawable(mobileDrawable)
                                        mobileDrawable.level = packedSignalDrawableState
                                        viewModel.verboseLogger?.logBinderSignalIconResult(
                                            parentView = view,
                                            subId = viewModel.subscriptionId,
                                            unpackedLevel = mobileDrawable.unpackLevel(),
                                        )
                                    }
                                } else if (newIcon is SignalIconModel.Satellite) {
                                    viewModel.verboseLogger?.logBinderReceivedSignalSatelliteIcon(
                                        parentView = view,
                                        subId = viewModel.subscriptionId,
                                        icon = newIcon,
                                    )
                                    IconViewBinder.bind(newIcon.icon, iconView)
                                }

                                if (shouldRequestLayout) {
                                    applyRatContainerLayout(bb10RatTextView, isBB10)
                                    iconView.requestLayout()
                                }
                            }
                    }

                    launch {
                        viewModel.contentDescription.distinctUntilChanged().collect {
                            MobileContentDescriptionViewBinder.bind(it, view)
                        }
                    }

                    // Set the network type icon (or clean compact BB10 RAT text)
                    launch {
                        combine(
                                viewModel.networkTypeIcon.distinctUntilChanged(),
                                isBB10Flow,
                            ) { dataTypeId, isBB10 ->
                                dataTypeId to isBB10
                            }
                            .collect { (dataTypeId, isBB10) ->
                                viewModel.verboseLogger?.logBinderReceivedNetworkTypeIcon(
                                    view,
                                    viewModel.subscriptionId,
                                    dataTypeId,
                                )
                                val prevVis = networkTypeContainer.visibility
                                applyRatContainerLayout(bb10RatTextView, isBB10)
                                if (dataTypeId == null) {
                                    networkTypeView.visibility = GONE
                                    bb10RatTextView.visibility = GONE
                                    networkTypeContainer.visibility = GONE
                                } else if (isBB10) {
                                    val ratText =
                                        BB10RatTextMapper.resolveRatText(dataTypeId, view.resources)
                                    if (ratText != null) {
                                        bb10RatTextView.text = ratText
                                        bb10RatTextView.setTextColor(iconTint.value.tint)
                                        bb10RatTextView.visibility = VISIBLE
                                        networkTypeView.visibility = GONE
                                    } else {
                                        bb10RatTextView.visibility = GONE
                                        IconViewBinder.bind(dataTypeId, networkTypeView)
                                        networkTypeView.visibility = VISIBLE
                                    }
                                    networkTypeContainer.visibility = VISIBLE
                                } else {
                                    bb10RatTextView.visibility = GONE
                                    IconViewBinder.bind(dataTypeId, networkTypeView)
                                    networkTypeView.visibility = VISIBLE
                                    networkTypeContainer.visibility = VISIBLE
                                }

                                networkTypeContainer.requestLayout()
                                if (prevVis != networkTypeContainer.visibility || isBB10) {
                                    view.requestLayout()
                                }
                            }
                    }

                    // Set the network type background
                    launch {
                        combine(viewModel.networkTypeBackground, isBB10Flow) { bg, isBB10 ->
                                bg to isBB10
                            }
                            .collect { (background, isBB10) ->
                                val effectiveBg = if (isBB10) null else background
                                networkTypeContainer.setBackgroundResource(effectiveBg?.resId ?: 0)

                                // Tint will invert when this bit changes
                                if (effectiveBg?.resId != null) {
                                    networkTypeContainer.backgroundTintList =
                                        ColorStateList.valueOf(iconTint.value.tint)
                                    networkTypeView.imageTintList =
                                        ColorStateList.valueOf(iconTint.value.contrast)
                                } else {
                                    networkTypeView.imageTintList =
                                        ColorStateList.valueOf(iconTint.value.tint)
                                }
                            }
                    }

                    // Set the roaming indicator
                    launch {
                        viewModel.roaming.distinctUntilChanged().collect { isRoaming ->
                            if (NewStatusBarIcons.isEnabled) {
                                endSideRoamingView.isVisible = isRoaming
                            } else {
                                roamingView.isVisible = isRoaming
                                roamingSpace.isVisible = isRoaming
                            }
                        }
                    }

                    // Set the activity indicators (hidden in BB10 mode)
                    launch {
                        combine(viewModel.activityInVisible, isBB10Flow) { visible, isBB10 ->
                                visible && !isBB10
                            }
                            .collect { activityIn.isVisible = it }
                    }

                    launch {
                        combine(viewModel.activityOutVisible, isBB10Flow) { visible, isBB10 ->
                                visible && !isBB10
                            }
                            .collect { activityOut.isVisible = it }
                    }

                    launch {
                        combine(viewModel.activityContainerVisible, isBB10Flow) { visible, isBB10 ->
                                visible && !isBB10
                            }
                            .collect { activityContainer.isVisible = it }
                    }

                    // Set the tint
                    launch {
                        combine(iconTint, isBB10Flow) { colors, isBB10 -> colors to isBB10 }
                            .collect { (colors, isBB10) ->
                                val tint = ColorStateList.valueOf(colors.tint)
                                val contrast = ColorStateList.valueOf(colors.contrast)

                                iconView.imageTintList = tint
                                bb10CellularDrawable.setTint(colors.tint)
                                bb10RatTextView.setTextColor(colors.tint)

                                // If the bg is visible, tint it and use the contrast for the fg
                                if (!isBB10 && viewModel.networkTypeBackground.value != null) {
                                    networkTypeContainer.backgroundTintList = tint
                                    networkTypeView.imageTintList = contrast
                                } else {
                                    networkTypeView.imageTintList = tint
                                }

                                roamingView.imageTintList = tint
                                endSideRoamingView.imageTintList = tint
                                activityIn.imageTintList = tint
                                activityOut.imageTintList = tint
                                dotView.setDecorColor(colors.tint)
                            }
                    }

                    launch { decorTint.collect { tint -> dotView.setDecorColor(tint) } }

                    try {
                        awaitCancellation()
                    } finally {
                        isCollecting = false
                        logger.logCollectionStopped(view, viewModel)
                    }
                }
            }
        }

        return object : ModernStatusBarViewBinding {
            override fun getShouldIconBeVisible(): Boolean {
                return viewModel.isVisible.value
            }

            override fun onVisibilityStateChanged(@StatusBarIconView.VisibleState state: Int) {
                visibilityState.value = state
            }

            override fun onIconTintChanged(newTint: Int, contrastTint: Int) {
                iconTint.value = MobileIconColors(tint = newTint, contrast = contrastTint)
            }

            override fun onDecorTintChanged(newTint: Int) {
                decorTint.value = newTint
            }

            override fun isCollecting(): Boolean {
                return isCollecting
            }
        }
    }
}

private class BB10RatTextView(context: Context) : TextView(context) {
    var onConfigUpdated: (() -> Unit)? = null

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        onConfigUpdated?.invoke()
    }
}
