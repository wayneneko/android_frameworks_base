/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import android.content.Context
import android.service.quicksettings.Tile
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import com.android.systemui.common.shared.model.Icon as SysUiIcon
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.IconProvider
import com.android.systemui.qs.panels.ui.viewmodel.TileUiState
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.res.R

/**
 * Adaptive Black & White palettes for the BlackBerry 10 OS 10.3 Quick Settings dropdown panel.
 *
 * Black mode reproduces the exact Passport 10.3 pure-black (`#000000`) & `#1D1D1D`/`#2F2F2F`
 * aesthetic; White mode pairs a pure-white (`#FFFFFF`) non-immersive status bar + panel surface
 * with crisp `#F0F2F5` tiles, `#DCEFF9` active surfaces, and `#0088C2` BlackBerry cyan accents.
 */
@Immutable
data class BB10QsPalette(
    val isDark: Boolean,
    val panelBg: Color,
    val bottomEdgeDivider: Color,
    val dateText: Color,
    val headerDivider: Color,
    val dotActive: Color,
    val dotInactive: Color,
    val grabberBar: Color,
    val tileInactiveBg: Color,
    val tileActiveBg: Color,
    val activeAccent: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val unavailableText: Color,
    val sliderBg: Color,
    val sliderActiveTrack: Color,
    val sliderInactiveTrack: Color,
    val sliderThumb: Color,
    val mediaBarBg: Color,
    val scrimMaxAlpha: Float,
)

val BB10QsDarkPalette =
    BB10QsPalette(
        isDark = true,
        panelBg = Color(0xFF000000),
        bottomEdgeDivider = Color(0xFF222222),
        dateText = Color(0xFFF2F2F2),
        headerDivider = Color(0xFF383838),
        dotActive = Color(0xFFFFFFFF),
        dotInactive = Color(0xFF585858),
        grabberBar = Color(0xFF3D3D3D),
        tileInactiveBg = Color(0xFF1D1D1D),
        tileActiveBg = Color(0xFF2F2F2F),
        activeAccent = Color(0xFF00A8DF),
        primaryText = Color(0xFFFFFFFF),
        secondaryText = Color(0xFF9E9E9E),
        unavailableText = Color(0xFF666666),
        sliderBg = Color(0xFF000000),
        sliderActiveTrack = Color(0xFF0092CC),
        sliderInactiveTrack = Color(0xFF282828),
        sliderThumb = Color(0xFF8A8A8A),
        mediaBarBg = Color(0xFF1D1D1D),
        scrimMaxAlpha = 0.55f,
    )

val BB10QsLightPalette =
    BB10QsPalette(
        isDark = false,
        panelBg = Color(0xFFFFFFFF),
        bottomEdgeDivider = Color(0x2E000000),
        dateText = Color(0xFF181A1E),
        headerDivider = Color(0xFFE2E5EA),
        dotActive = Color(0xFF181A1E),
        dotInactive = Color(0xFFC6CBD2),
        grabberBar = Color(0xFFB4BAC4),
        tileInactiveBg = Color(0xFFF0F2F5),
        tileActiveBg = Color(0xFFDCEFF9),
        activeAccent = Color(0xFF0088C2),
        primaryText = Color(0xFF14171A),
        secondaryText = Color(0xFF5B626E),
        unavailableText = Color(0xFFA0A7B2),
        sliderBg = Color(0xFFFFFFFF),
        sliderActiveTrack = Color(0xFF0088C2),
        sliderInactiveTrack = Color(0xFFD6DBE2),
        sliderThumb = Color(0xFF5A626E),
        mediaBarBg = Color(0xFFF0F2F5),
        scrimMaxAlpha = 0.42f,
    )

val LocalBB10QsPalette = staticCompositionLocalOf { BB10QsDarkPalette }

/** Geometry tokens shared across BB10 OS 10.3 Quick Settings tiles. */
object BB10TileTokens {
    val SplitGapWidth = 3.5.dp
    val ActiveBottomBarHeight = 1.8.dp
    val LabelStartPadding = 11.dp
    val LabelEndPadding = 6.dp
}

/**
 * Tile specs that MUST render as BB10 Variant B (Unified Single-Stage) matching Passport OS 10.3:
 * pure toggles without dedicated sub-settings panes or tiles explicitly unified in BB10.
 */
private val FORCE_VARIANT_B_SPECS: Set<String> =
    setOf(
        "rotation",
        "airplane",
        "flashlight",
        "night",
        "bedtime",
        "dark",
        "inversion",
        "color_correction",
        "caffeine",
        "heads_up",
        "ambient_display",
        "aod",
        "sync",
        "screenrecord",
        "screenshot",
        "reboot",
        "power",
        "profiles",
        "reading_mode",
        "powershare",
        "usb_tether",
        "mictoggle",
        "cameratoggle",
        "qr_code_scanner",
        "wallet",
        "controls",
        "settings",
    )

/**
 * Classifies whether a system [TileViewModel] renders as BB10 Variant A (Two-Stage Split)
 * or Variant B (Unified Single-Stage).
 */
fun isBB10VariantA(spec: TileSpec, uiState: TileUiState): Boolean {
    if (spec.spec in FORCE_VARIANT_B_SPECS) {
        return false
    }
    return uiState.handlesSettingsClick
}

/**
 * Renders a live Android/LineageOS [TileViewModel] using exact BB10 OS 10.3 Variant A or Variant B
 * visual geometry and interaction semantics.
 */
@Composable
fun BB10SystemTile(
    tile: TileViewModel,
    tileHeight: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = context.resources
    val palette = LocalBB10QsPalette.current

    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }

    val isActive = uiState.visualState == Tile.STATE_ACTIVE
    val isUnavailable = uiState.visualState == Tile.STATE_UNAVAILABLE
    val variantA = isBB10VariantA(tile.spec, uiState)
    val iconSize = (tileHeight * 0.56f).coerceIn(16.dp, 36.dp)
    val meaningfulSubtitle =
        uiState.secondaryLabel
            .takeIf { it.isNotBlank() && !it.equals(uiState.label, ignoreCase = true) }

    val iconTint =
        when {
            isUnavailable -> palette.unavailableText
            isActive -> palette.activeAccent
            else -> palette.primaryText
        }

    if (variantA) {
        BB10VariantATileShell(
            tileHeight = tileHeight,
            isActive = isActive,
            isUnavailable = isUnavailable,
            label = uiState.label,
            secondaryLabel = meaningfulSubtitle,
            iconContentDescription = uiState.accessibilityUiState.contentDescription,
            stateDescriptionText = uiState.accessibilityUiState.stateDescription,
            onLeftToggleClick = {
                if (!isUnavailable) {
                    if (uiState.handlesToggleClick) {
                        tile.toggleClick()
                    } else {
                        tile.mainClick(null)
                    }
                }
            },
            onRightSettingsClick = {
                if (uiState.handlesSettingsClick) {
                    tile.settingsClick(null)
                } else if (!isUnavailable) {
                    tile.mainClick(null)
                }
            },
            iconContent = {
                SmallTileContent(
                    iconProvider = { resolveTileIcon(iconProvider) },
                    color = iconTint,
                    size = { iconSize },
                )
            },
            modifier = modifier,
        )
    } else {
        BB10VariantBTileShell(
            tileHeight = tileHeight,
            isActive = isActive,
            isUnavailable = isUnavailable,
            label = uiState.label,
            secondaryLabel = meaningfulSubtitle,
            contentDescriptionText = uiState.accessibilityUiState.contentDescription,
            stateDescriptionText = uiState.accessibilityUiState.stateDescription,
            onClick = {
                if (!isUnavailable) {
                    tile.mainClick(null)
                }
            },
            onLongClick =
                if (uiState.handlesSettingsClick) {
                    { tile.settingsClick(null) }
                } else {
                    null
                },
            iconContent = {
                SmallTileContent(
                    iconProvider = { resolveTileIcon(iconProvider) },
                    color = iconTint,
                    size = { iconSize },
                )
            },
            modifier = modifier,
        )
    }
}

/**
 * Built-in BB10 Variant A `亮度` / `Brightness` split tile:
 * - Left square box toggles the inline accordion slider directly beneath its row.
 * - Right label box jumps directly into Display Settings (dismissing shade).
 */
@Composable
fun BB10BrightnessTile(
    expanded: Boolean,
    tileHeight: Dp,
    onToggleSlider: () -> Unit,
    onOpenDisplaySettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    val label = stringResource(R.string.bb10_qs_brightness)
    val settingsCd = stringResource(R.string.bb10_qs_display_settings_cd)
    val iconSize = (tileHeight * 0.56f).coerceIn(16.dp, 36.dp)
    val iconTint = if (expanded) palette.activeAccent else palette.primaryText

    BB10VariantATileShell(
        tileHeight = tileHeight,
        isActive = expanded,
        isUnavailable = false,
        label = label,
        secondaryLabel = null,
        iconContentDescription = label,
        stateDescriptionText = settingsCd,
        onLeftToggleClick = onToggleSlider,
        onRightSettingsClick = onOpenDisplaySettings,
        iconContent = {
            BB10VectorResourceIcon(
                resId = R.drawable.ic_brightness_full,
                tint = iconTint,
                iconSize = iconSize,
            )
        },
        modifier = modifier,
    )
}

/**
 * Built-in BB10 Variant B `编辑快捷设置` / `Edit Quick Settings` tile permanently appended at
 * the end of the grid; launches native Compose EditMode for adding, removing, and reordering tiles.
 */
@Composable
fun BB10EditQsTile(
    tileHeight: Dp,
    onEditClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    val label = stringResource(R.string.bb10_qs_edit_tiles)
    val iconSize = (tileHeight * 0.56f).coerceIn(16.dp, 36.dp)

    BB10VariantBTileShell(
        tileHeight = tileHeight,
        isActive = false,
        isUnavailable = false,
        label = label,
        secondaryLabel = null,
        contentDescriptionText = label,
        stateDescriptionText = "",
        onClick = onEditClick,
        onLongClick = null,
        iconContent = {
            BB10VectorResourceIcon(
                resId = R.drawable.ic_edit,
                tint = palette.primaryText,
                iconSize = iconSize,
            )
        },
        modifier = modifier,
    )
}

@Composable
private fun BB10VariantATileShell(
    tileHeight: Dp,
    isActive: Boolean,
    isUnavailable: Boolean,
    label: String,
    secondaryLabel: String?,
    iconContentDescription: String,
    stateDescriptionText: String,
    onLeftToggleClick: () -> Unit,
    onRightSettingsClick: () -> Unit,
    iconContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    val leftBg =
        if (isActive && !isUnavailable) {
            palette.tileActiveBg
        } else {
            palette.tileInactiveBg
        }
    val primaryColor = if (isUnavailable) palette.unavailableText else palette.primaryText
    val secondaryColor = if (isUnavailable) palette.unavailableText else palette.secondaryText
    val density = LocalDensity.current
    val hasSecondary = !secondaryLabel.isNullOrBlank()
    val splitGapWidth = (tileHeight * 0.072f).coerceIn(2.dp, 4.dp)
    val labelStartPadding = (tileHeight * 0.22f).coerceIn(6.dp, 14.dp)
    val labelEndPadding = (tileHeight * 0.12f).coerceIn(4.dp, 8.dp)
    val (primaryFontSize, secondaryFontSize) =
        remember(density, tileHeight, hasSecondary) {
            with(density) {
                val basePrimaryPx = (tileHeight.value * 0.31f).coerceIn(11f, 18f).sp.toPx()
                val baseSecondaryPx = (tileHeight.value * 0.255f).coerceIn(9.5f, 14.5f).sp.toPx()
                val maxPrimaryPx =
                    (tileHeight * if (hasSecondary) 0.44f else 0.62f).toPx().coerceAtLeast(1f)
                val maxSecondaryPx = (tileHeight * 0.34f).toPx().coerceAtLeast(1f)
                Pair(
                    min(basePrimaryPx, maxPrimaryPx).toSp(),
                    min(baseSecondaryPx, maxSecondaryPx).toSp(),
                )
            }
        }

    Row(
        modifier = modifier.fillMaxWidth().height(tileHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left square toggle box (ONLY this square gets #2F2F2F fill + 2.5dp #00A8DF bottom bar).
        Box(
            modifier =
                Modifier.size(tileHeight)
                    .background(leftBg)
                    .clickable(
                        enabled = !isUnavailable,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Switch,
                        onClick = onLeftToggleClick,
                    )
                    .semantics {
                        contentDescription = iconContentDescription
                        if (stateDescriptionText.isNotEmpty()) {
                            stateDescription = stateDescriptionText
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            iconContent()
            if (isActive && !isUnavailable) {
                Box(
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(BB10TileTokens.ActiveBottomBarHeight)
                            .background(palette.activeAccent)
                )
            }
        }

        // Crisp vertical split gap matching panel background.
        Spacer(
            modifier =
                Modifier.width(splitGapWidth)
                    .fillMaxHeight()
                    .background(palette.panelBg)
        )

        // Right label box: ALWAYS inactive tile surface (never gets accent bar); taps open settings.
        Column(
            modifier =
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .background(palette.tileInactiveBg)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = onRightSettingsClick,
                    )
                    .padding(
                        start = labelStartPadding,
                        end = labelEndPadding,
                    ),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = label,
                color = primaryColor,
                fontSize = primaryFontSize,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                lineHeight = (primaryFontSize.value + 1.5f).sp,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
            )
            if (hasSecondary) {
                Text(
                    text = secondaryLabel!!,
                    color = secondaryColor,
                    fontSize = secondaryFontSize,
                    fontWeight = FontWeight.Normal,
                    fontFamily = FontFamily.SansSerif,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = (secondaryFontSize.value + 1.5f).sp,
                    style =
                        TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BB10VariantBTileShell(
    tileHeight: Dp,
    isActive: Boolean,
    isUnavailable: Boolean,
    label: String,
    secondaryLabel: String?,
    contentDescriptionText: String,
    stateDescriptionText: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    iconContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    val tileBg =
        if (isActive && !isUnavailable) {
            palette.tileActiveBg
        } else {
            palette.tileInactiveBg
        }
    val primaryColor = if (isUnavailable) palette.unavailableText else palette.primaryText
    val secondaryColor = if (isUnavailable) palette.unavailableText else palette.secondaryText
    val density = LocalDensity.current
    val hasSecondary = !secondaryLabel.isNullOrBlank()
    val splitGapWidth = (tileHeight * 0.072f).coerceIn(2.dp, 4.dp)
    val labelStartPadding = (tileHeight * 0.22f).coerceIn(6.dp, 14.dp)
    val labelEndPadding = (tileHeight * 0.12f).coerceIn(4.dp, 8.dp)
    val (primaryFontSize, secondaryFontSize) =
        remember(density, tileHeight, hasSecondary) {
            with(density) {
                val basePrimaryPx = (tileHeight.value * 0.31f).coerceIn(11f, 18f).sp.toPx()
                val baseSecondaryPx = (tileHeight.value * 0.255f).coerceIn(9.5f, 14.5f).sp.toPx()
                val maxPrimaryPx =
                    (tileHeight * if (hasSecondary) 0.44f else 0.62f).toPx().coerceAtLeast(1f)
                val maxSecondaryPx = (tileHeight * 0.34f).toPx().coerceAtLeast(1f)
                Pair(
                    min(basePrimaryPx, maxPrimaryPx).toSp(),
                    min(baseSecondaryPx, maxSecondaryPx).toSp(),
                )
            }
        }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(tileHeight)
                .background(tileBg)
                .combinedClickable(
                    enabled = !isUnavailable,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .semantics {
                    role = Role.Button
                    contentDescription = contentDescriptionText
                    if (stateDescriptionText.isNotEmpty()) {
                        stateDescription = stateDescriptionText
                    }
                }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Icon centered in the exact same left square footprint as Variant A.
            Box(
                modifier = Modifier.size(tileHeight),
                contentAlignment = Alignment.Center,
            ) {
                iconContent()
            }

            // Keep text column aligned to the exact same X axis as Variant A tiles
            // (tileHeight + splitGapWidth + labelStartPadding).
            Spacer(modifier = Modifier.width(splitGapWidth))

            Column(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .padding(
                            start = labelStartPadding,
                            end = labelEndPadding,
                        ),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = label,
                    color = primaryColor,
                    fontSize = primaryFontSize,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.SansSerif,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = (primaryFontSize.value + 1.5f).sp,
                    style =
                        TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                )
                if (hasSecondary) {
                    Text(
                        text = secondaryLabel!!,
                        color = secondaryColor,
                        fontSize = secondaryFontSize,
                        fontWeight = FontWeight.Normal,
                        fontFamily = FontFamily.SansSerif,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = (secondaryFontSize.value + 1.5f).sp,
                        style =
                            TextStyle(
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                    )
                }
            }
        }

        // Full-width accent bar along the bottom edge when active.
        if (isActive && !isUnavailable) {
            Box(
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(BB10TileTokens.ActiveBottomBarHeight)
                        .background(palette.activeAccent)
            )
        }
    }
}

@Composable
private fun BB10VectorResourceIcon(
    @DrawableRes resId: Int,
    tint: Color,
    iconSize: Dp,
) {
    Icon(
        painter = painterResource(resId),
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(iconSize),
    )
}

private fun Context.resolveTileIcon(iconProvider: IconProvider): SysUiIcon {
    return iconProvider.icon?.let { qsIcon ->
        if (qsIcon is QSTileImpl.ResourceIcon) {
            SysUiIcon.Resource(qsIcon.resId, null)
        } else {
            SysUiIcon.Loaded(qsIcon.getDrawable(this), null)
        }
    } ?: SysUiIcon.Resource(R.drawable.ic_error_outline, null)
}
