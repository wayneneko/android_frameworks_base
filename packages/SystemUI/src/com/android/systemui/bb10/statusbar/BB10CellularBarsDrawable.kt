/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.statusbar

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import com.android.internal.policy.SystemBarUtils
import com.android.settingslib.mobile.TelephonyIcons
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Custom BB10 OS 10.3 stepped vertical cellular signal bars drawable.
 *
 * Replaces Android's filled triangle with 4 (or 5 matching max level) ascending stepped vertical
 * rectangular bars (`0.5dp` subtle corners): active bars render at 100% tint alpha, unfilled bars
 * render at 32% tint alpha.
 */
class BB10CellularBarsDrawable(context: Context) : Drawable() {

    private val resources = context.resources
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barRect = RectF()

    private var activeLevel: Int = 0
    private var maxBars: Int = 4
    private var tintColor: Int = Color.WHITE
    private var drawableAlpha: Int = 255

    private fun resolveGridUnit(): Float = BB10RatTextMapper.resolveGridUnit(resources)

    private fun resolveBarWidthPx(u: Float, bars: Int): Int {
        val targetU = if (bars >= 5) FIVE_BAR_WIDTH_U else FOUR_BAR_WIDTH_U
        return (targetU * u).roundToInt().coerceAtLeast(2)
    }

    private fun resolveGapPx(u: Float): Int = (BAR_GAP_U * u).roundToInt().coerceAtLeast(1)

    private fun resolvePadXPx(u: Float): Int = (HORIZONTAL_PAD_U * u).roundToInt().coerceAtLeast(0)

    /**
     * Updates the displayed cellular bar count and active signal level.
     *
     * Note: [numberOfLevels] in Android's [SignalIconModel] includes level 0 (e.g., `5` means
     * levels `0..4`, so `4` stepped bars; `6` means levels `0..5`, so `5` stepped bars).
     */
    fun setSignalState(level: Int, numberOfLevels: Int) {
        val targetBars = (numberOfLevels - 1).coerceIn(4, 5)
        val clampedLevel = level.coerceIn(0, targetBars)
        if (maxBars == targetBars && activeLevel == clampedLevel) {
            return
        }
        maxBars = targetBars
        activeLevel = clampedLevel
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int {
        val u = resolveGridUnit()
        val barWidthPx = resolveBarWidthPx(u, maxBars)
        val gapPx = resolveGapPx(u)
        val padXPx = resolvePadXPx(u)
        return maxBars * barWidthPx + (maxBars - 1) * gapPx + padXPx * 2
    }

    override fun getIntrinsicHeight(): Int {
        val u = resolveGridUnit()
        return (ICON_HEIGHT_U * u).roundToInt().coerceAtLeast(8)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val u = resolveGridUnit()
        val padX = resolvePadXPx(u)
        val padBottom = (VERTICAL_BOTTOM_PAD_U * u).roundToInt().coerceAtLeast(1)
        val padTop = (VERTICAL_TOP_PAD_U * u).roundToInt().coerceAtLeast(1)
        val availWidth = (b.width() - padX * 2).coerceAtLeast(maxBars)
        val availHeight = (b.height() - padTop - padBottom).coerceAtLeast(4)

        val gapPx = resolveGapPx(u)
        val totalGaps = gapPx * (maxBars - 1)
        val barWidth = ((availWidth - totalGaps) / maxBars).coerceAtLeast(1)
        val totalBarsSpan = maxBars * barWidth + totalGaps
        val startX = b.left + padX + ((availWidth - totalBarsSpan) / 2)
        val cornerRadius = CORNER_RADIUS_U * u

        val baseRgb = tintColor and 0x00FFFFFF
        val baseAlpha = (Color.alpha(tintColor) * drawableAlpha) / 255
        val activeColor = (baseAlpha shl 24) or baseRgb
        val inactiveAlpha = (baseAlpha * UNFILLED_ALPHA).toInt().coerceIn(0, 255)
        val inactiveColor = (inactiveAlpha shl 24) or baseRgb

        val bottomY = (b.bottom - padBottom).toFloat()
        val minBarHeight =
            (availHeight * if (maxBars >= 5) FIVE_BAR_MIN_FRACTION else FOUR_BAR_MIN_FRACTION)
                .roundToInt()
                .coerceAtLeast(2)
        for (i in 0 until maxBars) {
            val barHeight =
                if (i == maxBars - 1) {
                    availHeight
                } else {
                    (minBarHeight +
                            (availHeight - minBarHeight) *
                                (i.toFloat() / (maxBars - 1).toFloat()))
                        .roundToInt()
                        .coerceIn(minBarHeight, availHeight)
                }
            val left = (startX + i * (barWidth + gapPx)).toFloat()
            val top = bottomY - barHeight.toFloat()

            barPaint.color = if (i < activeLevel) activeColor else inactiveColor
            barRect.set(left, top, left + barWidth.toFloat(), bottomY)
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, barPaint)
        }
    }

    override fun setTint(tintColor: Int) {
        if (this.tintColor != tintColor) {
            this.tintColor = tintColor
            invalidateSelf()
        }
    }

    override fun setTintList(tint: ColorStateList?) {
        val color = tint?.defaultColor ?: Color.WHITE
        setTint(color)
    }

    override fun setAlpha(alpha: Int) {
        if (drawableAlpha != alpha) {
            drawableAlpha = alpha
            invalidateSelf()
        }
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        barPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Full drawable height (`32u` => `y = 15..47` in `62px` status bar; bottom bar at `46px`). */
        const val ICON_HEIGHT_U = 32f
        const val FOUR_BAR_WIDTH_U = 6f
        const val FIVE_BAR_WIDTH_U = 5f
        const val BAR_GAP_U = 3f
        const val HORIZONTAL_PAD_U = 0f
        const val VERTICAL_TOP_PAD_U = 4f
        const val VERTICAL_BOTTOM_PAD_U = 1f
        const val CORNER_RADIUS_U = 1.0f
        const val FOUR_BAR_MIN_FRACTION = 0.333f
        const val FIVE_BAR_MIN_FRACTION = 0.259f
        const val UNFILLED_ALPHA = 0.32f
    }
}

/**
 * Maps SettingsLib/SystemUI RAT drawable resource IDs to clean compact BB10 sans-serif text labels,
 * and defines the shared `1440×1440` `1u` RAT badge geometry and baseline alignment used across the
 * BB10 Lockscreen status bar and Home status bar (single-SIM, dual-SIM stacked, and Compose).
 */
object BB10RatTextMapper {
    /** Lockscreen 2-row header (`72u` Row 1) RAT label font size (`28u`). */
    const val BB10_RAT_TEXT_SIZE_U = 28f

    /**
     * Home single-row status bar (`62px` @ `416dpi`) RAT label font size (`25.5u`), matching the
     * visual glyph height of the center clock's `"上午"` / `"下午"` span (`16.5sp * 0.52`).
     */
    const val BB10_STATUS_BAR_RAT_TEXT_SIZE_U = 25.5f

    /** Horizontal gap between BB10 RAT label and cellular signal bars (`10u` @ `1440×1440`). */
    const val BB10_RAT_TO_BARS_GAP_U = 10f

    /** Unified BB10 mobile container outer horizontal margins (`7u` start, `0u` end for 13px left/right edge symmetry). */
    const val BB10_MOBILE_CONTAINER_MARGIN_START_U = 7f
    const val BB10_MOBILE_CONTAINER_MARGIN_END_U = 0f

    private val CLOCK_LIGHT_TYPEFACE: Typeface by lazy {
        Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val RAT_MEDIUM_TYPEFACE: Typeface by lazy {
        Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** Resolves `1u` in pixels from the current display short side (`1u = 1px` on `1440×1440`). */
    @JvmStatic
    fun resolveGridUnit(resources: Resources): Float {
        val dm = resources.displayMetrics
        return (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
    }

    /**
     * Computes the downward vertical translation (in px) for a vertically-centered BB10 status bar
     * RAT label (`"LTE"`, `"5G"`, etc.) so its baseline aligns directly with the center clock's
     * `"上午"` / `"下午"` baseline and the bottom base of the cellular signal bars.
     */
    @JvmStatic
    fun resolveStatusBarRatTranslationYPx(context: Context): Float {
        val res = context.resources
        val u = resolveGridUnit(res)
        val dm = res.displayMetrics
        val desiredClockPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16.5f, dm)
        val sbHeight = SystemBarUtils.getStatusBarHeight(context)
        val maxClockPx = if (sbHeight > 0) sbHeight * 0.78f else desiredClockPx
        val clockTextSizePx = min(desiredClockPx, maxClockPx)

        val clockPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = CLOCK_LIGHT_TYPEFACE
                textSize = clockTextSizePx
            }
        val clockFm = clockPaint.fontMetrics
        val clockBaselineFromCenter = (-clockFm.ascent - clockFm.descent) * 0.5f

        val ratPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = RAT_MEDIUM_TYPEFACE
                textSize = BB10_STATUS_BAR_RAT_TEXT_SIZE_U * u
            }
        val ratFm = ratPaint.fontMetrics
        val ratBaselineFromCenter = (-ratFm.ascent - ratFm.descent) * 0.5f

        return (clockBaselineFromCenter - ratBaselineFromCenter + 0.5f * u).coerceIn(0f, 12f * u)
    }

    /**
     * Resolves the compact BB10 RAT text label for an [Icon.Resource], checking the drawable ID
     * first and falling back to [ContentDescription] or resource entry name for carrier overrides.
     */
    @JvmStatic
    fun resolveRatText(icon: Icon.Resource, resources: Resources? = null): String? {
        mapRatIconResToText(icon.resId)?.let { return it }
        (icon.contentDescription as? ContentDescription.Resource)?.let { cd ->
            mapContentDescriptionResToText(cd.res)?.let { return it }
        }
        if (resources != null && icon.resId != 0) {
            val entryName =
                runCatching { resources.getResourceEntryName(icon.resId) }
                    .getOrNull()
                    ?.lowercase(Locale.US)
            if (!entryName.isNullOrEmpty()) {
                mapEntryNameToText(entryName)?.let { return it }
            }
        }
        return null
    }

    @JvmStatic
    fun mapRatIconResToText(resId: Int): String? =
        when (resId) {
            TelephonyIcons.ICON_5G,
            com.android.settingslib.R.drawable.ic_5g_mobiledata,
            com.android.settingslib.R.drawable.ic_5g_mobiledata_updated -> "5G"

            TelephonyIcons.ICON_5G_PLUS,
            com.android.settingslib.R.drawable.ic_5g_plus_mobiledata,
            com.android.settingslib.R.drawable.ic_5g_plus_mobiledata_updated -> "5G+"

            TelephonyIcons.ICON_5G_E,
            com.android.settingslib.R.drawable.ic_5g_e_mobiledata,
            com.android.settingslib.R.drawable.ic_5g_e_mobiledata_updated -> "5GE"

            TelephonyIcons.ICON_4G_LTE_PLUS,
            TelephonyIcons.ICON_LTE_PLUS,
            com.android.settingslib.R.drawable.ic_lte_plus_mobiledata,
            com.android.settingslib.R.drawable.ic_lte_plus_mobiledata_updated,
            com.android.settingslib.R.drawable.ic_4g_lte_plus_mobiledata,
            com.android.settingslib.R.drawable.ic_4g_lte_plus_mobiledata_updated -> "LTE+"

            TelephonyIcons.ICON_4G_LTE,
            TelephonyIcons.ICON_LTE,
            com.android.settingslib.R.drawable.ic_lte_mobiledata,
            com.android.settingslib.R.drawable.ic_lte_mobiledata_updated,
            com.android.settingslib.R.drawable.ic_4g_lte_mobiledata,
            com.android.settingslib.R.drawable.ic_4g_lte_mobiledata_updated -> "LTE"

            TelephonyIcons.ICON_4G_PLUS,
            com.android.settingslib.R.drawable.ic_4g_plus_mobiledata,
            com.android.settingslib.R.drawable.ic_4g_plus_mobiledata_updated -> "4G+"

            TelephonyIcons.ICON_4G,
            com.android.settingslib.R.drawable.ic_4g_mobiledata,
            com.android.settingslib.R.drawable.ic_4g_mobiledata_updated -> "4G"

            TelephonyIcons.ICON_H_PLUS,
            com.android.settingslib.R.drawable.ic_h_plus_mobiledata,
            com.android.settingslib.R.drawable.ic_h_plus_mobiledata_updated -> "H+"

            TelephonyIcons.ICON_H,
            com.android.settingslib.R.drawable.ic_h_mobiledata,
            com.android.settingslib.R.drawable.ic_h_mobiledata_updated -> "H"

            TelephonyIcons.ICON_3G,
            com.android.settingslib.R.drawable.ic_3g_mobiledata,
            com.android.settingslib.R.drawable.ic_3g_mobiledata_updated -> "3G"

            TelephonyIcons.ICON_E,
            com.android.settingslib.R.drawable.ic_e_mobiledata,
            com.android.settingslib.R.drawable.ic_e_mobiledata_updated -> "E"

            TelephonyIcons.ICON_G,
            com.android.settingslib.R.drawable.ic_g_mobiledata,
            com.android.settingslib.R.drawable.ic_g_mobiledata_updated -> "G"

            TelephonyIcons.ICON_1X,
            com.android.settingslib.R.drawable.ic_1x_mobiledata,
            com.android.settingslib.R.drawable.ic_1x_mobiledata_updated -> "1X"

            else -> null
        }

    @JvmStatic
    fun mapContentDescriptionResToText(stringResId: Int): String? =
        when (stringResId) {
            com.android.settingslib.R.string.data_connection_5g_plus -> "5G+"
            com.android.settingslib.R.string.data_connection_5ge_html -> "5GE"
            com.android.settingslib.R.string.data_connection_5g -> "5G"
            com.android.settingslib.R.string.data_connection_4g_lte_plus,
            com.android.settingslib.R.string.data_connection_lte_plus -> "LTE+"
            com.android.settingslib.R.string.data_connection_4g_lte,
            com.android.settingslib.R.string.data_connection_lte -> "LTE"
            com.android.settingslib.R.string.data_connection_4g_plus -> "4G+"
            com.android.settingslib.R.string.data_connection_4g -> "4G"
            com.android.settingslib.R.string.data_connection_3_5g_plus -> "H+"
            com.android.settingslib.R.string.data_connection_3_5g -> "H"
            com.android.settingslib.R.string.data_connection_3g -> "3G"
            com.android.settingslib.R.string.data_connection_edge -> "E"
            com.android.settingslib.R.string.data_connection_gprs -> "G"
            com.android.settingslib.R.string.data_connection_cdma -> "1X"
            else -> null
        }

    private fun mapEntryNameToText(entryName: String): String? =
        when {
            entryName.contains("5g_plus") -> "5G+"
            entryName.contains("5g_e") || entryName.contains("5ge") -> "5GE"
            entryName.contains("5g") -> "5G"
            entryName.contains("lte_plus") -> "LTE+"
            entryName.contains("lte") -> "LTE"
            entryName.contains("4g_plus") -> "4G+"
            entryName.contains("4g") -> "4G"
            entryName.contains("h_plus") -> "H+"
            entryName.contains("ic_h_") -> "H"
            entryName.contains("3g") -> "3G"
            entryName.contains("1x") -> "1X"
            entryName.contains("ic_e_") -> "E"
            entryName.contains("ic_g_") -> "G"
            else -> null
        }
}
