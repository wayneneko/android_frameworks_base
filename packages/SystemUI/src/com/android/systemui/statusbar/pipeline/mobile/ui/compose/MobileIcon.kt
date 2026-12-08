/*
 * Copyright (C) 2025 The Android Open Source Project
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

package com.android.systemui.statusbar.pipeline.mobile.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.bb10.statusbar.BB10CellularBarsDrawable
import com.android.systemui.bb10.statusbar.BB10RatTextMapper
import com.android.systemui.common.ui.compose.Icon
import com.android.systemui.common.ui.compose.load
import com.android.systemui.res.R
import com.android.systemui.statusbar.pipeline.mobile.domain.model.SignalIconModel
import com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MobileIconState
import com.android.systemui.statusbar.pipeline.shared.ui.composable.ActivityIndicators
import kotlin.math.roundToInt

/** Composable for displaying a single mobile icon. */
@Composable
fun MobileIcon(state: MobileIconState, modifier: Modifier = Modifier) {
    val isVisible = state.isVisible

    if (!isVisible) return

    val iconModel = state.icon
    val contentDescription = state.contentDescription
    val context = LocalContext.current

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier.semantics {
                contentDescription?.let {
                    this.contentDescription = it.loadContentDescription(context)
                }
            },
    ) {
        when (iconModel) {
            is SignalIconModel.CellularTypeIconModel ->
                MobileIcon(state = state, iconModel = iconModel)
            is SignalIconModel.Satellite -> {
                Icon(iconModel.icon)
            }
        }
    }
}

@Composable
private fun MobileIcon(state: MobileIconState, iconModel: SignalIconModel.CellularTypeIconModel) {
    val isBB10 by BB10UiModeRepository.globalBB10UiEnabled.collectAsStateWithLifecycle()
    val networkTypeIcon = state.networkTypeIcon
    val roaming = state.roaming
    val activityInVisible = state.activityInVisible
    val activityOutVisible = state.activityOutVisible
    val activityContainerVisible = state.activityContainerVisible
    val contentColor = LocalContentColor.current
    val density = LocalDensity.current
    val baseContext = LocalContext.current
    val resources = baseContext.resources
    val u = BB10RatTextMapper.resolveGridUnit(resources)
    val ratTranslationYPx =
        if (isBB10) BB10RatTextMapper.resolveStatusBarRatTranslationYPx(baseContext) else 0f
    val spacing =
        if (isBB10) {
            with(density) { (BB10RatTextMapper.BB10_RAT_TO_BARS_GAP_U * u).toDp() }
        } else {
            with(density) { MobileIconDimensions.IconSpacingSp.toDp() }
        }

    if (!isBB10 && activityContainerVisible) {
        Column {
            ActivityIndicators(
                isActivityInVisible = activityInVisible,
                isActivityOutVisible = activityOutVisible,
                color = contentColor,
            )
        }
    }

    networkTypeIcon?.let { networkIcon ->
        val bb10RatText =
            if (isBB10) BB10RatTextMapper.resolveRatText(networkIcon, resources) else null
        if (bb10RatText != null) {
            Text(
                text = bb10RatText,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.graphicsLayer { translationY = ratTranslationYPx },
                style =
                    TextStyle(
                        fontSize =
                            with(density) {
                                (BB10RatTextMapper.BB10_STATUS_BAR_RAT_TEXT_SIZE_U * u).toSp()
                            },
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.SansSerif,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
            )
        } else {
            val height = with(density) { MobileIconDimensions.IconHeightSp.toDp() }
            Box(modifier = Modifier.height(height), contentAlignment = Alignment.Center) {
                Image(
                    painter = painterResource(networkIcon.resId),
                    contentDescription = networkIcon.contentDescription?.load(),
                    modifier = Modifier.height(height),
                    colorFilter = ColorFilter.tint(contentColor, BlendMode.SrcIn),
                    contentScale = ContentScale.FillHeight,
                )
            }
        }
    }

    if (!isBB10 || networkTypeIcon != null) {
        Spacer(Modifier.size(spacing))
    }

    if (isBB10) {
        BB10MobileSignalIcon(viewModel = iconModel, color = contentColor, u = u)
    } else {
        MobileSignalIcon(viewModel = iconModel, color = contentColor)
    }

    if (roaming) {
        Spacer(Modifier.size(spacing))

        val height = with(LocalDensity.current) { MobileIconDimensions.RoamingIconHeightSp.toDp() }
        val paddingTop =
            with(LocalDensity.current) { MobileIconDimensions.RoamingIconPaddingTopSp.toDp() }
        Image(
            painter = painterResource(R.drawable.stat_sys_roaming_updated),
            contentDescription = stringResource(R.string.data_connection_roaming),
            modifier = Modifier.height(height).offset(y = paddingTop),
            colorFilter = ColorFilter.tint(contentColor, BlendMode.SrcIn),
            contentScale = ContentScale.FillHeight,
        )
    }
}

/** Composable for rendering crisp integer-snapped BB10 mobile signal bars */
@Composable
private fun BB10MobileSignalIcon(
    viewModel: SignalIconModel.CellularTypeIconModel,
    color: Color,
    u: Float,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val numberOfBars = (viewModel.numberOfLevels - 1).coerceIn(4, 5)
    val barWidthPx =
        ((if (numberOfBars >= 5) {
                BB10CellularBarsDrawable.FIVE_BAR_WIDTH_U
            } else {
                BB10CellularBarsDrawable.FOUR_BAR_WIDTH_U
            }) * u)
            .roundToInt()
            .coerceAtLeast(2)
    val gapPx = (BB10CellularBarsDrawable.BAR_GAP_U * u).roundToInt().coerceAtLeast(1)
    val padXPx = (BB10CellularBarsDrawable.HORIZONTAL_PAD_U * u).roundToInt().coerceAtLeast(0)
    val heightPx = (BB10CellularBarsDrawable.ICON_HEIGHT_U * u).roundToInt().coerceAtLeast(8)
    val widthPx = numberOfBars * barWidthPx + (numberOfBars - 1) * gapPx + padXPx * 2

    val width = with(density) { widthPx.toDp() }
    val height = with(density) { heightPx.toDp() }

    Canvas(modifier.width(width).height(height)) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        val padBottom =
            (BB10CellularBarsDrawable.VERTICAL_BOTTOM_PAD_U * u).roundToInt().coerceAtLeast(1)
        val padTop =
            (BB10CellularBarsDrawable.VERTICAL_TOP_PAD_U * u).roundToInt().coerceAtLeast(1)
        val availHeight = (heightPx - padTop - padBottom).coerceAtLeast(4)
        val bottomY = (heightPx - padBottom).toFloat()
        val minBarHeight =
            (availHeight *
                    if (numberOfBars >= 5) {
                        BB10CellularBarsDrawable.FIVE_BAR_MIN_FRACTION
                    } else {
                        BB10CellularBarsDrawable.FOUR_BAR_MIN_FRACTION
                    })
                .roundToInt()
                .coerceAtLeast(2)
        val corner = CornerRadius(BB10CellularBarsDrawable.CORNER_RADIUS_U * u)
        val inactiveColor = color.copy(alpha = BB10CellularBarsDrawable.UNFILLED_ALPHA)

        scale(if (rtl) -1f else 1f, 1f) {
            for (i in 0 until numberOfBars) {
                val barHeight =
                    if (i == numberOfBars - 1) {
                        availHeight
                    } else {
                        (minBarHeight +
                                (availHeight - minBarHeight) *
                                    (i.toFloat() / (numberOfBars - 1).toFloat()))
                            .roundToInt()
                            .coerceIn(minBarHeight, availHeight)
                    }
                val left = (padXPx + i * (barWidthPx + gapPx)).toFloat()
                val top = bottomY - barHeight.toFloat()
                drawRoundRect(
                    color = if (i < viewModel.level) color else inactiveColor,
                    topLeft = Offset(left, top),
                    size = Size(barWidthPx.toFloat(), barHeight.toFloat()),
                    cornerRadius = corner,
                )
            }
        }
    }
}

/** Composable for rendering the mobile signal strength */
@Composable
private fun MobileSignalIcon(
    viewModel: SignalIconModel.CellularTypeIconModel,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val height = with(LocalDensity.current) { MobileIconDimensions.IconHeightSp.toDp() }

    val numberOfBars = viewModel.numberOfLevels - 1
    val dimensions =
        if (numberOfBars == 5) mobileSignalFiveBarsDimensions else mobileSignalFourBarsDimensions
    val width = with(LocalDensity.current) { dimensions.totalWidth.toDp() }

    Canvas(
        modifier.width(width).height(height).graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        }
    ) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        scale(if (rtl) -1f else 1f, 1f) {
            val horizontalPaddingPx = dimensions.barsHorizontalPadding.roundToPx()
            val totalPaddingWidthPx = horizontalPaddingPx * (numberOfBars - 1)
            val barWidthPx = (size.width - totalPaddingWidthPx) / numberOfBars
            val baseBarHeightPx = dimensions.barBaseHeight.toPx()
            val levelIncrementPx = dimensions.barsLevelIncrement.toPx()

            var xOffsetPx = 0f
            for (bar in 1..numberOfBars) {
                val barHeightPx = baseBarHeightPx + (levelIncrementPx * (bar - 1))
                val barYOffsetPx = size.height - barHeightPx

                drawMobileSignalBar(
                    level = viewModel.level,
                    bar = bar,
                    topLeft = Offset(xOffsetPx, barYOffsetPx),
                    size = Size(barWidthPx, barHeightPx),
                    activeColor = color,
                )

                xOffsetPx += barWidthPx + horizontalPaddingPx
            }

            // Draw exclamation mark if needed
            if (viewModel.showExclamationMark) {
                drawSignalExclamationCutout(color)
            }
        }
    }
}

private fun DrawScope.drawMobileSignalBar(
    level: Int,
    bar: Int,
    topLeft: Offset,
    size: Size,
    activeColor: Color,
    inactiveColor: Color = activeColor.copy(alpha = .3f),
    cornerRadius: CornerRadius = CornerRadius(size.width / 2),
) {
    drawRoundRect(
        color = if (level >= bar) activeColor else inactiveColor,
        topLeft = topLeft,
        size = size,
        cornerRadius = cornerRadius,
    )
}

private fun DrawScope.drawSignalExclamationCutout(color: Color) {
    // Exclamation mark dimensions
    val exclamationDiameterPx = MobileSignalDimensions.ExclamationDiameterSp.toPx()
    val exclamationRadiusPx = exclamationDiameterPx / 2
    val exclamationHeightPx = MobileSignalDimensions.ExclamationHeightSp.toPx()
    val exclamationVerticalSpacingPx = MobileSignalDimensions.ExclamationVerticalSpacing.toPx()
    val exclamationTotalHeight =
        exclamationHeightPx + exclamationVerticalSpacingPx + exclamationDiameterPx
    val exclamationHorizontalOffsetPx = MobileSignalDimensions.ExclamationHorizontalOffset.toPx()

    // Position exclamation mark bottom-aligned with canvas
    val exclamationDotCenter =
        Offset(size.width - exclamationHorizontalOffsetPx, size.height - exclamationRadiusPx)
    val exclamationMarkTopLeft =
        Offset(exclamationDotCenter.x - exclamationRadiusPx, size.height - exclamationTotalHeight)
    val exclamationCornerRadius = CornerRadius(exclamationRadiusPx)
    val cutoutCenter = Offset(exclamationDotCenter.x, size.height - (exclamationTotalHeight / 2))

    // Transparent cutout
    drawCircle(
        color = Color.Transparent,
        radius = MobileSignalDimensions.ExclamationCutoutRadiusSp.toPx(),
        center = cutoutCenter,
        blendMode = BlendMode.SrcIn,
    )

    // Top bar for the exclamation mark
    drawRoundRect(
        color = color,
        topLeft = exclamationMarkTopLeft,
        size = Size(exclamationDiameterPx, exclamationHeightPx),
        cornerRadius = exclamationCornerRadius,
    )

    // Bottom circle for the exclamation mark
    drawCircle(color = color, center = exclamationDotCenter, radius = exclamationRadiusPx)
}

// Dimension class for mobile signal icon
private data class MobileSignalBarsDimensions(
    val totalWidth: TextUnit,
    val barsHorizontalPadding: TextUnit,
    val barBaseHeight: TextUnit,
    val barsLevelIncrement: TextUnit,
)

private val mobileSignalFourBarsDimensions =
    MobileSignalBarsDimensions(
        totalWidth = 17.sp,
        barsHorizontalPadding = 2.sp,
        barBaseHeight = 6.sp,
        barsLevelIncrement = 2.sp,
    )

private val mobileSignalFiveBarsDimensions =
    MobileSignalBarsDimensions(
        totalWidth = 18.5.sp,
        barsHorizontalPadding = 1.5.sp,
        barBaseHeight = 4.5.sp,
        barsLevelIncrement = 1.75.sp,
    )

private object MobileSignalDimensions {
    val ExclamationCutoutRadiusSp = 5.sp
    val ExclamationDiameterSp = 1.5.sp
    val ExclamationHeightSp = 4.5.sp
    val ExclamationVerticalSpacing = 1.sp
    val ExclamationHorizontalOffset = 1.sp
}

private object MobileIconDimensions {
    val IconHeightSp = 12.sp
    val IconSpacingSp = 2.sp
    val RoamingIconHeightSp = 10.sp
    val RoamingIconPaddingTopSp = 1.sp
}
