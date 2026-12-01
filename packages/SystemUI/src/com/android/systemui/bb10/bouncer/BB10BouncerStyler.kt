/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.bouncer

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.StateSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.drawable.DrawableCompat
import com.android.internal.widget.LockPatternView
import com.android.keyguard.BouncerKeyguardMessageArea
import com.android.keyguard.KeyguardInputView
import com.android.keyguard.KeyguardPasswordView
import com.android.keyguard.KeyguardPatternView
import com.android.keyguard.KeyguardPinBasedInputView
import com.android.keyguard.DISABLED_FOREGROUND_ALPHA
import com.android.keyguard.NumPadButton
import com.android.keyguard.NumPadKey
import com.android.keyguard.PasswordTextView
import com.android.keyguard.PinShapeHintingView
import com.android.keyguard.PinShapeNonHintingView
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.bouncer.ui.BouncerMessageView
import com.android.systemui.res.R
import com.android.systemui.util.getColorWithAlpha
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Reversible BlackBerry 10 OS 10.3 minimalist dark Bouncer styler for PIN, Password, and Pattern
 * security views. Preserves 100% stock Material You appearance when BB10 UI Mode is disabled.
 */
object BB10BouncerStyler {

    // Exact BB10 OS 10.3 Bouncer & Tile palette tokens (aligned with BB10Tile.kt).
    const val KEY_BG_NORMAL: Int = 0xFF1D1D1D.toInt()
    const val KEY_BORDER_NORMAL: Int = 0xFF2C2C2C.toInt()
    const val KEY_BG_PRESSED: Int = 0xFF2F2F2F.toInt()
    const val ACCENT_CYAN: Int = 0xFF00A8DF.toInt()
    const val PIN_FIELD_BG: Int = 0xFF141414.toInt()
    const val PASSWORD_FIELD_BG: Int = 0xFF161616.toInt()
    const val PASSWORD_RULE_UNFOCUSED: Int = 0xFF484848.toInt()
    const val TEXT_WHITE: Int = 0xFFFFFFFF.toInt()
    const val TEXT_KLONDIKE_GRAY: Int = 0xFF9A9A9A.toInt()
    const val PIN_HINT_DOT_TRANSLUCENT: Int = 0x59FFFFFF
    const val PATTERN_ERROR_RED: Int = 0xFFE53935.toInt()

    private val SANS_LIGHT: Typeface by lazy {
        Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val SANS_REGULAR: Typeface by lazy {
        Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private data class PinFieldSnapshot(
        val background: Drawable?,
        val backgroundTintList: ColorStateList?,
        val paddingLeft: Int,
        val paddingTop: Int,
        val paddingRight: Int,
        val paddingBottom: Int,
    )

    private data class PasswordEntrySnapshot(
        val background: Drawable?,
        val backgroundTintList: ColorStateList?,
        val textColors: ColorStateList?,
        val hintTextColors: ColorStateList?,
        val typeface: Typeface?,
        val cursorDrawable: Drawable?,
        val paddingLeft: Int,
        val paddingTop: Int,
        val paddingRight: Int,
        val paddingBottom: Int,
        val switchImeTintList: ColorStateList?,
    )

    private data class PatternSnapshot(
        val regularColor: Int,
        val successColor: Int,
        val errorColor: Int,
        val dotColor: Int,
        val dotActivatedColor: Int,
        val fadePattern: Boolean,
    )

    private data class ButtonTextSnapshot(
        val textColors: ColorStateList?,
    )

    private val pinFieldSnapshots = WeakHashMap<PasswordTextView, PinFieldSnapshot>()
    private val passwordEntrySnapshots = WeakHashMap<EditText, PasswordEntrySnapshot>()
    private val patternSnapshots = WeakHashMap<LockPatternView, PatternSnapshot>()
    private val ecaButtonSnapshots = WeakHashMap<TextView, ButtonTextSnapshot>()
    private val pinHierarchyHookedViews = WeakHashMap<ViewGroup, Boolean>()

    private val bouncerMsgDefaultColorField: Field? by lazy {
        runCatching {
            BouncerKeyguardMessageArea::class.java.getDeclaredField("mDefaultColorState").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val bouncerMsgReloadColorMethod: Method? by lazy {
        runCatching {
            BouncerKeyguardMessageArea::class.java.getDeclaredMethod("reloadColor").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val passwordTextDrawColorField: Field? by lazy {
        runCatching {
            PasswordTextView::class.java.getDeclaredField("mDrawColor").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val passwordTextDrawPaintField: Field? by lazy {
        runCatching {
            PasswordTextView::class.java.getDeclaredField("mDrawPaint").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    @JvmStatic
    fun isBB10ModeEnabled(): Boolean {
        return BB10UiModeRepository.getInstanceOrNull()?.isEnabledNow == true
    }

    @JvmStatic
    fun shouldSuppressAutoSoftInput(context: Context): Boolean {
        return isBB10ModeEnabled() &&
            context.resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY
    }

    @JvmStatic
    fun createNumPadKeyBackground(context: Context, isTransparentNormal: Boolean = false): StateListDrawable {
        val dm = context.resources.displayMetrics
        val radiusPx = dpToPxFloat(dm, 2f)
        val borderPx = max(1, dpToPxInt(dm, 1f))
        val accentHeightPx = max(2, dpToPxInt(dm, 2f))

        val normalDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                if (isTransparentNormal) {
                    setColor(Color.TRANSPARENT)
                } else {
                    setColor(KEY_BG_NORMAL)
                    setStroke(borderPx, KEY_BORDER_NORMAL)
                }
            }

        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                createPressedKeyLayer(radiusPx, accentHeightPx),
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                createPressedKeyLayer(radiusPx, accentHeightPx),
            )
            addState(StateSet.WILD_CARD, normalDrawable)
        }
    }

    private fun createPressedKeyLayer(radiusPx: Float, accentHeightPx: Int): LayerDrawable {
        val pressedFill =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(KEY_BG_PRESSED)
            }
        val bottomAccent =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii =
                    floatArrayOf(0f, 0f, 0f, 0f, radiusPx, radiusPx, radiusPx, radiusPx)
                setColor(ACCENT_CYAN)
            }
        return LayerDrawable(arrayOf(pressedFill, bottomAccent)).apply {
            setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
            setLayerHeight(1, accentHeightPx)
        }
    }

    @JvmStatic
    fun styleNumPadKey(key: NumPadKey, digitText: TextView, klondikeText: TextView) {
        key.background = createNumPadKeyBackground(key.context, isTransparentNormal = false)
        digitText.typeface = SANS_LIGHT
        digitText.textScaleX = 1f
        digitText.setTextColor(TEXT_WHITE)
        klondikeText.typeface = SANS_REGULAR
        klondikeText.setTextColor(TEXT_KLONDIKE_GRAY)
    }

    @JvmStatic
    fun styleNumPadButton(
        button: NumPadButton,
        isTransparentMode: Boolean,
        useDisabledAlphaWhenDisabled: Boolean,
    ) {
        button.background = createNumPadKeyBackground(button.context, isTransparentNormal = isTransparentMode)
        val alpha =
            if (useDisabledAlphaWhenDisabled && !button.isEnabled) {
                DISABLED_FOREGROUND_ALPHA
            } else {
                1f
            }
        tintNumPadButtonDrawable(button, alpha)
    }

    @JvmStatic
    fun tintNumPadButtonDrawable(button: NumPadButton, fgAlpha: Float) {
        val drawable = button.drawable ?: return
        val color = getColorWithAlpha(TEXT_WHITE, fgAlpha.coerceIn(0f, 1f))
        drawable.mutate().setTintList(ColorStateList.valueOf(color))
    }

    @JvmStatic
    fun applyToPinBouncer(
        view: KeyguardPinBasedInputView,
        passwordEntry: PasswordTextView,
    ) {
        val enabled = isBB10ModeEnabled()
        if (enabled) {
            if (!pinFieldSnapshots.containsKey(passwordEntry)) {
                pinFieldSnapshots[passwordEntry] =
                    PinFieldSnapshot(
                        background = passwordEntry.background,
                        backgroundTintList = passwordEntry.backgroundTintList,
                        paddingLeft = passwordEntry.paddingLeft,
                        paddingTop = passwordEntry.paddingTop,
                        paddingRight = passwordEntry.paddingRight,
                        paddingBottom = passwordEntry.paddingBottom,
                    )
            }
            passwordEntry.backgroundTintList = null
            passwordEntry.background = createPinFieldBackground(view.context)
            val hPad = dpToPxInt(view.resources.displayMetrics, 12f)
            passwordEntry.setPadding(
                max(passwordEntry.paddingLeft, hPad),
                passwordEntry.paddingTop,
                max(passwordEntry.paddingRight, hPad),
                passwordEntry.paddingBottom,
            )
            applyWhitePinDots(passwordEntry)
            styleMessageAndEcaAreas(view, bb10Enabled = true)
            view.reloadColors()
        } else {
            val snapshot = pinFieldSnapshots.remove(passwordEntry)
            if (snapshot != null) {
                passwordEntry.background = snapshot.background
                passwordEntry.backgroundTintList = snapshot.backgroundTintList
                passwordEntry.setPadding(
                    snapshot.paddingLeft,
                    snapshot.paddingTop,
                    snapshot.paddingRight,
                    snapshot.paddingBottom,
                )
            }
            clearPinDotsOverride(passwordEntry)
            styleMessageAndEcaAreas(view, bb10Enabled = false)
            view.reloadColors()
        }
    }

    @JvmStatic
    fun refreshPinEntryDots(passwordEntry: PasswordTextView) {
        if (!isBB10ModeEnabled()) return
        applyWhitePinDots(passwordEntry)
    }

    private fun applyWhitePinDots(passwordEntry: PasswordTextView) {
        runCatching {
            passwordTextDrawColorField?.setInt(passwordEntry, TEXT_WHITE)
            (passwordTextDrawPaintField?.get(passwordEntry) as? Paint)?.color = TEXT_WHITE
        }
        for (i in 0 until passwordEntry.childCount) {
            val child = passwordEntry.getChildAt(i)
            when (child) {
                is PinShapeNonHintingView -> {
                    hookPinShapeHierarchyIfNeeded(child, isHinting = false, passwordEntry = passwordEntry)
                    for (j in 0 until child.childCount) {
                        (child.getChildAt(j) as? ImageView)?.let { dot ->
                            dot.imageTintList = ColorStateList.valueOf(TEXT_WHITE)
                            dot.drawable?.let { DrawableCompat.setTint(DrawableCompat.wrap(it), TEXT_WHITE) }
                        }
                    }
                }
                is PinShapeHintingView -> {
                    hookPinShapeHierarchyIfNeeded(child, isHinting = true, passwordEntry = passwordEntry)
                    val enteredCount = passwordEntry.text.length
                    for (j in 0 until child.childCount) {
                        val color = if (j < enteredCount) TEXT_WHITE else PIN_HINT_DOT_TRANSLUCENT
                        (child.getChildAt(j) as? ImageView)?.let { dot ->
                            dot.imageTintList = ColorStateList.valueOf(color)
                            dot.drawable?.let { DrawableCompat.setTint(DrawableCompat.wrap(it), color) }
                        }
                    }
                }
            }
        }
        passwordEntry.invalidate()
    }

    private fun hookPinShapeHierarchyIfNeeded(
        container: ViewGroup,
        isHinting: Boolean,
        passwordEntry: PasswordTextView,
    ) {
        if (pinHierarchyHookedViews.containsKey(container)) return
        pinHierarchyHookedViews[container] = true
        container.setOnHierarchyChangeListener(
            object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    if (!isBB10ModeEnabled()) return
                    val dot = child as? ImageView ?: return
                    val color =
                        if (!isHinting) {
                            TEXT_WHITE
                        } else {
                            val idx = container.indexOfChild(dot)
                            if (idx in 0 until passwordEntry.text.length) TEXT_WHITE
                            else PIN_HINT_DOT_TRANSLUCENT
                        }
                    dot.imageTintList = ColorStateList.valueOf(color)
                    dot.drawable?.let { DrawableCompat.setTint(DrawableCompat.wrap(it), color) }
                }

                override fun onChildViewRemoved(parent: View?, child: View?) = Unit
            }
        )
    }

    private fun clearPinDotsOverride(passwordEntry: PasswordTextView) {
        for (i in 0 until passwordEntry.childCount) {
            val child = passwordEntry.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until child.childCount) {
                (child.getChildAt(j) as? ImageView)?.imageTintList = null
            }
        }
        passwordEntry.reloadColors()
        passwordEntry.invalidate()
    }

    private fun createPinFieldBackground(context: Context): LayerDrawable {
        val dm = context.resources.displayMetrics
        val radiusPx = dpToPxFloat(dm, 2f)
        val ruleHeightPx = max(1, dpToPxInt(dm, 1f))

        val base =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(PIN_FIELD_BG)
            }
        val bottomRule =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii =
                    floatArrayOf(0f, 0f, 0f, 0f, radiusPx, radiusPx, radiusPx, radiusPx)
                setColor(ACCENT_CYAN)
            }
        return LayerDrawable(arrayOf(base, bottomRule)).apply {
            setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
            setLayerHeight(1, ruleHeightPx)
        }
    }

    @JvmStatic
    fun applyToPasswordBouncer(
        view: KeyguardPasswordView,
        passwordEntry: EditText,
        switchImeButton: ImageView?,
    ) {
        val enabled = isBB10ModeEnabled()
        if (enabled) {
            if (!passwordEntrySnapshots.containsKey(passwordEntry)) {
                passwordEntrySnapshots[passwordEntry] =
                    PasswordEntrySnapshot(
                        background = passwordEntry.background,
                        backgroundTintList = passwordEntry.backgroundTintList,
                        textColors = passwordEntry.textColors,
                        hintTextColors = passwordEntry.hintTextColors,
                        typeface = passwordEntry.typeface,
                        cursorDrawable = passwordEntry.textCursorDrawable,
                        paddingLeft = passwordEntry.paddingLeft,
                        paddingTop = passwordEntry.paddingTop,
                        paddingRight = passwordEntry.paddingRight,
                        paddingBottom = passwordEntry.paddingBottom,
                        switchImeTintList = switchImeButton?.imageTintList,
                    )
            }
            val dm = view.resources.displayMetrics
            passwordEntry.backgroundTintList = null
            passwordEntry.background = createPasswordEntryBackground(view.context)
            passwordEntry.setTextColor(TEXT_WHITE)
            passwordEntry.setHintTextColor(0x80FFFFFF.toInt())
            passwordEntry.typeface = SANS_REGULAR
            passwordEntry.textCursorDrawable = createWhiteCursorDrawable(dm)
            val hPad = dpToPxInt(dm, 12f)
            val vPad = dpToPxInt(dm, 10f)
            passwordEntry.setPadding(
                max(passwordEntry.paddingLeft, hPad),
                max(passwordEntry.paddingTop, vPad),
                max(passwordEntry.paddingRight, hPad),
                max(passwordEntry.paddingBottom, vPad),
            )
            switchImeButton?.imageTintList = ColorStateList.valueOf(TEXT_WHITE)
            styleMessageAndEcaAreas(view, bb10Enabled = true)
        } else {
            val snapshot = passwordEntrySnapshots.remove(passwordEntry)
            if (snapshot != null) {
                passwordEntry.background = snapshot.background
                passwordEntry.backgroundTintList = snapshot.backgroundTintList
                if (snapshot.textColors != null) {
                    passwordEntry.setTextColor(snapshot.textColors)
                }
                if (snapshot.hintTextColors != null) {
                    passwordEntry.setHintTextColor(snapshot.hintTextColors)
                }
                passwordEntry.typeface = snapshot.typeface
                passwordEntry.textCursorDrawable = snapshot.cursorDrawable
                passwordEntry.setPadding(
                    snapshot.paddingLeft,
                    snapshot.paddingTop,
                    snapshot.paddingRight,
                    snapshot.paddingBottom,
                )
                switchImeButton?.imageTintList = snapshot.switchImeTintList
            }
            styleMessageAndEcaAreas(view, bb10Enabled = false)
        }
    }

    /**
     * Re-clears `backgroundTintList` on `mPasswordEntry` when BB10 mode is active because
     * `KeyguardPasswordView.setPasswordEntryEnabled()` applies a solid color tint over the
     * EditText background.
     */
    @JvmStatic
    fun enforcePasswordFieldUntintedIfBB10(passwordEntry: EditText) {
        if (!isBB10ModeEnabled()) return
        if (passwordEntry.backgroundTintList != null) {
            passwordEntry.backgroundTintList = null
        }
    }

    private fun createPasswordEntryBackground(context: Context): StateListDrawable {
        val dm = context.resources.displayMetrics
        val radiusPx = dpToPxFloat(dm, 2f)
        val barHeightPx = max(2, dpToPxFloat(dm, 1.5f).roundToInt())

        fun buildStateLayer(bottomBarColor: Int): LayerDrawable {
            val fill =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
                    setColor(PASSWORD_FIELD_BG)
                }
            val bar =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii =
                        floatArrayOf(0f, 0f, 0f, 0f, radiusPx, radiusPx, radiusPx, radiusPx)
                    setColor(bottomBarColor)
                }
            return LayerDrawable(arrayOf(fill, bar)).apply {
                setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                setLayerHeight(1, barHeightPx)
            }
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), buildStateLayer(ACCENT_CYAN))
            addState(StateSet.WILD_CARD, buildStateLayer(PASSWORD_RULE_UNFOCUSED))
        }
    }

    private fun createWhiteCursorDrawable(dm: android.util.DisplayMetrics): GradientDrawable {
        val widthPx = max(2, dpToPxFloat(dm, 1.5f).roundToInt())
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setSize(widthPx, -1)
            setColor(TEXT_WHITE)
        }
    }

    @JvmStatic
    fun applyToPatternBouncer(
        view: KeyguardPatternView,
        lockPatternView: LockPatternView,
    ) {
        val enabled = isBB10ModeEnabled()
        if (enabled) {
            if (!patternSnapshots.containsKey(lockPatternView)) {
                patternSnapshots[lockPatternView] = capturePatternSnapshot(lockPatternView)
            }
            lockPatternView.setDotColors(TEXT_WHITE, ACCENT_CYAN)
            lockPatternView.setColors(ACCENT_CYAN, ACCENT_CYAN, PATTERN_ERROR_RED)
            lockPatternView.setFadePattern(false)
            styleMessageAndEcaAreas(view, bb10Enabled = true)
            lockPatternView.invalidate()
        } else {
            val snapshot = patternSnapshots.remove(lockPatternView)
            if (snapshot != null) {
                lockPatternView.setDotColors(snapshot.dotColor, snapshot.dotActivatedColor)
                lockPatternView.setColors(
                    snapshot.regularColor,
                    snapshot.successColor,
                    snapshot.errorColor,
                )
                lockPatternView.setFadePattern(snapshot.fadePattern)
                lockPatternView.invalidate()
            }
            styleMessageAndEcaAreas(view, bb10Enabled = false)
        }
    }

    private fun capturePatternSnapshot(lpv: LockPatternView): PatternSnapshot {
        fun readInt(fieldName: String, fallback: Int): Int =
            runCatching {
                LockPatternView::class.java.getDeclaredField(fieldName).apply {
                    isAccessible = true
                }.getInt(lpv)
            }.getOrDefault(fallback)

        fun readBool(fieldName: String, fallback: Boolean): Boolean =
            runCatching {
                LockPatternView::class.java.getDeclaredField(fieldName).apply {
                    isAccessible = true
                }.getBoolean(lpv)
            }.getOrDefault(fallback)

        return PatternSnapshot(
            regularColor = readInt("mRegularColor", TEXT_WHITE),
            successColor = readInt("mSuccessColor", TEXT_WHITE),
            errorColor = readInt("mErrorColor", PATTERN_ERROR_RED),
            dotColor = readInt("mDotColor", TEXT_WHITE),
            dotActivatedColor = readInt("mDotActivatedColor", TEXT_WHITE),
            fadePattern = readBool("mFadePattern", true),
        )
    }

    @JvmStatic
    fun styleMessageAndEcaAreas(root: KeyguardInputView, bb10Enabled: Boolean) {
        val legacyMsg = root.findViewById<BouncerKeyguardMessageArea?>(R.id.bouncer_message_area)
        applyMessageAreaColor(legacyMsg, bb10Enabled)

        val messageView = root.findViewById<BouncerMessageView?>(R.id.bouncer_message_view)
        if (messageView != null) {
            applyMessageAreaColor(messageView.primaryMessageView, bb10Enabled)
            applyMessageAreaColor(messageView.secondaryMessageView, bb10Enabled)
        }

        styleSecondaryActionButton(root.findViewById(R.id.emergency_call_button), bb10Enabled)
        styleSecondaryActionButton(root.findViewById(R.id.cancel_button), bb10Enabled)
    }

    private fun applyMessageAreaColor(
        area: BouncerKeyguardMessageArea?,
        bb10Enabled: Boolean,
    ) {
        if (area == null) return
        if (bb10Enabled) {
            val whiteState = ColorStateList.valueOf(TEXT_WHITE)
            runCatching { bouncerMsgDefaultColorField?.set(area, whiteState) }
            area.setNextMessageColor(whiteState)
            area.setTextColor(whiteState)
        } else {
            runCatching { bouncerMsgReloadColorMethod?.invoke(area) }
        }
    }

    private fun styleSecondaryActionButton(button: View?, bb10Enabled: Boolean) {
        val textView = button as? Button ?: button as? TextView ?: return
        if (bb10Enabled) {
            if (!ecaButtonSnapshots.containsKey(textView)) {
                ecaButtonSnapshots[textView] = ButtonTextSnapshot(textView.textColors)
            }
            textView.setTextColor(TEXT_WHITE)
        } else {
            val snap = ecaButtonSnapshots.remove(textView)
            if (snap?.textColors != null) {
                textView.setTextColor(snap.textColors)
            }
        }
    }

    private fun dpToPxFloat(dm: android.util.DisplayMetrics, dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, dm)

    private fun dpToPxInt(dm: android.util.DisplayMetrics, dp: Float): Int =
        dpToPxFloat(dm, dp).roundToInt()
}
