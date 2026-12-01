/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10

import com.android.systemui.CoreStartable
import com.android.systemui.bb10.qs.BB10MediaPlaybackTracker
import dagger.Binds
import dagger.Module
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap

/**
 * Dagger bindings for BB10 UI Mode and Quick Settings media playback tracking.
 */
@Module
interface BB10Module {

    @Binds
    @IntoMap
    @ClassKey(BB10UiModeRepository::class)
    fun bindBB10UiModeRepositoryStartable(impl: BB10UiModeRepository): CoreStartable

    @Binds
    @IntoMap
    @ClassKey(BB10MediaPlaybackTracker::class)
    fun bindBB10MediaPlaybackTrackerStartable(impl: BB10MediaPlaybackTracker): CoreStartable
}
