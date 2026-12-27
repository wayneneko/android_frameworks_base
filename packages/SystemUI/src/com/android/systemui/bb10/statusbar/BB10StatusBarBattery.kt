/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.statusbar

import android.graphics.Rect
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.bb10.BB10PeekStatusBarState
import com.android.systemui.bb10.BB10StatusBarTintOverride
import com.android.systemui.common.ui.compose.load
import com.android.systemui.statusbar.phone.domain.interactor.IsAreaDark
import com.android.systemui.statusbar.pipeline.battery.ui.viewmodel.BatteryViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * Pixel-accurate BlackBerry 10 OS 10.3 status bar battery positioned at far-left:
 * - Resting state: horizontal landscape battery (~20dp x 10dp body + 2dp x 4.5dp right nub,
 *   1.2dp outline with 1dp corner radius, 1dp inner clearance gap on all 4 sides, solid monochrome
 *   horizontal fill bar; red `#E53935` when `<= 15%` and not charging; lightning bolt cutout when
 *   charging; NO percentage digits).
 * - Bottom-edge Peek Stage 1/2 (`showBatteryPercent == true`): replaces the battery icon IN-PLACE
 *   with crisp percentage text (e.g. `81%`), naturally pushing adjacent left icons rightward.
 */
@Composable
fun BB10StatusBarBattery(
    viewModel: BatteryViewModel,
    peekStateFlow: StateFlow<BB10PeekStatusBarState>,
    tintOverrideFlow: StateFlow<BB10StatusBarTintOverride>,
    isDarkProvider: () -> IsAreaDark,
    modifier: Modifier = Modifier,
) {
    val peekState by peekStateFlow.collectAsState()
    val tintOverride by tintOverrideFlow.collectAsState()
    var bounds by remember { mutableStateOf(Rect()) }

    val isDarkBg =
        when (tintOverride) {
            BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT -> true
            BB10StatusBarTintOverride.FORCE_DARK_CONTENT -> false
            BB10StatusBarTintOverride.NONE ->
                peekState.showBlackDateHeader || isDarkProvider().isDarkTheme(bounds)
        }
    val frameColor = if (isDarkBg) BB10_DARK_BG_FRAME else BB10_LIGHT_BG_COLOR
    val fillColor =
        if (isDarkBg) {
            BB10_DARK_BG_FILL
        } else {
            BB10_LIGHT_BG_COLOR
        }
    val textColor = if (isDarkBg) Color.White else BB10_LIGHT_BG_COLOR

    val level = (viewModel.level ?: 0).coerceIn(0, 100)
    val isCharging = viewModel.isCharging
    val a11yDescription = viewModel.contentDescription.load() ?: "$level%"
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current

    // Cap percentage font size against status bar height (matching BB10 center clock cap in
    // Clock.java) so extreme font_scale settings (e.g. 2.0x) cannot overflow vertically.
    val percentFontSize =
        remember(configuration, density) {
            with(density) {
                val desiredPx = 13.sp.toPx()
                val barHeightPx = SystemBarUtils.getStatusBarHeight(context)
                val maxPx = if (barHeightPx > 0) barHeightPx * 0.68f else desiredPx
                if (desiredPx <= maxPx) 13.sp else maxPx.toSp()
            }
        }

    // Compose AnimatedContentMeasurePolicy resolves contentAlignment with LayoutDirection.Ltr
    // and places with non-mirrored place(), so mirror explicitly under RTL to keep the battery
    // icon and percentage pinned to the physical start edge during the 90ms crossfade.
    val swapAlignment =
        if (layoutDirection == LayoutDirection.Rtl) {
            Alignment.CenterEnd
        } else {
            Alignment.CenterStart
        }

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier =
            modifier
                .wrapContentSize()
                .semantics { contentDescription = a11yDescription }
                .onLayoutRectChanged { relativeLayoutBounds ->
                    bounds =
                        with(relativeLayoutBounds.boundsInScreen) {
                            Rect(left, top, right, bottom)
                        }
                },
    ) {
        AnimatedContent(
            targetState = peekState.showBatteryPercent,
            contentAlignment = swapAlignment,
            transitionSpec = {
                (fadeIn(animationSpec = tween(durationMillis = 110)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 90)))
                    .using(sizeTransform = null)
            },
            label = "BB10BatteryPercentSwap",
        ) { showPercent ->
            if (showPercent) {
                Text(
                    text = "$level%",
                    color = textColor,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                    style =
                        TextStyle(
                            fontSize = percentFontSize,
                            fontWeight = FontWeight.Normal,
                            fontFamily = FontFamily.SansSerif,
                            fontFeatureSettings = "tnum",
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                        ),
                )
            } else {
                BB10HorizontalBatteryIcon(
                    level = level,
                    isCharging = isCharging,
                    frameColor = frameColor,
                    normalFillColor = fillColor,
                )
            }
        }
    }
}

@Composable
fun BB10HorizontalBatteryIcon(
    level: Int,
    isCharging: Boolean,
    modifier: Modifier = Modifier,
    frameColor: Color = BB10_DARK_BG_FRAME,
    normalFillColor: Color = BB10_DARK_BG_FILL,
) {
    // 20dp body + 0.5dp join + 2dp right nub = 22.5dp wide x 10.5dp tall (~2:1 body aspect ratio)
    Canvas(
        modifier =
            modifier.size(width = 22.5.dp, height = 10.5.dp).graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
            }
    ) {
        val strokePx = 1.2.dp.toPx()
        val halfStroke = strokePx / 2f
        val bodyWidth = 20.dp.toPx()
        val bodyHeight = size.height
        val cornerPx = 1.0.dp.toPx()
        val gapPx = 1.0.dp.toPx()

        // 1. Outer crisp rectangular battery frame
        drawRoundRect(
            color = frameColor,
            topLeft = Offset(halfStroke, halfStroke),
            size = Size(bodyWidth - strokePx, bodyHeight - strokePx),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = strokePx),
        )

        // 2. Centered right terminal nub (~2dp x 4.5dp)
        val nubWidth = 2.0.dp.toPx()
        val nubHeight = 4.5.dp.toPx()
        val nubTop = (bodyHeight - nubHeight) / 2f
        drawRoundRect(
            color = frameColor,
            topLeft = Offset(bodyWidth + 0.3.dp.toPx(), nubTop),
            size = Size(nubWidth, nubHeight),
            cornerRadius = CornerRadius(0.6.dp.toPx(), 0.6.dp.toPx()),
        )

        // 3. Solid horizontal monochrome fill bar with ~1dp inner clearance gap on all 4 sides
        val innerLeft = strokePx + gapPx
        val innerTop = strokePx + gapPx
        val maxInnerWidth = (bodyWidth - (strokePx + gapPx) * 2f).coerceAtLeast(0f)
        val innerHeight = (bodyHeight - (strokePx + gapPx) * 2f).coerceAtLeast(0f)

        val effectiveFillColor =
            if (level <= 15 && !isCharging) {
                BB10_LOW_BATTERY_RED
            } else {
                normalFillColor
            }

        if (level > 0 && maxInnerWidth > 0f && innerHeight > 0f) {
            val fillWidth = (maxInnerWidth * (level / 100f)).coerceAtLeast(1.2.dp.toPx())
            drawRect(
                color = effectiveFillColor,
                topLeft = Offset(innerLeft, innerTop),
                size = Size(fillWidth.coerceAtMost(maxInnerWidth), innerHeight),
            )
        }

        // 4. Crisp charging lightning bolt with BlendMode.Clear cutout so it reads cleanly at any %
        if (isCharging) {
            val cx = bodyWidth / 2f
            val cy = bodyHeight / 2f
            val boltPath =
                Path().apply {
                    moveTo(cx + 1.3.dp.toPx(), cy - 3.9.dp.toPx())
                    lineTo(cx - 2.3.dp.toPx(), cy + 0.5.dp.toPx())
                    lineTo(cx - 0.1.dp.toPx(), cy + 0.5.dp.toPx())
                    lineTo(cx - 1.3.dp.toPx(), cy + 3.9.dp.toPx())
                    lineTo(cx + 2.3.dp.toPx(), cy - 0.5.dp.toPx())
                    lineTo(cx + 0.1.dp.toPx(), cy - 0.5.dp.toPx())
                    close()
                }
            drawPath(
                path = boltPath,
                color = Color.Black,
                style = Stroke(width = 1.6.dp.toPx()),
                blendMode = BlendMode.Clear,
            )
            drawPath(path = boltPath, color = normalFillColor)
        }
    }
}

private val BB10_DARK_BG_FRAME = Color(0xFFE8E8E8)
private val BB10_DARK_BG_FILL = Color(0xFFFFFFFF)
private val BB10_LIGHT_BG_COLOR = Color(0xFF222222)
private val BB10_LOW_BATTERY_RED = Color(0xFFE53935)
