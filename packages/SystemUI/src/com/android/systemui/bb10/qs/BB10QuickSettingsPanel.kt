/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.qs.panels.ui.compose.TileListener
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.res.R
import com.android.systemui.statusbar.StatusBarState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private const val BB10_PANEL_HEIGHT_FRACTION = 0.875f
private const val BB10_TILES_PER_PAGE = 12
private const val BB10_COLUMNS = 2
private const val BB10_ROWS_PER_PAGE = 6

private sealed interface BB10GridItem {
    val key: String

    data class SystemTile(val tileViewModel: TileViewModel) : BB10GridItem {
        override val key: String
            get() = "tile_${tileViewModel.spec.spec}"
    }

    data object BrightnessTile : BB10GridItem {
        override val key: String = "bb10_brightness"
    }

    data object EditQsTile : BB10GridItem {
        override val key: String = "bb10_edit_qs"
    }
}

/**
 * BlackBerry 10 OS 10.3 (Passport) Quick Settings Dropdown Panel with adaptive Dark & Light themes:
 * - Leaves `y = 0 .. statusBarHeight` 100% transparent so the genuine system `PhoneStatusBarView`
 *   (or `BB10LockscreenStatusBarView` Row 1 on Lockscreen) stays completely untouched and stationary
 *   with zero duplication, zero cross-fade, and zero pixel shift.
 * - Top `statusBarHeight .. 87.5% H` crisp 0dp flat drawer (zero blur) sliding straight out from
 *   underneath the real status bar 1:1 with finger pull.
 * - Exposed bottom `12.5%` underlying app/home preview dimmed with clickable scrim.
 * - Left-aligned date header (right side strictly blank), `1dp` divider, conditional active media
 *   bar, centered pagination dots, `HorizontalPager` 2-col × 6-row grid (Variant A split + Variant B
 *   unified tiles, inline accordion Brightness slider, permanently appended Edit Quick Settings tile
 *   -> native EditMode), and centered 3-bar (`≡`) bottom grabber footer.
 */
@Composable
fun BB10QuickSettingsPanel(
    viewModel: QSFragmentComposeViewModel,
    onScrollCapabilityChanged: (canScrollForward: Boolean, canScrollBackward: Boolean) -> Unit,
    onScrollableGridBoundsChanged: (IntRect) -> Unit = {},
    parentTopOnScreenPx: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val dependencies = viewModel.bb10Dependencies
    val isDarkTheme = isSystemInDarkTheme()
    val palette = if (isDarkTheme) BB10QsDarkPalette else BB10QsLightPalette

    val expansionFraction = viewModel.bb10PanelExpansionFraction
    val collapsePanel = {
        if (viewModel.statusBarState == StatusBarState.KEYGUARD) {
            if (viewModel.isQsExpanded) {
                viewModel.collapseExpandAccessibilityAction?.run()
            }
        } else {
            dependencies.collapseShade()
        }
    }
    val isListening: () -> Boolean =
        remember(viewModel) {
                derivedStateOf {
                    viewModel.isQsVisibleAndAnyShadeExpanded &&
                        viewModel.bb10PanelExpansionFraction > 0f &&
                        !viewModel.isEditing
                }
            }
            .let { state -> { state.value } }

    val tileViewModels = viewModel.containerViewModel.tileGridViewModel.tileViewModels
    TileListener(tiles = tileViewModels, listeningEnabled = isListening)

    var brightnessExpanded by remember { mutableStateOf(false) }
    var isDraggingBrightness by remember { mutableStateOf(false) }
    var isPanelOpen by remember { mutableStateOf(false) }

    // Auto-collapse brightness accordion and dismiss any lingering bottom Peek date bar whenever
    // the BB10 Quick Settings shade opens/closes.
    LaunchedEffect(viewModel) {
        snapshotFlow {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    viewModel.bb10PanelExpansionFraction > 0f
            }
            .collect { open ->
                isPanelOpen = open
                if (open) {
                    dependencies.dismissPeekStatusBarIfActive()
                    viewModel.onQSOpen()
                } else {
                    brightnessExpanded = false
                    isDraggingBrightness = false
                    onScrollCapabilityChanged(false, false)
                }
            }
    }

    // Build ordered grid items: live user tiles + BB10 Brightness tile + built-in Edit QS tile.
    val gridItems =
        remember(tileViewModels, viewModel.isBrightnessSliderVisible) {
            buildList<BB10GridItem> {
                val systemItems = tileViewModels.map { BB10GridItem.SystemTile(it) }
                if (viewModel.isBrightnessSliderVisible) {
                    // Place Brightness on Page 1 when <= 10 tiles, or at Page 2 Row 1 Col 1 (index 12)
                    // when >= 12 tiles (matching real Passport Screenshot 2), with zero empty gaps.
                    val insertIndex =
                        if (systemItems.size >= BB10_TILES_PER_PAGE) {
                            BB10_TILES_PER_PAGE
                        } else {
                            systemItems.size
                        }
                    addAll(systemItems.subList(0, insertIndex))
                    add(BB10GridItem.BrightnessTile)
                    if (insertIndex < systemItems.size) {
                        addAll(systemItems.subList(insertIndex, systemItems.size))
                    }
                } else {
                    addAll(systemItems)
                }
                add(BB10GridItem.EditQsTile)
            }
        }

    val pages = remember(gridItems) { gridItems.chunked(BB10_TILES_PER_PAGE) }
    val pageCount = pages.size.coerceAtLeast(1)
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { pageCount })

    // Keep pager page within bounds if user removes tiles in EditMode.
    LaunchedEffect(pageCount) {
        if (pagerState.currentPage >= pageCount) {
            pagerState.scrollToPage((pageCount - 1).coerceAtLeast(0))
        }
    }

    // Classify horizontal BB10 QS page swipes for BrightLineFalsingManager on Lockscreen so
    // non-tile gestures never accumulate "unclassified" false-touch belief.
    LaunchedEffect(pagerState) {
        var wasScrollingByUser = false
        snapshotFlow { pagerState.isScrollInProgress }.collect { inProgress ->
            if (inProgress) {
                wasScrollingByUser = true
            } else if (wasScrollingByUser) {
                wasScrollingByUser = false
                viewModel.recordBB10QsHorizontalSwipe()
            }
        }
    }

    val tickMillis = rememberBB10ClockTickMillis(isActive = isListening())
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val locale = configuration.locales[0] ?: Locale.getDefault()
    val headerDateText = remember(tickMillis, locale) { formatBB10HeaderDate(tickMillis, locale) }

    val unlockedStatusBarHeightPx =
        remember(context, configuration.densityDpi, configuration.orientation) {
            val fromSysBar = SystemBarUtils.getStatusBarHeight(context)
            if (fromSysBar > 0) {
                fromSysBar
            } else {
                context.resources.getDimensionPixelSize(
                    com.android.internal.R.dimen.status_bar_height
                )
            }
        }
    val dm = context.resources.displayMetrics
    val lockscreenRow1HeightPx =
        remember(unlockedStatusBarHeightPx, dm.widthPixels, dm.heightPixels) {
            val u = (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
            max(unlockedStatusBarHeightPx, (72f * u).roundToInt())
        }
    val targetStatusBarBottomPx =
        if (viewModel.statusBarState == StatusBarState.SHADE) {
            unlockedStatusBarHeightPx
        } else {
            lockscreenRow1HeightPx
        }
    var placedRootTopOnScreenPx by remember { mutableStateOf<Int?>(null) }
    val rootTopOnScreenPx = placedRootTopOnScreenPx ?: parentTopOnScreenPx
    val effectiveTopInsetPx = (targetStatusBarBottomPx - rootTopOnScreenPx).coerceAtLeast(0)
    val effectiveTopInsetDp = with(density) { effectiveTopInsetPx.toDp() }

    val showActiveMedia =
        viewModel.isMediaPlaying && (viewModel.qqsMediaVisible || viewModel.qsMediaVisible)
    val collapseCd = stringResource(R.string.bb10_qs_collapse_cd)

    CompositionLocalProvider(LocalBB10QsPalette provides palette) {
        BoxWithConstraints(
            modifier =
                modifier
                    .fillMaxSize()
                    .onPlaced { coordinates ->
                        placedRootTopOnScreenPx = coordinates.positionOnScreen().y.roundToInt()
                    }
        ) {
            val rootWidth = maxWidth
            val rootHeight = maxHeight
            val panelTotalHeight = rootHeight * BB10_PANEL_HEIGHT_FRACTION
            val drawerBodyHeight = (panelTotalHeight - effectiveTopInsetDp).coerceAtLeast(1.dp)

            // Responsive chrome proportions: 1:1 with Passport 10.3 at default 416dpi (~554dp),
            // scaling gracefully across Developer Options smallest-width overrides (320dp..800dp).
            val dateRowHeight = (drawerBodyHeight * 0.059f).coerceIn(22.dp, 36.dp)
            val dateBottomPadding = (dateRowHeight * 0.18f).coerceIn(2.dp, 6.dp)
            val dateFontSize =
                remember(density, drawerBodyHeight, dateRowHeight, dateBottomPadding) {
                    with(density) {
                        val scale = (drawerBodyHeight.value / 460f).coerceIn(0.85f, 1.25f)
                        val desiredPx = (13f * scale).sp.toPx()
                        val maxPx =
                            ((dateRowHeight - dateBottomPadding).toPx() * 0.72f).coerceAtLeast(1f)
                        min(desiredPx, maxPx).toSp()
                    }
                }
            val dotsRowHeight = (drawerBodyHeight * 0.039f).coerceIn(14.dp, 24.dp)
            val grabberHeight = (drawerBodyHeight * 0.065f).coerceIn(22.dp, 36.dp)
            val gridHorizontalPadding = (rootWidth * 0.020f).coerceIn(6.dp, 16.dp)
            val gridColumnGap = (rootWidth * 0.022f).coerceIn(6.dp, 16.dp)

            // Layer 0: Below-status-bar dim scrim (`y = effectiveTopInsetDp .. H`) revealing crisp
            // unblurred underlying screen in the bottom 12.5%, leaving `y = 0 .. statusBarBottom`
            // 100% transparent so the real system status bar stays completely untouched.
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .padding(top = effectiveTopInsetDp)
                        .background(
                            Color.Black.copy(alpha = palette.scrimMaxAlpha * expansionFraction)
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Button,
                            onClick = {
                                viewModel.recordBB10QsTap()
                                collapsePanel()
                            },
                        )
                        .semantics { contentDescription = collapseCd }
            )

            // Layer 1: Clipped drawer viewport strictly below the genuine system status bar
            // (`y = effectiveTopInsetDp .. 87.5% H`). The drawer slides smoothly straight out from
            // beneath the real status bar with zero duplicate bar and zero visual flicker.
            Box(
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = effectiveTopInsetDp)
                        .fillMaxWidth()
                        .height(drawerBodyHeight)
                        .clipToBounds()
            ) {
                Column(
                    modifier =
                        Modifier.fillMaxSize()
                            .layout { measurable, constraints ->
                                val p = measurable.measure(constraints)
                                layout(p.width, p.height) {
                                    if (expansionFraction > 0.001f) {
                                        p.placeRelative(
                                            0,
                                            -((1f - expansionFraction) * p.height).roundToInt(),
                                        )
                                    }
                                }
                            }
                            .background(palette.panelBg)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                            .onPlaced { coordinates ->
                                val pos = coordinates.positionOnScreen()
                                viewModel.applyNewQsScrollerBounds(
                                    left = pos.x,
                                    top = targetStatusBarBottomPx.toFloat(),
                                    right = pos.x + coordinates.size.width,
                                    bottom =
                                        (pos.y + coordinates.size.height).coerceAtLeast(
                                            targetStatusBarBottomPx.toFloat()
                                        ),
                                )
                            }
                ) {
                    Spacer(modifier = Modifier.fillMaxWidth().height(0.75.dp))

                    // 1. Date Header Row (left-aligned flush with battery edge; right side blank).
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(dateRowHeight)
                                .padding(start = 5.dp, end = 5.dp, bottom = dateBottomPadding),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = headerDateText,
                            color = palette.dateText,
                            fontSize = dateFontSize,
                            fontWeight = FontWeight.Light,
                            fontFamily = FontFamily.SansSerif,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style =
                                TextStyle(
                                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                                ),
                        )
                    }

                    // 2. Full-width 1dp Header Divider.
                    Box(
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(1.dp)
                                .background(palette.headerDivider)
                    )

                // 3. Conditional Active Media Bar (only rendered when active media exists).
                if (showActiveMedia) {
                    BB10MediaBar(
                        mediaHost = viewModel.qsMediaHost,
                        mediaViewModelFactory = viewModel.mediaViewModelFactory,
                        behavior = viewModel.qsMediaUiBehavior,
                        onSwipeToDismiss = viewModel::onMediaSwipeToDismiss,
                        visible = isListening,
                        expansion = { expansionFraction },
                    )
                }

                // 4. Centered Pagination Dots.
                BB10PaginationDots(
                    pageCount = pageCount,
                    currentPage = pagerState.currentPage,
                    rowHeight = dotsRowHeight,
                    onSelectPage = { targetPage ->
                        viewModel.recordBB10QsTap()
                        coroutineScope.launch { pagerState.animateScrollToPage(targetPage) }
                    },
                )

                // 5. Horizontal Paginated 2-Column × 6-Row Tile Grid.
                BoxWithConstraints(
                    modifier =
                        Modifier.weight(1f)
                            .fillMaxWidth()
                            .onPlaced { coordinates ->
                                val rect = coordinates.boundsInRoot()
                                onScrollableGridBoundsChanged(
                                    IntRect(
                                        left = rect.left.roundToInt(),
                                        top = rect.top.roundToInt(),
                                        right = rect.right.roundToInt(),
                                        bottom = rect.bottom.roundToInt(),
                                    )
                                )
                            }
                ) {
                    val verticalRowGap: Dp = (maxHeight * 0.047f).coerceIn(4.dp, 22.dp)
                    val computedTileHeight: Dp =
                        ((maxHeight - verticalRowGap * (BB10_ROWS_PER_PAGE - 1) - 4.dp) /
                                BB10_ROWS_PER_PAGE)
                            .coerceIn(24.dp, 68.dp)
                    val sliderRowHeight: Dp =
                        (computedTileHeight + verticalRowGap).coerceIn(36.dp, 84.dp)

                    HorizontalPager(
                        state = pagerState,
                        userScrollEnabled = !isDraggingBrightness,
                        beyondViewportPageCount = 1,
                        modifier = Modifier.fillMaxSize(),
                    ) { pageIndex ->
                        val pageItems = pages.getOrElse(pageIndex) { emptyList() }
                        val rows = remember(pageItems) { pageItems.chunked(BB10_COLUMNS) }
                        val pageScrollState = rememberScrollState()
                        val brightnessRowIndex =
                            remember(rows) {
                                rows.indexOfFirst { row ->
                                    row.any { it is BB10GridItem.BrightnessTile }
                                }
                            }

                        LaunchedEffect(isPanelOpen) {
                            if (!isPanelOpen) {
                                pageScrollState.scrollTo(0)
                            }
                        }

                        // Auto-scroll when expanding the Brightness accordion near the bottom of a
                        // full page (e.g., Row 5/6 with 10-11 system tiles) so the slider is revealed.
                        LaunchedEffect(
                            brightnessExpanded,
                            pagerState.currentPage,
                            pageIndex,
                            brightnessRowIndex,
                        ) {
                            if (
                                brightnessExpanded &&
                                    pagerState.currentPage == pageIndex &&
                                    brightnessRowIndex >= 3
                            ) {
                                var lastMax = -1
                                snapshotFlow { pageScrollState.maxValue }.collect { maxVal ->
                                    if (maxVal > 0 && maxVal > lastMax) {
                                        lastMax = maxVal
                                        val target =
                                            if (brightnessRowIndex >= rows.lastIndex) {
                                                maxVal
                                            } else {
                                                (maxVal * (brightnessRowIndex + 1) /
                                                        rows.size.coerceAtLeast(1))
                                                    .coerceIn(0, maxVal)
                                            }
                                        if (pageScrollState.value < target) {
                                            pageScrollState.scrollTo(target)
                                        }
                                    }
                                }
                            }
                        }

                        LaunchedEffect(pagerState.currentPage, pageIndex, pageScrollState) {
                            if (pagerState.currentPage == pageIndex) {
                                snapshotFlow {
                                        Pair(
                                            pageScrollState.canScrollForward,
                                            pageScrollState.canScrollBackward,
                                        )
                                    }
                                    .collect { (forward, backward) ->
                                        onScrollCapabilityChanged(forward, backward)
                                    }
                            }
                        }

                        Column(
                            modifier =
                                Modifier.fillMaxSize()
                                    .verticalScroll(pageScrollState)
                                    .padding(horizontal = gridHorizontalPadding),
                            verticalArrangement = Arrangement.spacedBy(verticalRowGap),
                        ) {
                            rows.forEach { rowItems ->
                                val rowContainsBrightness =
                                    rowItems.any { it is BB10GridItem.BrightnessTile }

                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement =
                                            Arrangement.spacedBy(gridColumnGap),
                                    ) {
                                        for (colIndex in 0 until BB10_COLUMNS) {
                                            val item = rowItems.getOrNull(colIndex)
                                            Box(modifier = Modifier.weight(1f)) {
                                                when (item) {
                                                    is BB10GridItem.SystemTile -> {
                                                        BB10SystemTile(
                                                            tile = item.tileViewModel,
                                                            tileHeight = computedTileHeight,
                                                        )
                                                    }
                                                    BB10GridItem.BrightnessTile -> {
                                                        BB10BrightnessTile(
                                                            expanded = brightnessExpanded,
                                                            tileHeight = computedTileHeight,
                                                            onToggleSlider = {
                                                                viewModel.recordBB10QsTap()
                                                                brightnessExpanded =
                                                                    !brightnessExpanded
                                                            },
                                                            onOpenDisplaySettings = {
                                                                viewModel.recordBB10QsTap()
                                                                dependencies.openDisplaySettings()
                                                            },
                                                        )
                                                    }
                                                    BB10GridItem.EditQsTile -> {
                                                        BB10EditQsTile(
                                                            tileHeight = computedTileHeight,
                                                            onEditClick = {
                                                                viewModel.recordBB10QsTap()
                                                                brightnessExpanded = false
                                                                if (
                                                                    viewModel.statusBarState !=
                                                                        StatusBarState.SHADE
                                                                ) {
                                                                    dependencies.activityStarter
                                                                        .postQSRunnableDismissingKeyguard {
                                                                            viewModel
                                                                                .containerViewModel
                                                                                .editModeViewModel
                                                                                .startEditing()
                                                                        }
                                                                } else {
                                                                    viewModel.containerViewModel
                                                                        .editModeViewModel
                                                                        .startEditing()
                                                                }
                                                            },
                                                        )
                                                    }
                                                    null -> {
                                                        Spacer(
                                                            modifier =
                                                                Modifier.fillMaxWidth()
                                                                    .height(computedTileHeight)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    // Inline full-width Brightness Accordion Slider directly below
                                    // the row containing the Brightness tile.
                                    if (rowContainsBrightness) {
                                        AnimatedVisibility(
                                            visible = brightnessExpanded,
                                            enter = expandVertically() + fadeIn(),
                                            exit = shrinkVertically() + fadeOut(),
                                        ) {
                                            BB10BrightnessAccordionRow(
                                                viewModel =
                                                    viewModel.containerViewModel
                                                        .brightnessSliderViewModel,
                                                rowHeight = sliderRowHeight,
                                                onDraggingChanged = { dragging ->
                                                    isDraggingBrightness = dragging
                                                },
                                                modifier = Modifier.padding(top = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                    // 6. Bottom Grabber Footer: centered BB10 3-bar horizontal grip handle (≡).
                    BB10BottomGrabberFooter(
                        contentDescriptionText = collapseCd,
                        footerHeight = grabberHeight,
                        onCollapseClick = {
                            viewModel.recordBB10QsTap()
                            collapsePanel()
                        },
                    )

                    if (palette.bottomEdgeDivider != Color.Transparent) {
                        Box(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .height(0.75.dp)
                                    .background(palette.bottomEdgeDivider)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Observes clock, date, timezone, and locale broadcasts and emits updated epoch millis so the
 * BB10 dropdown date header stays synchronized in real time across midnight/locale changes.
 */
@Composable
private fun rememberBB10ClockTickMillis(isActive: Boolean): Long {
    val context = LocalContext.current
    var tickMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }

    DisposableEffect(context, isActive) {
        tickMillis = System.currentTimeMillis()
        if (!isActive) {
            return@DisposableEffect onDispose {}
        }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    tickMillis = System.currentTimeMillis()
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
        context.registerReceiver(receiver, filter)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
    return tickMillis
}

/** Formats the left-aligned BB10 dropdown date row (e.g. `2月26日星期一` in zh, `Monday, February 26` in en). */
private fun formatBB10HeaderDate(epochMillis: Long, locale: Locale = Locale.getDefault()): String {
    val date = Date(epochMillis)
    if (locale.language.equals("zh", ignoreCase = true)) {
        return SimpleDateFormat("M月d日EEEE", locale).format(date)
    }
    val pattern = DateFormat.getBestDateTimePattern(locale, "MMMMEEEEd")
    return SimpleDateFormat(pattern, locale).format(date)
}

@Composable
private fun BB10PaginationDots(
    pageCount: Int,
    currentPage: Int,
    rowHeight: Dp,
    onSelectPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    val dotSize = (rowHeight * 0.22f).coerceIn(3.5.dp, 5.dp)
    Row(
        modifier = modifier.fillMaxWidth().height(rowHeight),
        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until pageCount) {
            Box(
                modifier =
                    Modifier.size(dotSize)
                        .clip(CircleShape)
                        .background(if (i == currentPage) palette.dotActive else palette.dotInactive)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onSelectPage(i) },
                        )
            )
        }
    }
}

@Composable
private fun BB10BottomGrabberFooter(
    contentDescriptionText: String,
    footerHeight: Dp,
    onCollapseClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(footerHeight)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onCollapseClick,
                )
                .semantics { contentDescription = contentDescriptionText },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            repeat(3) {
                Box(
                    modifier =
                        Modifier.width(26.dp)
                            .height(1.5.dp)
                            .background(palette.grabberBar)
                )
            }
        }
    }
}
