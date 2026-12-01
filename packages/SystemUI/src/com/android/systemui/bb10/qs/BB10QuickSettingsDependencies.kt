/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import android.content.Intent
import android.provider.Settings
import com.android.systemui.bb10.BB10PeekStatusBarController
import com.android.systemui.bb10.BB10ShadeStatusBarState
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.shade.ShadeController
import com.android.systemui.statusbar.phone.ui.StatusBarIconController
import com.android.systemui.statusbar.phone.ui.TintedIconManager
import com.android.systemui.statusbar.pipeline.airplane.domain.interactor.AirplaneModeInteractor
import com.android.systemui.statusbar.pipeline.battery.domain.interactor.BatteryInteractor
import com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MobileIconsInteractor
import com.android.systemui.statusbar.pipeline.wifi.domain.interactor.WifiInteractor
import com.android.systemui.statusbar.window.StatusBarWindowControllerStore
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * Bundled Dagger dependencies used by the BB10 OS 10.3 Quick Settings dropdown panel.
 *
 * Keeping these consolidated in a single `@SysUISingleton` holder avoids bloating
 * `QSFragmentComposeViewModel`'s constructor while keeping every dependency cleanly injected.
 */
@SysUISingleton
class BB10QuickSettingsDependencies
@Inject
constructor(
    val bb10UiModeRepository: BB10UiModeRepository,
    val activityStarter: ActivityStarter,
    val shadeController: ShadeController,
    val batteryInteractor: BatteryInteractor,
    val wifiInteractor: WifiInteractor,
    val mobileIconsInteractor: MobileIconsInteractor,
    val airplaneModeInteractor: AirplaneModeInteractor,
    val statusBarIconController: StatusBarIconController,
    val tintedIconManagerFactory: TintedIconManager.Factory,
    private val bb10MediaPlaybackTracker: BB10MediaPlaybackTracker,
    private val statusBarWindowControllerStore: StatusBarWindowControllerStore,
    private val bb10PeekStatusBarController: BB10PeekStatusBarController,
) {
    init {
        bb10MediaPlaybackTracker.ensureRegistered()
    }

    /** True strictly when at least one active current-user media entry is currently playing. */
    val isMediaPlaying: StateFlow<Boolean>
        get() = bb10MediaPlaybackTracker.isMediaPlaying

    /** Non-immersive BB10 Quick Settings / EditMode status bar backdrop & theme state. */
    val shadeStatusBarState: StateFlow<BB10ShadeStatusBarState>
        get() = bb10PeekStatusBarController.shadeStatusBarState

    /** Updates the non-immersive BB10 Quick Settings / EditMode status bar state synchronously on main. */
    fun updateShadeStatusBarState(
        active: Boolean,
        isDarkTheme: Boolean,
        panelBgArgb: Int,
    ) {
        bb10PeekStatusBarController.updateShadeStatusBarState(
            active = active,
            isDarkTheme = isDarkTheme,
            panelBgArgb = panelBgArgb,
        )
    }

    /** Launches Android Display Settings and dismisses the shade/keyguard. */
    fun openDisplaySettings() {
        activityStarter.postStartActivityDismissingKeyguard(
            Intent(Settings.ACTION_DISPLAY_SETTINGS),
            /* delay= */ 0,
        )
    }

    /** Smoothly collapses the notification/QS shade. */
    fun collapseShade() {
        shadeController.animateCollapseShade()
    }

    /**
     * Ensures the genuine system status bar window remains shown over fullscreen/immersive apps
     * while the BB10 Quick Settings drawer slides out beneath it.
     */
    fun setShadeStatusBarVisible(displayId: Int, visible: Boolean) {
        statusBarWindowControllerStore.forDisplay(displayId)?.setBB10ShadeStatusBarVisible(visible)
    }

    /** Immediately collapses any lingering bottom-edge Peek date bar when QS shade opens. */
    fun dismissPeekStatusBarIfActive() {
        val state = bb10PeekStatusBarController.currentState
        if (state.showBatteryPercent || state.showBlackDateHeader || state.isLingeringCancel) {
            bb10PeekStatusBarController.updatePeekState(
                showBatteryPercent = false,
                showBlackDateHeader = false,
                lingerOnCancel = false,
                immediateClear = true,
            )
        }
    }
}
