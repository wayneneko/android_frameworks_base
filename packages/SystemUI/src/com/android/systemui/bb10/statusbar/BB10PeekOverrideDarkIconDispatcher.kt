/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.statusbar

import android.graphics.Color
import android.graphics.Rect
import com.android.systemui.bb10.BB10StatusBarTintOverride
import com.android.systemui.plugins.DarkIconDispatcher
import com.android.systemui.plugins.DarkIconDispatcher.DarkReceiver

/**
 * [DarkIconDispatcher] wrapper that transparently delegates to the display's real
 * [DarkIconDispatcher] during normal resting operation, and overrides status bar icon tint for:
 * - [BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT]: pure `#FFFFFF` icons over pure `#000000`
 *   (BB10 Stage 2 Peek header & Black Mode Quick Settings).
 * - [BB10StatusBarTintOverride.FORCE_DARK_CONTENT]: crisp `#181A1E` dark icons over pure `#FFFFFF`
 *   (White Mode Quick Settings), passing [FULL_SCREEN_AREAS] so [DarkIconDispatcher.isInAreas]
 *   evaluates `true` for every status bar icon regardless of underlying wallpaper darkness.
 * - [BB10StatusBarTintOverride.NONE]: immediately replays the last-known real dark state from the
 *   delegate to every receiver.
 */
class BB10PeekOverrideDarkIconDispatcher(
    private val delegate: DarkIconDispatcher,
) : DarkIconDispatcher {

    private class ProxyReceiver(
        val target: DarkReceiver,
        val overrideProvider: () -> BB10StatusBarTintOverride,
    ) : DarkReceiver {
        var lastAreas: ArrayList<Rect> = ArrayList()
        var lastDarkIntensity: Float = 0f
        var lastTint: Int = DarkIconDispatcher.DEFAULT_ICON_TINT
        var lastContrastTint: Int = DarkIconDispatcher.DEFAULT_INVERSE_ICON_TINT
        var hasReceivedContrast: Boolean = false

        override fun onDarkChanged(areas: ArrayList<Rect>, darkIntensity: Float, tint: Int) {
            lastAreas = ArrayList(areas)
            lastDarkIntensity = darkIntensity
            lastTint = tint
            when (overrideProvider()) {
                BB10StatusBarTintOverride.NONE ->
                    target.onDarkChanged(areas, darkIntensity, tint)
                BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT ->
                    target.onDarkChanged(EMPTY_AREAS, 0f, Color.WHITE)
                BB10StatusBarTintOverride.FORCE_DARK_CONTENT ->
                    target.onDarkChanged(FULL_SCREEN_AREAS, 1f, DARK_ICON_TINT)
            }
        }

        override fun onDarkChangedWithContrast(
            areas: ArrayList<Rect>,
            tint: Int,
            contrastTint: Int,
        ) {
            lastAreas = ArrayList(areas)
            lastTint = tint
            lastContrastTint = contrastTint
            hasReceivedContrast = true
            when (overrideProvider()) {
                BB10StatusBarTintOverride.NONE ->
                    target.onDarkChangedWithContrast(areas, tint, contrastTint)
                BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT ->
                    target.onDarkChangedWithContrast(EMPTY_AREAS, Color.WHITE, Color.BLACK)
                BB10StatusBarTintOverride.FORCE_DARK_CONTENT ->
                    target.onDarkChangedWithContrast(FULL_SCREEN_AREAS, DARK_ICON_TINT, Color.WHITE)
            }
        }

        fun replayCurrent() {
            when (overrideProvider()) {
                BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT -> {
                    target.onDarkChanged(EMPTY_AREAS, 0f, Color.WHITE)
                    target.onDarkChangedWithContrast(EMPTY_AREAS, Color.WHITE, Color.BLACK)
                }
                BB10StatusBarTintOverride.FORCE_DARK_CONTENT -> {
                    target.onDarkChanged(FULL_SCREEN_AREAS, 1f, DARK_ICON_TINT)
                    target.onDarkChangedWithContrast(FULL_SCREEN_AREAS, DARK_ICON_TINT, Color.WHITE)
                }
                BB10StatusBarTintOverride.NONE -> {
                    target.onDarkChanged(lastAreas, lastDarkIntensity, lastTint)
                    if (hasReceivedContrast) {
                        target.onDarkChangedWithContrast(lastAreas, lastTint, lastContrastTint)
                    } else {
                        target.onDarkChangedWithContrast(
                            lastAreas,
                            lastTint,
                            DarkIconDispatcher.DEFAULT_INVERSE_ICON_TINT,
                        )
                    }
                }
            }
        }
    }

    private val proxies = LinkedHashMap<DarkReceiver, ProxyReceiver>()
    private var overrideMode: BB10StatusBarTintOverride = BB10StatusBarTintOverride.NONE

    fun setTintOverride(mode: BB10StatusBarTintOverride) {
        if (overrideMode == mode) {
            return
        }
        overrideMode = mode
        // Copy values to avoid concurrent modification if any callback triggers re-registration.
        for (proxy in proxies.values.toList()) {
            proxy.replayCurrent()
        }
    }

    fun setForceWhite(enabled: Boolean) {
        setTintOverride(
            if (enabled) {
                BB10StatusBarTintOverride.FORCE_LIGHT_CONTENT
            } else {
                BB10StatusBarTintOverride.NONE
            }
        )
    }

    override fun setIconsDarkArea(r: ArrayList<Rect>?) {
        delegate.setIconsDarkArea(r)
    }

    override fun addDarkReceiver(receiver: DarkReceiver) {
        if (proxies.containsKey(receiver)) {
            applyDark(receiver)
            return
        }
        val proxy = ProxyReceiver(receiver) { overrideMode }
        proxies[receiver] = proxy
        delegate.addDarkReceiver(proxy)
    }

    override fun removeDarkReceiver(receiver: DarkReceiver) {
        val proxy = proxies.remove(receiver) ?: return
        delegate.removeDarkReceiver(proxy)
    }

    override fun applyDark(receiver: DarkReceiver) {
        val proxy = proxies[receiver] ?: return
        if (overrideMode != BB10StatusBarTintOverride.NONE) {
            proxy.replayCurrent()
        } else {
            delegate.applyDark(proxy)
        }
    }

    override fun stop() {
        for (proxy in proxies.values.toList()) {
            delegate.removeDarkReceiver(proxy)
        }
        proxies.clear()
    }

    companion object {
        const val DARK_ICON_TINT: Int = 0xFF181A1E.toInt()
        private val EMPTY_AREAS = ArrayList<Rect>()
        private val FULL_SCREEN_AREAS = arrayListOf(Rect(-10000, -10000, 100000, 100000))
    }
}
