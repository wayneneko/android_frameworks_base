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

package com.android.systemui.statusbar.pipeline.shared.ui.composable

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement.spacedBy
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.android.systemui.common.ui.compose.load
import com.android.systemui.res.R
import com.android.systemui.statusbar.pipeline.mobile.ui.model.DualSim
import com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.StackedMobileIconViewModel
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.BarBaseHeightFiveBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.BarBaseHeightFourBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.BarsLevelIncrementSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.BarsVerticalPaddingSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.ExclamationCutoutRadiusSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.ExclamationDiameterSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.ExclamationHeightSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.ExclamationHorizontalOffset
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.ExclamationVerticalSpacing
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.HorizontalPaddingFiveBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.HorizontalPaddingFourBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.IconHeightSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.IconPaddingSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.IconSpacingSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.IconWidthFiveBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.IconWidthFourBarsSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.RatIndicatorPaddingSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.RoamingIconHeightSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.RoamingIconPaddingTopSp
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIconDimensions.SecondaryBarHeightSp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The dual sim icon that shows both connections stacked vertically with the active connection on
 * top
 */
@Composable
fun StackedMobileIcon(viewModel: StackedMobileIconViewModel, modifier: Modifier = Modifier) {
    val dualSim = viewModel.dualSim ?: return

    val isBB10 by BB10UiModeRepository.globalBB10UiEnabled.collectAsStateWithLifecycle()
    val contentColor = LocalContentColor.current
    val density = LocalDensity.current
    val baseContext = LocalContext.current
    val u = BB10RatTextMapper.resolveGridUnit(baseContext.resources)
    val ratTranslationYPx =
        if (isBB10) BB10RatTextMapper.resolveStatusBarRatTranslationYPx(baseContext) else 0f
    val rowModifier =
        if (isBB10) {
            modifier.padding(
                start =
                    with(density) {
                        (BB10RatTextMapper.BB10_MOBILE_CONTAINER_MARGIN_START_U * u).toDp()
                    },
                end =
                    with(density) {
                        (BB10RatTextMapper.BB10_MOBILE_CONTAINER_MARGIN_END_U * u).toDp()
                    },
            )
        } else {
            val padding = with(density) { IconPaddingSp.toDp() }
            modifier.padding(horizontal = padding)
        }
    val horizontalArrangement =
        if (isBB10) {
            spacedBy(with(density) { (BB10RatTextMapper.BB10_RAT_TO_BARS_GAP_U * u).toDp() })
        } else {
            with(density) { spacedBy(IconSpacingSp.toDp()) }
        }

    Row(
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically,
        modifier = rowModifier,
    ) {
        if (!isBB10 && viewModel.activityContainerVisible) {
            ActivityIndicators(
                isActivityInVisible = viewModel.activityInVisible,
                isActivityOutVisible = viewModel.activityOutVisible,
                color = contentColor,
            )
        }

        viewModel.networkTypeIcon?.let {
            // Provide the RAT context needed for the resource overlays
            val ratContext = viewModel.mobileContext ?: baseContext
            val bb10RatText =
                if (isBB10) BB10RatTextMapper.resolveRatText(it, ratContext.resources) else null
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
                CompositionLocalProvider(LocalContext provides ratContext) {
                    val height = with(LocalDensity.current) { IconHeightSp.toDp() }
                    val paddingEnd = with(LocalDensity.current) { RatIndicatorPaddingSp.toDp() }
                    Image(
                        painter = painterResource(it.resId),
                        contentDescription = it.contentDescription?.load(),
                        modifier = Modifier.height(height).padding(end = paddingEnd),
                        colorFilter = ColorFilter.tint(contentColor, BlendMode.SrcIn),
                        contentScale = ContentScale.FillHeight,
                    )
                }
            }
        }

        if (isBB10) {
            BB10StackedMobileSignalBars(
                dualSim = dualSim,
                color = contentColor,
                u = u,
                contentDescription = viewModel.contentDescription,
            )
        } else {
            StackedMobileIcon(
                viewModel = dualSim,
                color = contentColor,
                contentDescription = viewModel.contentDescription,
            )
        }

        if (viewModel.roaming) {
            val height = with(LocalDensity.current) { RoamingIconHeightSp.toDp() }
            val paddingTop = with(LocalDensity.current) { RoamingIconPaddingTopSp.toDp() }
            Image(
                painter = painterResource(R.drawable.stat_sys_roaming_updated),
                contentDescription = stringResource(R.string.data_connection_roaming),
                modifier = Modifier.height(height).offset(y = paddingTop),
                colorFilter = ColorFilter.tint(contentColor, BlendMode.SrcIn),
                contentScale = ContentScale.FillHeight,
            )
        }
    }
}

@Composable
private fun BB10StackedMobileSignalBars(
    dualSim: DualSim,
    color: Color,
    u: Float,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val numberOfBars =
        (max(dualSim.primary.numberOfLevels, dualSim.secondary.numberOfLevels) - 1).coerceIn(4, 5)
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

    val widthDp = with(density) { widthPx.toDp() }
    val heightDp = with(density) { heightPx.toDp() }

    Canvas(
        modifier
            .width(widthDp)
            .height(heightDp)
            .semantics { contentDescription?.let { this.contentDescription = it } }
    ) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        val padBottomPx =
            (BB10CellularBarsDrawable.VERTICAL_BOTTOM_PAD_U * u).roundToInt().coerceAtLeast(1)
        val padTopPx =
            (BB10CellularBarsDrawable.VERTICAL_TOP_PAD_U * u).roundToInt().coerceAtLeast(1)
        val secondaryHeightPx = (3.5f * u).roundToInt().coerceAtLeast(2)
        val tierGapPx = (2f * u).roundToInt().coerceAtLeast(1)

        val secondaryBottomY = heightPx - padBottomPx
        val secondaryTopY = (secondaryBottomY - secondaryHeightPx).coerceAtLeast(padTopPx)
        val primaryBottomY = (secondaryTopY - tierGapPx).coerceAtLeast(padTopPx + 4)
        val primaryMaxHeight = (primaryBottomY - padTopPx).coerceAtLeast(4)
        val primaryMinHeight = (primaryMaxHeight * 0.30f).roundToInt().coerceAtLeast(2)

        val corner = CornerRadius(BB10CellularBarsDrawable.CORNER_RADIUS_U * u)
        val inactiveColor = color.copy(alpha = BB10CellularBarsDrawable.UNFILLED_ALPHA)
        val primaryBarsCount = (dualSim.primary.numberOfLevels - 1).coerceIn(1, numberOfBars)
        val secondaryBarsCount = (dualSim.secondary.numberOfLevels - 1).coerceIn(1, numberOfBars)

        scale(if (rtl) -1f else 1f, 1f) {
            for (i in 0 until numberOfBars) {
                val barIndex1 = i + 1
                val left = (padXPx + i * (barWidthPx + gapPx)).toFloat()

                if (barIndex1 <= secondaryBarsCount) {
                    drawRoundRect(
                        color = if (dualSim.secondary.level >= barIndex1) color else inactiveColor,
                        topLeft = Offset(left, secondaryTopY.toFloat()),
                        size = Size(barWidthPx.toFloat(), secondaryHeightPx.toFloat()),
                        cornerRadius = corner,
                    )
                }

                if (barIndex1 <= primaryBarsCount) {
                    val barH =
                        if (i == numberOfBars - 1) {
                            primaryMaxHeight
                        } else {
                            (primaryMinHeight +
                                    (primaryMaxHeight - primaryMinHeight) *
                                        (i.toFloat() / (numberOfBars - 1).toFloat()))
                                .roundToInt()
                                .coerceIn(primaryMinHeight, primaryMaxHeight)
                        }
                    val top = (primaryBottomY - barH).toFloat()
                    drawRoundRect(
                        color = if (dualSim.primary.level >= barIndex1) color else inactiveColor,
                        topLeft = Offset(left, top),
                        size = Size(barWidthPx.toFloat(), barH.toFloat()),
                        cornerRadius = corner,
                    )
                }
            }
        }
    }
}

@Composable
private fun StackedMobileIcon(
    viewModel: DualSim,
    color: Color,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    // Removing 1 to get the real number of bars
    val numberOfBars = max(viewModel.primary.numberOfLevels, viewModel.secondary.numberOfLevels) - 1
    val dimensions = if (numberOfBars == 5) FiveBarsDimensions else FourBarsDimensions
    val iconSize =
        with(LocalDensity.current) { dimensions.totalWidth.toDp() to IconHeightSp.toDp() }

    Canvas(
        modifier
            .width(iconSize.first)
            .height(iconSize.second)
            .semantics { contentDescription?.let { this.contentDescription = it } }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    ) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        scale(if (rtl) -1f else 1f, 1f) {
            val verticalPaddingPx = BarsVerticalPaddingSp.roundToPx()
            val horizontalPaddingPx = dimensions.barsHorizontalPadding.roundToPx()
            val totalPaddingWidthPx = horizontalPaddingPx * (numberOfBars - 1)

            val barWidthPx = (size.width - totalPaddingWidthPx) / numberOfBars
            val dotHeightPx = SecondaryBarHeightSp.toPx()
            val baseBarHeightPx = dimensions.barBaseHeight.toPx()

            var xOffsetPx = 0f
            for (bar in 1..numberOfBars) {
                // Bottom dots representing secondary sim
                val dotYOffsetPx = size.height - dotHeightPx
                if (bar <= viewModel.secondary.numberOfLevels) {
                    drawMobileIconBar(
                        level = viewModel.secondary.level,
                        bar = bar,
                        topLeft = Offset(xOffsetPx, dotYOffsetPx),
                        size = Size(barWidthPx, dotHeightPx),
                        activeColor = color,
                    )
                }

                // Top bars representing primary sim
                if (bar <= viewModel.primary.numberOfLevels) {
                    val barHeightPx = baseBarHeightPx + (BarsLevelIncrementSp.toPx() * (bar - 1))
                    val barYOffsetPx = dotYOffsetPx - verticalPaddingPx - barHeightPx
                    drawMobileIconBar(
                        level = viewModel.primary.level,
                        bar = bar,
                        topLeft = Offset(xOffsetPx, barYOffsetPx),
                        size = Size(barWidthPx, barHeightPx),
                        activeColor = color,
                    )
                }

                xOffsetPx += barWidthPx + horizontalPaddingPx
            }

            if (viewModel.primary.showExclamationMark) {
                drawExclamationCutout(color)
            }
        }
    }
}

private fun DrawScope.drawMobileIconBar(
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

private fun DrawScope.drawExclamationCutout(color: Color) {
    // Exclamation mark is bottom aligned with the canvas
    val exclamationDiameterPx = ExclamationDiameterSp.toPx()
    val exclamationRadiusPx = ExclamationDiameterSp.toPx() / 2
    val exclamationTotalHeight =
        ExclamationHeightSp.toPx() + ExclamationVerticalSpacing.toPx() + exclamationDiameterPx
    val exclamationDotCenter =
        Offset(size.width - ExclamationHorizontalOffset.toPx(), size.height - exclamationRadiusPx)
    val exclamationMarkTopLeft =
        Offset(exclamationDotCenter.x - exclamationRadiusPx, size.height - exclamationTotalHeight)
    val exclamationCornerRadius = CornerRadius(exclamationRadiusPx)
    val cutoutCenter = Offset(exclamationDotCenter.x, size.height - (exclamationTotalHeight / 2))

    // Transparent cutout
    drawCircle(
        color = Color.Transparent,
        radius = ExclamationCutoutRadiusSp.toPx(),
        center = cutoutCenter,
        blendMode = BlendMode.SrcIn,
    )

    // Top bar for the exclamation mark
    drawRoundRect(
        color = color,
        topLeft = exclamationMarkTopLeft,
        size = Size(exclamationDiameterPx, ExclamationHeightSp.toPx()),
        cornerRadius = exclamationCornerRadius,
    )

    // Bottom circle for the exclamation mark
    drawCircle(color = color, center = exclamationDotCenter, radius = exclamationRadiusPx)
}

private abstract class BarsDependentDimensions(
    val totalWidth: TextUnit,
    val barsHorizontalPadding: TextUnit,
    val barBaseHeight: TextUnit,
)

private object FourBarsDimensions :
    BarsDependentDimensions(
        IconWidthFourBarsSp,
        HorizontalPaddingFourBarsSp,
        BarBaseHeightFourBarsSp,
    )

private object FiveBarsDimensions :
    BarsDependentDimensions(
        IconWidthFiveBarsSp,
        HorizontalPaddingFiveBarsSp,
        BarBaseHeightFiveBarsSp,
    )

private object StackedMobileIconDimensions {
    // Common dimensions
    val IconHeightSp = 12.sp
    val IconPaddingSp = 4.sp
    val IconSpacingSp = 2.sp
    val BarsVerticalPaddingSp = 1.5.sp
    val BarsLevelIncrementSp = 1.sp
    val SecondaryBarHeightSp = 3.sp
    val RatIndicatorPaddingSp = 4.sp // 6.sp total between RAT and bars
    val RoamingIconHeightSp = 10.sp
    val RoamingIconPaddingTopSp = 1.sp

    // Exclamation cutout dimensions
    val ExclamationCutoutRadiusSp = 5.sp
    val ExclamationDiameterSp = 1.5.sp
    val ExclamationHeightSp = 4.5.sp
    val ExclamationVerticalSpacing = 1.sp
    val ExclamationHorizontalOffset = 1.sp

    // Dimensions dependant on the number of total bars
    val IconWidthFiveBarsSp = 18.5.sp
    val IconWidthFourBarsSp = 16.sp
    val HorizontalPaddingFiveBarsSp = 1.5.sp
    val HorizontalPaddingFourBarsSp = 2.sp
    val BarBaseHeightFiveBarsSp = 3.5.sp
    val BarBaseHeightFourBarsSp = 4.5.sp
}
