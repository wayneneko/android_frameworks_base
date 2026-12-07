/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.bb10.qs.BB10QsDarkPalette
import com.android.systemui.bb10.qs.BB10QsLightPalette
import com.android.systemui.bb10.qs.BB10QuickSettingsDependencies
import com.android.systemui.bb10.statusbar.BB10RatTextMapper
import com.android.systemui.bb10.statusbar.BB10StatusBarSlots
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.StatusBarLocation
import com.android.systemui.statusbar.phone.StatusIconContainer
import com.android.systemui.statusbar.phone.ui.TintedIconManager
import com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MobileIconInteractor
import com.android.systemui.statusbar.pipeline.mobile.domain.model.NetworkTypeIconModel
import com.android.systemui.statusbar.pipeline.mobile.domain.model.SignalIconModel
import com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val BB10LowBatteryRed = Color(0xFFE53935)
private val BB10BatteryTextWhite = Color(0xFFF5F5F5)
private val BB10BatteryTopSilver = Color(0xFFE3E3E3)
private val BB10BatteryBottomSilver = Color(0xFFD2D2D2)
private val BB10SignalInactiveBar = Color(0x52FFFFFF)
private val BB10LockscreenDarkBatteryInk = Color(0xFF222222)
private val BB10LockscreenDarkIconInk = Color(0xFF181A1E)
private val BB10SignalInactiveBarLightBg = Color(0x38000000)

/**
 * Transparent 2-row top status bar for the BB10 OS 10.3 Lockscreen (`1440×1440` `1u` grid):
 * - **Row 1 Left (`y = 0..72u`, `cy = 36u`)**: `61u × 29u` BB10 horizontal battery icon
 *   (`x = 9..69u, y = 22..50u`, `#E3E3E3 -> #D2D2D2` silver vertical gradient, `1u` moat,
 *   `#E53935` low-battery fill, charging bolt) + `StatusIconContainer` starting `30u` to its right.
 * - **Row 2 Left**: `"$level%"` directly beneath the battery icon (`x = 10u`, `baseline = 112u`,
 *   `38u` regular `sans-serif`, `#F5F5F5` + `1u` dark shadow).
 * - **Center**: Strictly empty (no small clock, no carrier, no padlock).
 * - **Row 1 Right (`10u` right inset)**: `43u × 30u` BB10 Wi-Fi vector + active `mobileIcons`
 *   RAT/bars / Airplane (omitting `No-SIM` when `mobileIcons.isEmpty()`).
 *
 * Note: [statusBarHeightPx] continues to report the single-row system `status_bar_height` so the
 * top Quick Settings pull-down intercept strip (`1.4x status_bar_height`) does not bloat.
 */
class BB10LockscreenStatusBarView
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val singleBarHeightPxState = mutableIntStateOf(resolveSingleStatusBarHeightPx())
    private val containerHeightPxState = mutableIntStateOf(resolveContainerHeightPx())
    private val qsExpansionFractionState = mutableFloatStateOf(0f)
    private var composeView: ComposeView? = null
    private var boundDependencies: BB10QuickSettingsDependencies? = null

    /** Single-row `status_bar_height` used for top-bezel Quick Settings pull-down threshold. */
    val statusBarHeightPx: Int
        get() = singleBarHeightPxState.intValue

    /** Exact Row 1 (`y = 0..72u`, at least `statusBarHeightPx`) height in pixels. */
    val row1HeightPx: Int
        get() {
            val dm = context.resources.displayMetrics
            val u = (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
            return max(statusBarHeightPx, (72f * u).roundToInt())
        }

    /** Full 2-row visual height (`>= 124u`) accommodating Row 2 battery `%` text (`y <= 116u`). */
    val visualHeightPx: Int
        get() = containerHeightPxState.intValue

    init {
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false
    }

    fun setQsExpansionFraction(fraction: Float) {
        val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        if (qsExpansionFractionState.floatValue != clamped) {
            qsExpansionFractionState.floatValue = clamped
        }
    }

    fun bind(dependencies: BB10QuickSettingsDependencies) {
        if (boundDependencies === dependencies && composeView != null) {
            return
        }
        boundDependencies = dependencies
        val cv =
            composeView
                ?: ComposeView(context).also { created ->
                    created.isClickable = false
                    created.isFocusable = false
                    created.setViewCompositionStrategy(
                        ViewCompositionStrategy.DisposeOnDetachedFromWindow
                    )
                    addView(
                        created,
                        LayoutParams(LayoutParams.MATCH_PARENT, containerHeightPxState.intValue),
                    )
                    composeView = created
                }

        cv.setContent {
            val singleBarH by singleBarHeightPxState
            val containerH by containerHeightPxState
            val qsExpansion by qsExpansionFractionState
            BB10LockscreenStatusBarContent(
                dependencies = dependencies,
                singleBarHeightPx = singleBarH,
                containerHeightPx = containerH,
                qsExpansionFraction = qsExpansion,
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshStatusBarHeight()
    }

    fun refreshStatusBarHeight(): Int {
        val updatedSingle = resolveSingleStatusBarHeightPx()
        val updatedContainer = resolveContainerHeightPx()
        if (updatedSingle > 0) {
            singleBarHeightPxState.intValue = updatedSingle
        }
        if (updatedContainer > 0 && updatedContainer != containerHeightPxState.intValue) {
            containerHeightPxState.intValue = updatedContainer
            composeView?.layoutParams =
                (composeView?.layoutParams as? LayoutParams)?.apply { height = updatedContainer }
                    ?: LayoutParams(LayoutParams.MATCH_PARENT, updatedContainer)
            requestLayout()
        }
        return containerHeightPxState.intValue
    }

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    private fun resolveSingleStatusBarHeightPx(): Int {
        val fromSysBar = SystemBarUtils.getStatusBarHeight(context)
        if (fromSysBar > 0) {
            return fromSysBar
        }
        return context.resources.getDimensionPixelSize(
            com.android.internal.R.dimen.status_bar_height
        )
    }

    private fun resolveContainerHeightPx(): Int {
        val dm = context.resources.displayMetrics
        val u = (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
        return max((124f * u).roundToInt(), resolveSingleStatusBarHeightPx() * 2)
    }
}

private fun Float.uDp(u: Float, density: Density): Dp = with(density) { (this@uDp * u).toDp() }

private fun Float.uSp(u: Float, density: Density): TextUnit =
    with(density) { (this@uSp * u).toSp() }

@Composable
private fun BB10LockscreenStatusBarContent(
    dependencies: BB10QuickSettingsDependencies,
    singleBarHeightPx: Int,
    containerHeightPx: Int,
    qsExpansionFraction: Float,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val dm = context.resources.displayMetrics
    val u = (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
    val containerHeightDp = with(density) { containerHeightPx.toDp() }
    val row1HeightPx = max(singleBarHeightPx, (72f * u).roundToInt())
    val row1HeightDp = with(density) { row1HeightPx.toDp() }

    val isBB10Enabled by
        dependencies.bb10UiModeRepository.isBB10UiEnabled.collectAsStateWithLifecycle(
            initialValue = dependencies.bb10UiModeRepository.isEnabledNow
        )
    val shadeBarState by
        dependencies.shadeStatusBarState.collectAsStateWithLifecycle(
            initialValue = dependencies.shadeStatusBarState.value
        )
    val systemDarkTheme = isSystemInDarkTheme()
    val qsBarActive = qsExpansionFraction > 0.001f || shadeBarState.active
    val isDarkQs = if (shadeBarState.active) shadeBarState.isDarkTheme else systemDarkTheme
    val useDarkInk = qsBarActive && !isDarkQs
    val showDropShadow = !qsBarActive
    val row1Bg =
        when {
            !qsBarActive -> Color.Transparent
            isDarkQs -> BB10QsDarkPalette.panelBg
            else -> BB10QsLightPalette.panelBg
        }
    val darkIconColorFilter =
        remember(useDarkInk) {
            if (useDarkInk) {
                ColorFilter.tint(BB10LockscreenDarkIconInk, BlendMode.SrcIn)
            } else {
                null
            }
        }

    val batteryLevel by
        dependencies.batteryInteractor.level.collectAsStateWithLifecycle(initialValue = null)
    val isCharging by
        dependencies.batteryInteractor.isCharging.collectAsStateWithLifecycle(initialValue = false)
    val wifiEnabled by
        dependencies.wifiInteractor.isEnabled.collectAsStateWithLifecycle(initialValue = false)
    val wifiForceHidden by
        dependencies.wifiInteractor.isForceHidden.collectAsStateWithLifecycle(initialValue = false)
    val wifiNetwork by
        dependencies.wifiInteractor.wifiNetwork.collectAsStateWithLifecycle(
            initialValue = WifiNetworkModel.Inactive()
        )
    val airplaneMode by
        dependencies.airplaneModeInteractor.isAirplaneMode.collectAsStateWithLifecycle(
            initialValue = false
        )
    val mobileIcons by
        dependencies.mobileIconsInteractor.icons.collectAsStateWithLifecycle(
            initialValue = emptyList()
        )

    val clampedLevel = (batteryLevel ?: 0).coerceIn(0, 100)
    val pctTextColor =
        if (clampedLevel <= 15 && !isCharging) {
            BB10LowBatteryRed
        } else {
            BB10BatteryTextWhite
        }

    Box(modifier = Modifier.fillMaxWidth().height(containerHeightDp)) {
        // Row 1 (0..row1HeightPx): Left [Battery Icon + Status Icons], Center empty, Right [Comms]
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(row1HeightDp)
                    .background(row1Bg)
                    .padding(start = 9f.uDp(u, density), end = 10f.uDp(u, density))
        ) {
            Row(
                modifier = Modifier.align(Alignment.CenterStart).fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(30f.uDp(u, density)),
            ) {
                BB10LockscreenBatteryIcon(
                    level = clampedLevel,
                    isCharging = isCharging,
                    u = u,
                    useDarkInk = useDarkInk,
                    showDropShadow = showDropShadow,
                )
                if (isBB10Enabled) {
                    BB10LockscreenLeftIconsHost(
                        dependencies = dependencies,
                        useDarkInk = useDarkInk,
                    )
                }
            }

            // Center strictly empty (no clock, no carrier, no padlock).

            Row(
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12f.uDp(u, density)),
            ) {
                if (
                    wifiEnabled &&
                        !wifiForceHidden &&
                        wifiNetwork !is WifiNetworkModel.CarrierMerged
                ) {
                    BB10LockscreenWifiIcon(
                        wifiNetwork = wifiNetwork,
                        u = u,
                        colorFilter = darkIconColorFilter,
                    )
                }

                if (airplaneMode) {
                    Image(
                        painter = painterResource(R.drawable.stat_sys_bb10_airplane),
                        contentDescription = null,
                        colorFilter = darkIconColorFilter,
                        modifier = Modifier.size(36f.uDp(u, density)),
                    )
                } else if (mobileIcons.isNotEmpty()) {
                    mobileIcons.forEach { mobileIcon ->
                        key(mobileIcon.subscriptionId) {
                            BB10LockscreenMobileIconItem(
                                mobileIcon = mobileIcon,
                                u = u,
                                useDarkInk = useDarkInk,
                                showDropShadow = showDropShadow,
                            )
                        }
                    }
                }
            }
        }

        // Row 2 Left: "$level%" directly beneath battery icon (x = 10u, baseline = 112u, 38u regular)
        // Fades cleanly over the first 10% of QS pull-down while Row 1 stays at alpha = 1f.
        val row2Alpha = 1f - (qsExpansionFraction / 0.10f).coerceIn(0f, 1f)
        Text(
            text = "$clampedLevel%",
            color = pctTextColor,
            maxLines = 1,
            softWrap = false,
            modifier =
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 10f.uDp(u, density))
                    .paddingFromBaseline(top = 112f.uDp(u, density))
                    .graphicsLayer { alpha = row2Alpha },
            style =
                TextStyle(
                    fontSize = 38f.uSp(u, density),
                    lineHeight = 40f.uSp(u, density),
                    fontWeight = FontWeight.Normal,
                    fontFamily = FontFamily.SansSerif,
                    fontFeatureSettings = "tnum",
                    shadow =
                        Shadow(
                            color = Color(0x96000000),
                            offset = Offset(0f, 1.2f * u),
                            blurRadius = 2.2f * u,
                        ),
                ),
        )
    }
}

/**
 * Exact `61u × 29u` BB10 OS 10.3 Lockscreen horizontal battery icon (`x = 9..69u, y = 22..50u`):
 * - `57u × 29u` outer rounded rect (`r = 3u`, `4u` wall), `#E3E3E3 -> #D2D2D2` silver vertical gradient
 * - `1u` inner moat (`47u × 19u` max fill at `x = 5..52u, y = 5..24u`)
 * - `4u × 15u` right terminal nub (`x = 57..61u, y = 7..22u`)
 */
@Composable
private fun BB10LockscreenBatteryIcon(
    level: Int,
    isCharging: Boolean,
    u: Float,
    useDarkInk: Boolean = false,
    showDropShadow: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    Canvas(
        modifier =
            modifier
                .size(width = 61f.uDp(u, density), height = 29f.uDp(u, density))
                .graphicsLayer {
                    compositingStrategy = CompositingStrategy.Offscreen
                    shadowElevation = 0f
                }
    ) {
        val wallPx = 4.0f * u
        val halfWall = wallPx * 0.5f
        val bodyW = 57.0f * u
        val bodyH = size.height
        val cornerPx = 3.0f * u
        val moatPx = 1.0f * u

        val silverBrush =
            Brush.verticalGradient(
                colors = listOf(BB10BatteryTopSilver, BB10BatteryBottomSilver),
                startY = 0f,
                endY = bodyH,
            )

        // Subtle 1u dark shadow under body when resting over lockscreen wallpaper
        if (showDropShadow) {
            drawRoundRect(
                color = Color(0x66000000),
                topLeft = Offset(halfWall, halfWall + 1.0f * u),
                size = Size(bodyW - wallPx, bodyH - wallPx),
                cornerRadius = CornerRadius(cornerPx, cornerPx),
                style = Stroke(width = wallPx),
            )
        }

        // 1. Outer 57u x 29u rounded frame (4u wall)
        if (useDarkInk) {
            drawRoundRect(
                color = BB10LockscreenDarkBatteryInk,
                topLeft = Offset(halfWall, halfWall),
                size = Size(bodyW - wallPx, bodyH - wallPx),
                cornerRadius = CornerRadius(cornerPx, cornerPx),
                style = Stroke(width = wallPx),
            )
        } else {
            drawRoundRect(
                brush = silverBrush,
                topLeft = Offset(halfWall, halfWall),
                size = Size(bodyW - wallPx, bodyH - wallPx),
                cornerRadius = CornerRadius(cornerPx, cornerPx),
                style = Stroke(width = wallPx),
            )
        }

        // 2. Right terminal nub: 4u x 15u (x = 57..61u, y = 7..22u)
        val nubW = 4.0f * u
        val nubH = 15.0f * u
        val nubTop = (bodyH - nubH) * 0.5f
        if (useDarkInk) {
            drawRoundRect(
                color = BB10LockscreenDarkBatteryInk,
                topLeft = Offset(bodyW + 0.5f * u, nubTop),
                size = Size((nubW - 0.5f * u).coerceAtLeast(1f), nubH),
                cornerRadius = CornerRadius(1.2f * u, 1.2f * u),
            )
        } else {
            drawRoundRect(
                brush = silverBrush,
                topLeft = Offset(bodyW + 0.5f * u, nubTop),
                size = Size((nubW - 0.5f * u).coerceAtLeast(1f), nubH),
                cornerRadius = CornerRadius(1.2f * u, 1.2f * u),
            )
        }

        // 3. Inner proportional fill (x = 5..52u, y = 5..24u => 47u x 19u @ 100%, 1u moat)
        val innerLeft = wallPx + moatPx
        val innerTop = wallPx + moatPx
        val maxInnerW = (bodyW - (wallPx + moatPx) * 2f).coerceAtLeast(0f)
        val innerH = (bodyH - (wallPx + moatPx) * 2f).coerceAtLeast(0f)

        if (level > 0 && maxInnerW > 0f && innerH > 0f) {
            val fillW = (maxInnerW * (level / 100f)).coerceIn(2.5f * u, maxInnerW)
            when {
                level <= 15 && !isCharging -> {
                    drawRect(
                        color = BB10LowBatteryRed,
                        topLeft = Offset(innerLeft, innerTop),
                        size = Size(fillW, innerH),
                    )
                }
                useDarkInk -> {
                    drawRect(
                        color = BB10LockscreenDarkBatteryInk,
                        topLeft = Offset(innerLeft, innerTop),
                        size = Size(fillW, innerH),
                    )
                }
                else -> {
                    drawRect(
                        brush = silverBrush,
                        topLeft = Offset(innerLeft, innerTop),
                        size = Size(fillW, innerH),
                    )
                }
            }
        }

        // 4. Crisp charging lightning bolt with BlendMode.Clear moat
        if (isCharging) {
            val cx = bodyW * 0.5f
            val cy = bodyH * 0.5f
            val boltPath =
                Path().apply {
                    moveTo(cx + 3.4f * u, cy - 10.2f * u)
                    lineTo(cx - 6.0f * u, cy + 1.2f * u)
                    lineTo(cx - 0.3f * u, cy + 1.2f * u)
                    lineTo(cx - 3.4f * u, cy + 10.2f * u)
                    lineTo(cx + 6.0f * u, cy - 1.2f * u)
                    lineTo(cx + 0.3f * u, cy - 1.2f * u)
                    close()
                }
            drawPath(
                path = boltPath,
                color = Color.Black,
                style = Stroke(width = 3.8f * u),
                blendMode = BlendMode.Clear,
            )
            drawPath(
                path = boltPath,
                color = if (useDarkInk) BB10LockscreenDarkBatteryInk else Color.White,
            )
        }
    }
}

@Composable
private fun BB10LockscreenLeftIconsHost(
    dependencies: BB10QuickSettingsDependencies,
    useDarkInk: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val leftBlockedSlots =
        remember(context) {
            BB10StatusBarSlots.getLeftClusterBlockedSlots(context.resources).toList()
        }

    val iconHolder =
        remember(dependencies, leftBlockedSlots) {
            val container =
                StatusIconContainer(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams =
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    addIgnoredSlots(leftBlockedSlots)
                }
            val manager =
                dependencies.tintedIconManagerFactory
                    .create(container, StatusBarLocation.KEYGUARD)
                    .apply {
                        setTint(AndroidColor.WHITE, AndroidColor.BLACK)
                        setBlockList(leftBlockedSlots)
                    }
            Triple<StatusIconContainer, TintedIconManager, BooleanArray>(
                container,
                manager,
                booleanArrayOf(false),
            )
        }

    SideEffect {
        if (iconHolder.third[0] != useDarkInk) {
            iconHolder.third[0] = useDarkInk
            iconHolder.second.setTint(
                if (useDarkInk) 0xFF181A1E.toInt() else AndroidColor.WHITE,
                if (useDarkInk) AndroidColor.WHITE else AndroidColor.BLACK,
            )
        }
    }

    DisposableEffect(dependencies, iconHolder) {
        dependencies.statusBarIconController.addIconGroup(iconHolder.second)
        onDispose {
            dependencies.statusBarIconController.removeIconGroup(iconHolder.second)
        }
    }

    AndroidView(
        modifier = modifier.wrapContentWidth().fillMaxHeight(),
        factory = {
            val view = iconHolder.first
            (view.parent as? ViewGroup)?.removeView(view)
            view
        },
        onReset = {},
        onRelease = { view -> (view.parent as? ViewGroup)?.removeView(view) },
    )
}

@Composable
private fun BB10LockscreenWifiIcon(
    wifiNetwork: WifiNetworkModel,
    u: Float,
    colorFilter: ColorFilter? = null,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val resId =
        when (wifiNetwork) {
            is WifiNetworkModel.Active ->
                when (wifiNetwork.level.coerceIn(0, 4)) {
                    0 -> R.drawable.stat_sys_bb10_wifi_0
                    1 -> R.drawable.stat_sys_bb10_wifi_1
                    2 -> R.drawable.stat_sys_bb10_wifi_2
                    else -> R.drawable.stat_sys_bb10_wifi_3
                }
            else -> R.drawable.stat_sys_bb10_wifi_inactive
        }
    Image(
        painter = painterResource(resId),
        contentDescription = null,
        colorFilter = colorFilter,
        modifier = modifier.size(width = 43f.uDp(u, density), height = 30f.uDp(u, density)),
    )
}

@Composable
private fun BB10LockscreenMobileIconItem(
    mobileIcon: MobileIconInteractor,
    u: Float,
    useDarkInk: Boolean = false,
    showDropShadow: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val signalModel by
        mobileIcon.signalLevelIcon.collectAsStateWithLifecycle(
            initialValue =
                SignalIconModel.CellularTypeIconModel.Cellular(
                    level = 0,
                    numberOfLevels = 5,
                    showExclamationMark = false,
                    carrierNetworkChange = false,
                )
        )
    val isInService by mobileIcon.isInService.collectAsStateWithLifecycle(initialValue = false)
    val isDataConnected by
        mobileIcon.isDataConnected.collectAsStateWithLifecycle(initialValue = false)
    val networkType by mobileIcon.networkTypeIconGroup.collectAsStateWithLifecycle(initialValue = null)

    val ratText =
        if (isInService && isDataConnected) {
            networkType?.let {
                BB10RatTextMapper.mapRatIconResToText(it.iconId) ?: formatLockscreenRatLabel(it)
            }
        } else {
            null
        }
    val totalBars =
        when (val model = signalModel) {
            is SignalIconModel.CellularTypeIconModel -> (model.numberOfLevels - 1).coerceIn(4, 5)
            else -> 4
        }
    val activeBars =
        if (!isInService) {
            0
        } else {
            signalModel.level.coerceIn(0, totalBars)
        }

    val count = totalBars.coerceIn(4, 5)
    val barsWidthU = count * 5.8f + (count - 1) * 3.5f + 2.0f
    val activeInk = if (useDarkInk) BB10LockscreenDarkIconInk else BB10BatteryTextWhite
    val inactiveBarInk = if (useDarkInk) BB10SignalInactiveBarLightBg else BB10SignalInactiveBar

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement =
            Arrangement.spacedBy(BB10RatTextMapper.BB10_RAT_TO_BARS_GAP_U.uDp(u, density)),
    ) {
        if (!ratText.isNullOrEmpty()) {
            Text(
                text = ratText,
                color = activeInk,
                maxLines = 1,
                style =
                    TextStyle(
                        fontSize = BB10RatTextMapper.BB10_RAT_TEXT_SIZE_U.uSp(u, density),
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.SansSerif,
                        shadow =
                            if (showDropShadow) {
                                Shadow(
                                    color = Color(0x88000000),
                                    offset = Offset(0f, 1.0f * u),
                                    blurRadius = 2.0f * u,
                                )
                            } else {
                                null
                            },
                    ),
            )
        }
        Canvas(
            modifier =
                Modifier.size(width = barsWidthU.uDp(u, density), height = 30f.uDp(u, density))
        ) {
            val padX = 1.0f * u
            val padY = 1.5f * u
            val availWidth = (size.width - padX * 2f).coerceAtLeast(1f)
            val availHeight = (size.height - padY * 2f).coerceAtLeast(1f)
            val gap = 3.5f * u
            val barWidth = ((availWidth - gap * (count - 1)) / count).coerceAtLeast(1f)
            val corner = 1.2f * u
            val bottomY = size.height - padY
            for (i in 0 until count) {
                val frac = 0.28f + 0.72f * (i.toFloat() / (count - 1).toFloat())
                val barHeight = availHeight * frac
                val x = padX + i * (barWidth + gap)
                val y = bottomY - barHeight
                drawRoundRect(
                    color = if (i < activeBars) activeInk else inactiveBarInk,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(corner, corner),
                )
            }
        }
    }
}

private fun formatLockscreenRatLabel(networkType: NetworkTypeIconModel?): String? {
    val raw = networkType?.name?.uppercase(Locale.US) ?: return null
    return when {
        raw.contains("5G") -> "5G"
        raw.contains("LTE+") -> "LTE+"
        raw.contains("LTE") -> "LTE"
        raw.contains("4G+") -> "4G+"
        raw.contains("4G") -> "4G"
        raw.contains("H+") -> "H+"
        raw.contains("H") -> "H"
        raw.contains("3G") -> "3G"
        raw.contains("E") -> "E"
        raw.contains("G") -> "G"
        else -> null
    }
}
