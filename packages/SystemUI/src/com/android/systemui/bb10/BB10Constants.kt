/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10

/**
 * Shared constants for BB10 UI Mode coordination across SystemUI, BB10Launcher,
 * Launcher3, and DeviceSettings.
 */
object BB10Constants {

    /**
     * Literal {@code Settings.Secure} key controlling global BB10 UI Mode.
     * Uses a literal string so {@code frameworks/base/core/.../Settings.java} is never modified.
     */
    const val SECURE_KEY_BB10_UI_ENABLED = "bb10_ui_enabled"

    /** Package name of the BB10 home launcher. */
    const val BB10_LAUNCHER_PACKAGE = "org.p26.bb10launcher"

    /** Package name of the default AOSP/LineageOS Launcher3 home app. */
    const val NATIVE_LAUNCHER_PACKAGE = "com.android.launcher3"
}
