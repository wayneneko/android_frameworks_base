/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.brightness.domain.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.res.R
import com.android.systemui.util.policy.PolicyRestriction
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Full-width inline accordion brightness slider matching BlackBerry 10 OS 10.3 (Passport),
 * adapting automatically to Dark and Light themes via [LocalBB10QsPalette].
 *
 * Updates display brightness directly via [BrightnessSliderViewModel.onDrag] without invoking
 * Android's floating brightness mirror so the BB10 dropdown remains visible while scrubbing.
 */
@Composable
fun BB10BrightnessAccordionRow(
    viewModel: BrightnessSliderViewModel,
    rowHeight: Dp,
    onDraggingChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val palette = LocalBB10QsPalette.current
    val sliderCd = stringResource(R.string.bb10_qs_brightness_slider_cd)

    val minGamma = viewModel.minBrightness.value
    val maxGamma = viewModel.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val externalGamma = viewModel.currentBrightness.value
    val restriction by
        viewModel.policyRestriction.collectAsStateWithLifecycle(
            initialValue = PolicyRestriction.NoRestriction
        )
    val overriddenByWindow by viewModel.brightnessOverriddenByWindow.collectAsStateWithLifecycle()

    var isDragging by remember { mutableStateOf(false) }
    var sliderGamma by remember {
        mutableIntStateOf(
            if (externalGamma == BrightnessSliderViewModel.initialValue.value) {
                (minGamma + maxGamma) / 2
            } else {
                externalGamma.coerceIn(minGamma, maxGamma)
            }
        )
    }

    // Keep slider synchronized with external brightness changes when not actively scrubbing.
    LaunchedEffect(externalGamma, isDragging) {
        if (!isDragging && externalGamma != BrightnessSliderViewModel.initialValue.value) {
            sliderGamma = externalGamma.coerceIn(minGamma, maxGamma)
        }
    }

    val fraction =
        ((sliderGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
    val thumbRadiusDp = (rowHeight * 0.16f).coerceIn(7.dp, 12.dp)

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(rowHeight)
                .background(palette.sliderBg)
                .systemGestureExclusion()
                .padding(horizontal = 4.dp)
                .semantics {
                    contentDescription = sliderCd
                    progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                    setProgress { target ->
                        val restricted = restriction as? PolicyRestriction.Restricted
                        if (restricted != null) {
                            viewModel.showPolicyRestrictionDialog(restricted)
                            return@setProgress false
                        }
                        val next =
                            (minGamma + target.coerceIn(0f, 1f) * (maxGamma - minGamma))
                                .roundToInt()
                                .coerceIn(minGamma, maxGamma)
                        sliderGamma = next
                        coroutineScope.launch {
                            viewModel.onDrag(Drag.Stopped(GammaBrightness(next)))
                        }
                        true
                    }
                }
                .pointerInput(minGamma, maxGamma, restriction, overriddenByWindow, thumbRadiusDp) {
                    val thumbRadiusPx = thumbRadiusDp.toPx()
                    fun xToGamma(x: Float): Int {
                        val usableWidth = (size.width - thumbRadiusPx * 2f).coerceAtLeast(1f)
                        val normalized = ((x - thumbRadiusPx) / usableWidth).coerceIn(0f, 1f)
                        return (minGamma + normalized * (maxGamma - minGamma))
                            .roundToInt()
                            .coerceIn(minGamma, maxGamma)
                    }

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val restricted = restriction as? PolicyRestriction.Restricted
                        if (restricted != null) {
                            down.consume()
                            viewModel.showPolicyRestrictionDialog(restricted)
                            return@awaitEachGesture
                        }

                        down.consume()
                        isDragging = true
                        onDraggingChanged(true)

                        if (overriddenByWindow) {
                            viewModel.showToast(
                                context,
                                com.android.internal.R.string.brightness_unable_adjust_msg,
                            )
                        }

                        var currentVal = xToGamma(down.position.x)
                        sliderGamma = currentVal
                        coroutineScope.launch {
                            viewModel.onDrag(Drag.Dragging(GammaBrightness(currentVal)))
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change =
                                    event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val updatedVal = xToGamma(change.position.x)
                                if (updatedVal != currentVal) {
                                    currentVal = updatedVal
                                    sliderGamma = updatedVal
                                    coroutineScope.launch {
                                        viewModel.onDrag(Drag.Dragging(GammaBrightness(updatedVal)))
                                    }
                                }
                            }
                        } finally {
                            isDragging = false
                            onDraggingChanged(false)
                            viewModel.emitBrightnessTouchForFalsing()
                            coroutineScope.launch {
                                viewModel.onDrag(Drag.Stopped(GammaBrightness(currentVal)))
                            }
                        }
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val thumbRadius = thumbRadiusDp.toPx()
            val trackStartX = thumbRadius
            val trackEndX = (size.width - thumbRadius).coerceAtLeast(trackStartX)
            val centerY = size.height / 2f
            val thumbX = trackStartX + (trackEndX - trackStartX) * fraction

            // Inactive right track (1.8dp).
            drawLine(
                color = palette.sliderInactiveTrack,
                start = Offset(trackStartX, centerY),
                end = Offset(trackEndX, centerY),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Butt,
            )

            // Active left track (2.5dp).
            if (thumbX > trackStartX) {
                drawLine(
                    color = palette.sliderActiveTrack,
                    start = Offset(trackStartX, centerY),
                    end = Offset(thumbX, centerY),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Butt,
                )
            }

            // Flat circular thumb (zero border, zero elevation shadow).
            drawCircle(
                color = palette.sliderThumb,
                radius = thumbRadius,
                center = Offset(thumbX, centerY),
            )
        }
    }
}
