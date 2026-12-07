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
import android.graphics.drawable.Drawable
import com.android.settingslib.mobile.TelephonyIcons
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import java.util.Locale
import kotlin.math.min

/**
 * Custom BB10 OS 10.3 stepped vertical cellular signal bars drawable.
 *
 * Replaces Android's filled triangle with 4 (or 5 matching max level) ascending stepped vertical
 * rectangular bars (`0.5dp` subtle corners): active bars render at 100% tint alpha, unfilled bars
 * render at 32% tint alpha.
 */
class BB10CellularBarsDrawable(context: Context) : Drawable() {

    private val resources = context.resources
    private val density: Float
        get() = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barRect = RectF()

    private var activeLevel: Int = 0
    private var maxBars: Int = 4
    private var tintColor: Int = Color.WHITE
    private var drawableAlpha: Int = 255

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
        val sizeChanged = maxBars != targetBars
        maxBars = targetBars
        activeLevel = clampedLevel
        if (sizeChanged) {
            // Recompute intrinsic bounds when switching between 4-bar and 5-bar scales.
            invalidateSelf()
        } else {
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int {
        val barWidthPx = BAR_WIDTH_DP * density
        val gapPx = BAR_GAP_DP * density
        return (maxBars * barWidthPx + (maxBars - 1) * gapPx + HORIZONTAL_PAD_DP * 2f * density)
            .toInt()
    }

    override fun getIntrinsicHeight(): Int {
        return (ICON_HEIGHT_DP * density).toInt()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val padX = HORIZONTAL_PAD_DP * density
        val padBottom = VERTICAL_BOTTOM_PAD_DP * density
        val padTop = VERTICAL_TOP_PAD_DP * density
        val availWidth = (b.width() - padX * 2f).coerceAtLeast(1f)
        val availHeight = (b.height() - padTop - padBottom).coerceAtLeast(1f)

        val gapPx = BAR_GAP_DP * density
        val totalGaps = gapPx * (maxBars - 1)
        val barWidth = ((availWidth - totalGaps) / maxBars).coerceAtLeast(1f)
        val cornerRadius = CORNER_RADIUS_DP * density

        val baseRgb = tintColor and 0x00FFFFFF
        val baseAlpha = (Color.alpha(tintColor) * drawableAlpha) / 255
        val activeColor = (baseAlpha shl 24) or baseRgb
        val inactiveAlpha = (baseAlpha * UNFILLED_ALPHA).toInt().coerceIn(0, 255)
        val inactiveColor = (inactiveAlpha shl 24) or baseRgb

        val bottomY = b.bottom - padBottom
        for (i in 0 until maxBars) {
            val heightFraction =
                MIN_BAR_FRACTION + (1f - MIN_BAR_FRACTION) * (i.toFloat() / (maxBars - 1).toFloat())
            val barHeight = availHeight * heightFraction
            val left = b.left + padX + i * (barWidth + gapPx)
            val top = bottomY - barHeight

            barPaint.color = if (i < activeLevel) activeColor else inactiveColor
            barRect.set(left, top, left + barWidth, bottomY)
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
        private const val ICON_HEIGHT_DP = 13.5f
        private const val BAR_WIDTH_DP = 2.2f
        private const val BAR_GAP_DP = 1.35f
        private const val HORIZONTAL_PAD_DP = 0.5f
        private const val VERTICAL_TOP_PAD_DP = 1.0f
        private const val VERTICAL_BOTTOM_PAD_DP = 1.0f
        private const val CORNER_RADIUS_DP = 0.5f
        private const val MIN_BAR_FRACTION = 0.28f
        private const val UNFILLED_ALPHA = 0.32f
    }
}

/**
 * Maps SettingsLib/SystemUI RAT drawable resource IDs to clean compact BB10 sans-serif text labels,
 * and defines the shared `1440×1440` `1u` RAT badge geometry used identically by the BB10
 * Lockscreen status bar and Home status bar (single-SIM, dual-SIM stacked, and Compose).
 */
object BB10RatTextMapper {
    /** Exact BB10 Lockscreen & Status Bar RAT label font size on the `1440u` grid (`28u`). */
    const val BB10_RAT_TEXT_SIZE_U = 28f

    /** Exact BB10 Lockscreen & Status Bar horizontal gap between RAT text and signal bars (`5u`). */
    const val BB10_RAT_TO_BARS_GAP_U = 5f

    /** Resolves `1u` in pixels from the current display short side (`1u = 1px` on `1440×1440`). */
    @JvmStatic
    fun resolveGridUnit(resources: Resources): Float {
        val dm = resources.displayMetrics
        return (min(dm.widthPixels, dm.heightPixels) / 1440f).coerceAtLeast(0.5f)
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
