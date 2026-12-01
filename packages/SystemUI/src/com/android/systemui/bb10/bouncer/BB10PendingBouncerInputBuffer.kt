/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.bouncer

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * Thread-safe short-lived buffer holding the initial printable/digit physical keystroke typed on
 * the resting BB10 Lockscreen while the Primary Bouncer asynchronously inflates and focuses.
 */
object BB10PendingBouncerInputBuffer {

    private const val TTL_MS = 800L

    private data class PendingKeystroke(
        val char: Char,
        val codePoint: Int,
        val keyCode: Int,
        val fallbackDigitChar: Char?,
        val recordedUptimeMs: Long,
    )

    private val lock = Any()
    private var pending: PendingKeystroke? = null

    @JvmStatic
    fun offer(ch: Char, keyCode: Int) {
        offerInternal(ch, keyCode, mapTopRowOrKeyCodeDigit(keyCode, altOrFnActive = false))
    }

    @JvmStatic
    fun offerFromKeyEvent(event: KeyEvent): Boolean {
        val printable = resolvePrintableCharFromKeyEvent(event)
        val digit = resolveDigitFromKeyEvent(event)
        val ch = printable ?: digit ?: return false
        offerInternal(ch, event.keyCode, digit)
        return true
    }

    private fun offerInternal(ch: Char, keyCode: Int, fallbackDigitChar: Char?) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            pending =
                PendingKeystroke(
                    char = ch,
                    codePoint = ch.code,
                    keyCode = keyCode,
                    fallbackDigitChar = fallbackDigitChar,
                    recordedUptimeMs = now,
                )
        }
    }

    @JvmStatic
    fun pollDigitChar(): Char? {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            val entry = pending ?: return null
            pending = null
            if (now - entry.recordedUptimeMs > TTL_MS) {
                return null
            }
            if (entry.char in '0'..'9') {
                return entry.char
            }
            val fallback = entry.fallbackDigitChar
            if (fallback != null && fallback in '0'..'9') {
                return fallback
            }
            return null
        }
    }

    @JvmStatic
    fun pollPrintableChar(): Char? {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            val entry = pending ?: return null
            pending = null
            if (now - entry.recordedUptimeMs > TTL_MS) {
                return null
            }
            return if (!Character.isISOControl(entry.codePoint)) entry.char else null
        }
    }

    @JvmStatic
    fun clear() {
        synchronized(lock) {
            pending = null
        }
    }

    /**
     * Resolves a physical keyboard digit `'0'..'9'` across standard number keys, numpad keys,
     * KCM `unicodeChar` / `number` mappings, and P26's Passport 3-row QWERTY top row (`Q`..`P` ->
     * `'1'`..`'9'`, `'0'`) when `Alt` / `Fn` / `Sym` is held.
     */
    @JvmStatic
    fun resolveDigitFromKeyEvent(event: KeyEvent): Char? {
        val keyCode = event.keyCode
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return ('0'.code + (keyCode - KeyEvent.KEYCODE_0)).toChar()
        }
        if (keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) {
            return ('0'.code + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toChar()
        }

        val rawUnicode = event.unicodeChar
        if ((rawUnicode and KeyCharacterMap.COMBINING_ACCENT) == 0) {
            val codePoint = rawUnicode and KeyCharacterMap.COMBINING_ACCENT_MASK
            if (codePoint in '0'.code..'9'.code) {
                return codePoint.toChar()
            }
        }

        val altOrFn =
            event.isAltPressed || event.isFunctionPressed || event.isSymPressed
        val topRowDigit = mapTopRowOrKeyCodeDigit(keyCode, altOrFn)
        if (topRowDigit != null) {
            return topRowDigit
        }

        val kcmNumber = event.number
        if (kcmNumber in '0'..'9') {
            return kcmNumber
        }

        return null
    }

    /**
     * Resolves a printable non-Space character for direct lockscreen-to-Bouncer typing, honoring
     * P26's `Alt`/`Fn`/`Sym` + `Q..P` top-row digits even when `Generic.kcm` maps `Alt+key` to `0`
     * or a dead combining accent.
     */
    @JvmStatic
    fun resolvePrintableCharFromKeyEvent(event: KeyEvent): Char? {
        val keyCode = event.keyCode
        if (
            keyCode == KeyEvent.KEYCODE_SPACE ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                keyCode == KeyEvent.KEYCODE_TAB ||
                keyCode == KeyEvent.KEYCODE_DEL ||
                keyCode == KeyEvent.KEYCODE_FORWARD_DEL ||
                keyCode == KeyEvent.KEYCODE_ESCAPE ||
                KeyEvent.isModifierKey(keyCode) ||
                KeyEvent.isSystemKey(keyCode)
        ) {
            return null
        }

        val altOrFn =
            event.isAltPressed || event.isFunctionPressed || event.isSymPressed
        val rawUnicode = event.unicodeChar
        val hasCombiningFlag = (rawUnicode and KeyCharacterMap.COMBINING_ACCENT) != 0
        val codePoint = rawUnicode and KeyCharacterMap.COMBINING_ACCENT_MASK

        if (altOrFn) {
            if (!hasCombiningFlag && codePoint in '0'.code..'9'.code) {
                return codePoint.toChar()
            }
            val topRowDigit = mapTopRowOrKeyCodeDigit(keyCode, altOrFnActive = true)
            if (topRowDigit != null) {
                return topRowDigit
            }
        }

        if (!hasCombiningFlag && codePoint > 0 && !Character.isISOControl(codePoint)) {
            return codePoint.toChar()
        }

        return null
    }

    private fun mapTopRowOrKeyCodeDigit(keyCode: Int, altOrFnActive: Boolean): Char? {
        if (!altOrFnActive) return null
        return when (keyCode) {
            KeyEvent.KEYCODE_Q -> '1'
            KeyEvent.KEYCODE_W -> '2'
            KeyEvent.KEYCODE_E -> '3'
            KeyEvent.KEYCODE_R -> '4'
            KeyEvent.KEYCODE_T -> '5'
            KeyEvent.KEYCODE_Y -> '6'
            KeyEvent.KEYCODE_U -> '7'
            KeyEvent.KEYCODE_I -> '8'
            KeyEvent.KEYCODE_O -> '9'
            KeyEvent.KEYCODE_P -> '0'
            else -> null
        }
    }
}
