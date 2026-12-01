/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * Resolution-independent BB10 OS 10.3 vector glyph renderer (`1u = shortSide / 1440f`).
 *
 * All 5 notification category glyphs (`BELL`, `EMAIL`, `SMS`, `CHAT`, `CALL`) are vertically
 * centered around `iconTop + 28f * scaleU` so when rendered at `iconTop = tileTop + 13f * u`
 * they align pixel-for-pixel with the `<` callout caret at `tileTop + 41f * u`.
 * Also renders the native `#FF3333` 5-spoke Red Spark (`*`) badge and flat-top rangefinder camera.
 */
object BB10CategoryGlyphRenderer {

    private val localPath = ThreadLocal.withInitial { Path() }
    private val localRect = ThreadLocal.withInitial { RectF() }

    // Precomputed unit vectors for 5-spoke BB10 Spark asterisk (-90° + k * 72°)
    private val SPARK_COS =
        floatArrayOf(
            0.0000000f,  // -90°
            0.9510565f,  // -18°
            0.5877853f,  // +54°
            -0.5877853f, // +126°
            -0.9510565f, // +198°
        )
    private val SPARK_SIN =
        floatArrayOf(
            -1.0000000f, // -90°
            -0.3090170f, // -18°
            0.8090170f,  // +54°
            0.8090170f,  // +126°
            -0.3090170f, // +198°
        )

    @JvmStatic
    fun drawCategoryGlyph(
        canvas: Canvas,
        category: BB10LockscreenCategory,
        cx: Float,
        iconTop: Float,
        scaleU: Float,
        fillPaint: Paint,
        strokePaint: Paint,
        alphaInt: Int,
    ) {
        val clampedAlpha = alphaInt.coerceIn(0, 255)
        if (clampedAlpha <= 0 || scaleU <= 0f) return

        when (category) {
            BB10LockscreenCategory.BELL ->
                drawBellGlyph(canvas, cx, iconTop, scaleU, fillPaint, clampedAlpha)
            BB10LockscreenCategory.EMAIL ->
                drawEmailGlyph(canvas, cx, iconTop, scaleU, fillPaint, clampedAlpha)
            BB10LockscreenCategory.SMS ->
                drawSmsGlyph(canvas, cx, iconTop, scaleU, fillPaint, clampedAlpha)
            BB10LockscreenCategory.CHAT ->
                drawChatGlyph(canvas, cx, iconTop, scaleU, fillPaint, clampedAlpha)
            BB10LockscreenCategory.CALL ->
                drawCallGlyph(canvas, cx, iconTop, scaleU, fillPaint, strokePaint, clampedAlpha)
        }
    }

    /**
     * Native BB10 OS 10.3 `34u × 34u` (`r = 17u`) `#FF3333` Red Spark (`*`) badge with a 5-spoke
     * (`-90° + k * 72°`) rounded white asterisk (`r_arm = 9.5u`, `strokeWidth = 2.4u`).
     */
    @JvmStatic
    fun drawSparkBadge(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scaleU: Float,
        circlePaint: Paint,
        spokePaint: Paint,
        alphaInt: Int,
    ) {
        val clampedAlpha = alphaInt.coerceIn(0, 255)
        if (clampedAlpha <= 0 || scaleU <= 0f) return

        val s = scaleU
        val path = localPath.get()!!

        circlePaint.style = Paint.Style.FILL
        circlePaint.color = Color.argb(clampedAlpha, 0xFF, 0x33, 0x33)
        canvas.drawCircle(cx, cy, 17.0f * s, circlePaint)

        spokePaint.style = Paint.Style.STROKE
        spokePaint.strokeCap = Paint.Cap.ROUND
        spokePaint.strokeJoin = Paint.Join.ROUND
        spokePaint.strokeWidth = 2.4f * s
        spokePaint.color = Color.argb(clampedAlpha, 0xFF, 0xFF, 0xFF)

        val armR = 9.5f * s
        path.reset()
        for (i in 0 until 5) {
            path.moveTo(cx, cy)
            path.lineTo(cx + armR * SPARK_COS[i], cy + armR * SPARK_SIN[i])
        }
        canvas.drawPath(path, spokePaint)
    }

    /**
     * Native BB10 OS 10.3 flat-top rangefinder camera glyph (`S3` pixel-exact):
     * - Flat-top `69u × 48u` rounded rectangular body (`r = 4u`, NO center DSLR trapezoid bump)
     * - Separated floating top-left shutter nub (`12u` wide × `3u` tall, `3u` clear gap above body)
     * - Top-right `11u × 7u` flash window cutout
     * - Hollow `Path.FillType.EVEN_ODD` lens ring (`r_moat = 17.5u` cutout, `r_outer = 14.5u`
     *   ring, `r_inner = 10.5u` inner cutout — NO center solid pupil dot)
     */
    @JvmStatic
    fun drawCameraGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        scaleU: Float,
        fillPaint: Paint,
        alphaInt: Int,
    ) {
        val clampedAlpha = alphaInt.coerceIn(0, 255)
        if (clampedAlpha <= 0 || scaleU <= 0f) return

        val s = scaleU
        val path = localPath.get()!!
        val rect = localRect.get()!!

        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = clampedAlpha

        path.reset()
        path.fillType = Path.FillType.EVEN_ODD

        // Flat-top 69u x 48u rounded rectangular body (matches x=1318..1386, y=1341..1389 at
        // cx=1352.0u, cy=1361.5u)
        val left = cx - 34.5f * s
        val right = cx + 34.5f * s
        val bodyTop = cy - 20.5f * s
        val bodyBottom = cy + 27.5f * s
        val r = 4.0f * s
        rect.set(left, bodyTop, right, bodyBottom)
        path.addRoundRect(rect, r, r, Path.Direction.CW)

        // Separated floating top-left shutter button nub (12u wide, 3u tall, 3u clear gap above
        // bodyTop, beveled left edge)
        val nubLeft = cx - 27.0f * s
        val nubRight = cx - 15.0f * s
        val nubTop = bodyTop - 6.0f * s
        val nubBottom = bodyTop - 3.0f * s
        path.moveTo(nubLeft + 1.8f * s, nubTop)
        path.lineTo(nubRight - 0.8f * s, nubTop)
        path.quadTo(nubRight, nubTop, nubRight, nubTop + 0.8f * s)
        path.lineTo(nubRight, nubBottom)
        path.lineTo(nubLeft, nubBottom)
        path.lineTo(nubLeft + 1.2f * s, nubTop + 0.6f * s)
        path.quadTo(nubLeft + 1.4f * s, nubTop, nubLeft + 1.8f * s, nubTop)
        path.close()

        // Top-right 11u x 7u flash window cutout
        rect.set(
            cx + 20.0f * s,
            bodyTop + 4.0f * s,
            cx + 31.0f * s,
            bodyTop + 11.0f * s,
        )
        path.addRoundRect(rect, 1.3f * s, 1.3f * s, Path.Direction.CW)

        // Hollow lens ring centered at (cx, bodyTop + 24u) = (cx, cy + 3.5u):
        // moat cutout (17.5u) -> outer white ring (14.5u) -> hollow center cutout (10.5u)
        val lensCy = bodyTop + 24.0f * s
        path.addCircle(cx, lensCy, 17.5f * s, Path.Direction.CW)
        path.addCircle(cx, lensCy, 14.5f * s, Path.Direction.CW)
        path.addCircle(cx, lensCy, 10.5f * s, Path.Direction.CW)

        canvas.drawPath(path, fillPaint)
    }

    /**
     * BB10 10.3 Bell glyph (46x56 at 1440p, centered at `iconTop + 28u`): top finial knob,
     * semi-elliptical dome, concave flared flat-bottom lip, and separated semicircular clapper.
     */
    private fun drawBellGlyph(
        canvas: Canvas,
        cx: Float,
        iconTop: Float,
        s: Float,
        fillPaint: Paint,
        alphaInt: Int,
    ) {
        val tempPath = localPath.get()!!
        val tempRect = localRect.get()!!
        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        val top = iconTop
        tempPath.moveTo(cx - 4.5f * s, top + 6.0f * s)
        tempPath.cubicTo(
            cx - 4.5f * s,
            top - 0.4f * s,
            cx + 4.5f * s,
            top - 0.4f * s,
            cx + 4.5f * s,
            top + 6.0f * s,
        )
        tempPath.cubicTo(
            cx + 15.2f * s,
            top + 8.2f * s,
            cx + 16.8f * s,
            top + 19.5f * s,
            cx + 17.6f * s,
            top + 38.0f * s,
        )
        tempPath.quadTo(cx + 18.4f * s, top + 42.5f * s, cx + 23.0f * s, top + 45.2f * s)
        tempPath.lineTo(cx + 23.0f * s, top + 47.6f * s)
        tempPath.lineTo(cx - 23.0f * s, top + 47.6f * s)
        tempPath.lineTo(cx - 23.0f * s, top + 45.2f * s)
        tempPath.quadTo(cx - 18.4f * s, top + 42.5f * s, cx - 17.6f * s, top + 38.0f * s)
        tempPath.cubicTo(
            cx - 16.8f * s,
            top + 19.5f * s,
            cx - 15.2f * s,
            top + 8.2f * s,
            cx - 4.5f * s,
            top + 6.0f * s,
        )
        tempPath.close()

        tempRect.set(cx - 6.5f * s, top + 43.6f * s, cx + 6.5f * s, top + 56.0f * s)
        tempPath.arcTo(tempRect, 0f, 180f, true)
        tempPath.close()
        canvas.drawPath(tempPath, fillPaint)
    }

    /**
     * BB10 10.3 Email envelope glyph (55x39 at 1440p, centered at `iconTop + 28u`): solid white
     * rectangle with crisp negative-space V-chevron flap seam.
     */
    private fun drawEmailGlyph(
        canvas: Canvas,
        cx: Float,
        iconTop: Float,
        s: Float,
        fillPaint: Paint,
        alphaInt: Int,
    ) {
        val tempPath = localPath.get()!!
        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        val left = cx - 27.5f * s
        val right = cx + 27.5f * s
        val top = iconTop + 8.5f * s
        val bottom = top + 39.0f * s
        val r = 2.6f * s

        tempPath.moveTo(left + 1.2f * s, top)
        tempPath.lineTo(right - 1.2f * s, top)
        tempPath.lineTo(cx, top + 21.2f * s)
        tempPath.close()

        tempPath.moveTo(left, top + 4.4f * s)
        tempPath.lineTo(cx, top + 26.2f * s)
        tempPath.lineTo(right, top + 4.4f * s)
        tempPath.lineTo(right, bottom - r)
        tempPath.quadTo(right, bottom, right - r, bottom)
        tempPath.lineTo(left + r, bottom)
        tempPath.quadTo(left, bottom, left, bottom - r)
        tempPath.close()
        canvas.drawPath(tempPath, fillPaint)
    }

    /**
     * BB10 10.3 SMS / Text Message glyph (`55u` wide, `38u` body + `11u` bottom-left vertical tail
     * starting at `iconTop + 7.0u`, matching `S1..S3` `tileTop + 20u .. tileTop + 69u` 1:1 and
     * optically centered at `iconTop + 28u`) with two equal-length horizontal bar cutouts.
     */
    private fun drawSmsGlyph(
        canvas: Canvas,
        cx: Float,
        iconTop: Float,
        s: Float,
        fillPaint: Paint,
        alphaInt: Int,
    ) {
        val tempPath = localPath.get()!!
        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.EVEN_ODD
        val left = cx - 27.5f * s
        val right = cx + 27.5f * s
        val top = iconTop + 7.0f * s
        val bodyBottom = top + 38.0f * s
        val tailTipY = bodyBottom + 11.0f * s
        val r = 2.6f * s
        val tailLeftX = left + 8.8f * s
        val tailRightX = left + 21.2f * s

        tempPath.moveTo(left + r, top)
        tempPath.lineTo(right - r, top)
        tempPath.quadTo(right, top, right, top + r)
        tempPath.lineTo(right, bodyBottom - r)
        tempPath.quadTo(right, bodyBottom, right - r, bodyBottom)
        tempPath.lineTo(tailRightX, bodyBottom)
        tempPath.lineTo(tailLeftX, tailTipY)
        tempPath.lineTo(tailLeftX, bodyBottom)
        tempPath.lineTo(left + r, bodyBottom)
        tempPath.quadTo(left, bodyBottom, left, bodyBottom - r)
        tempPath.lineTo(left, top + r)
        tempPath.quadTo(left, top, left + r, top)
        tempPath.close()

        val lineLeft = left + 8.8f * s
        val lineRight = right - 8.8f * s
        tempPath.addRect(lineLeft, top + 11.2f * s, lineRight, top + 15.8f * s, Path.Direction.CW)
        tempPath.addRect(lineLeft, top + 22.2f * s, lineRight, top + 26.8f * s, Path.Direction.CW)
        canvas.drawPath(tempPath, fillPaint)
    }

    /**
     * BB10 10.3 IM / Chat glyph (overlapping dual rounded speech bubbles with 3 chat dots,
     * optically centered at `iconTop + 28u`).
     */
    private fun drawChatGlyph(
        canvas: Canvas,
        cx: Float,
        iconTop: Float,
        s: Float,
        fillPaint: Paint,
        alphaInt: Int,
    ) {
        val tempPath = localPath.get()!!
        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = alphaInt
        tempPath.reset()
        tempPath.fillType = Path.FillType.EVEN_ODD
        val fgLeft = cx - 28.0f * s
        val fgTop = iconTop + 5.0f * s
        val fgRight = cx + 13.0f * s
        val fgBottom = fgTop + 29.0f * s
        val r = 4.2f * s

        tempPath.moveTo(fgLeft + r, fgTop)
        tempPath.lineTo(fgRight - r, fgTop)
        tempPath.quadTo(fgRight, fgTop, fgRight, fgTop + r)
        tempPath.lineTo(fgRight, fgBottom - r)
        tempPath.quadTo(fgRight, fgBottom, fgRight - r, fgBottom)
        tempPath.lineTo(fgLeft + 16.5f * s, fgBottom)
        tempPath.lineTo(fgLeft + 7.0f * s, fgBottom + 10.0f * s)
        tempPath.lineTo(fgLeft + 7.0f * s, fgBottom)
        tempPath.lineTo(fgLeft + r, fgBottom)
        tempPath.quadTo(fgLeft, fgBottom, fgLeft, fgBottom - r)
        tempPath.lineTo(fgLeft, fgTop + r)
        tempPath.quadTo(fgLeft, fgTop, fgLeft + r, fgTop)
        tempPath.close()

        val fgCx = (fgLeft + fgRight) * 0.5f
        val fgCy = (fgTop + fgBottom) * 0.5f
        val dotR = 2.5f * s
        tempPath.addCircle(fgCx - 9.5f * s, fgCy, dotR, Path.Direction.CW)
        tempPath.addCircle(fgCx, fgCy, dotR, Path.Direction.CW)
        tempPath.addCircle(fgCx + 9.5f * s, fgCy, dotR, Path.Direction.CW)

        val seamRight = fgRight + 3.8f * s
        val seamBottom = fgBottom + 3.8f * s
        val bgLeft = cx - 10.0f * s
        val bgTop = fgTop + 12.0f * s
        val bgRight = cx + 28.0f * s
        val bgBottom = fgTop + 40.0f * s

        tempPath.moveTo(seamRight, bgTop)
        tempPath.lineTo(bgRight - r, bgTop)
        tempPath.quadTo(bgRight, bgTop, bgRight, bgTop + r)
        tempPath.lineTo(bgRight, bgBottom - r)
        tempPath.quadTo(bgRight, bgBottom, bgRight - r, bgBottom)
        tempPath.lineTo(bgRight - 6.5f * s, bgBottom)
        tempPath.lineTo(bgRight - 6.5f * s, bgBottom + 9.5f * s)
        tempPath.lineTo(bgRight - 15.5f * s, bgBottom)
        tempPath.lineTo(bgLeft + r, bgBottom)
        tempPath.quadTo(bgLeft, bgBottom, bgLeft, bgBottom - r)
        tempPath.lineTo(bgLeft, seamBottom)
        tempPath.lineTo(seamRight - 1.6f * s, seamBottom)
        tempPath.quadTo(seamRight, seamBottom, seamRight, seamBottom - 1.6f * s)
        tempPath.close()
        canvas.drawPath(tempPath, fillPaint)
    }

    /**
     * BB10 10.3 Missed Call glyph (centered at `iconTop + 28u`): solid white telephone handset +
     * bounced missed-call arrow.
     */
    private fun drawCallGlyph(
        canvas: Canvas,
        cx: Float,
        iconTop: Float,
        s: Float,
        fillPaint: Paint,
        strokePaint: Paint,
        alphaInt: Int,
    ) {
        val tempPath = localPath.get()!!
        fillPaint.style = Paint.Style.FILL
        fillPaint.alpha = alphaInt
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.alpha = alphaInt
        strokePaint.strokeWidth = 3.6f * s

        val k = 2.22f * s
        val ox = cx - 12.0f * k
        val oy = iconTop + 1.4f * s

        tempPath.reset()
        tempPath.fillType = Path.FillType.WINDING
        tempPath.moveTo(ox + 6.62f * k, oy + 10.79f * k)
        tempPath.cubicTo(
            ox + 8.06f * k,
            oy + 13.62f * k,
            ox + 10.38f * k,
            oy + 15.93f * k,
            ox + 13.21f * k,
            oy + 17.38f * k,
        )
        tempPath.lineTo(ox + 15.41f * k, oy + 15.18f * k)
        tempPath.quadTo(ox + 15.80f * k, oy + 14.79f * k, ox + 16.43f * k, oy + 15.00f * k)
        tempPath.quadTo(ox + 18.18f * k, oy + 15.57f * k, ox + 20.00f * k, oy + 15.57f * k)
        tempPath.quadTo(ox + 21.00f * k, oy + 15.57f * k, ox + 21.00f * k, oy + 16.57f * k)
        tempPath.lineTo(ox + 21.00f * k, oy + 20.00f * k)
        tempPath.quadTo(ox + 21.00f * k, oy + 21.00f * k, ox + 20.00f * k, oy + 21.00f * k)
        tempPath.cubicTo(
            ox + 10.61f * k,
            oy + 21.00f * k,
            ox + 3.00f * k,
            oy + 13.39f * k,
            ox + 3.00f * k,
            oy + 4.00f * k,
        )
        tempPath.quadTo(ox + 3.00f * k, oy + 3.00f * k, ox + 4.00f * k, oy + 3.00f * k)
        tempPath.lineTo(ox + 7.50f * k, oy + 3.00f * k)
        tempPath.quadTo(ox + 8.50f * k, oy + 3.00f * k, ox + 8.50f * k, oy + 4.00f * k)
        tempPath.quadTo(ox + 8.50f * k, oy + 5.85f * k, ox + 9.07f * k, oy + 7.57f * k)
        tempPath.quadTo(ox + 9.25f * k, oy + 8.16f * k, ox + 8.82f * k, oy + 8.59f * k)
        tempPath.close()
        canvas.drawPath(tempPath, fillPaint)

        tempPath.reset()
        tempPath.moveTo(ox + 11.8f * k, oy + 5.2f * k)
        tempPath.lineTo(ox + 15.3f * k, oy + 8.7f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 3.8f * k)
        tempPath.moveTo(ox + 16.6f * k, oy + 3.8f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 3.8f * k)
        tempPath.lineTo(ox + 20.2f * k, oy + 7.4f * k)
        canvas.drawPath(tempPath, strokePaint)
    }
}
