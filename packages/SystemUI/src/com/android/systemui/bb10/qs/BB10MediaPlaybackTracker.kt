/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.media.controls.domain.pipeline.MediaDataManager
import com.android.systemui.media.controls.shared.model.MediaData
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether any current-user media session is actively playing (`data.active &&
 * data.isPlaying == true`) via [MediaDataManager], independent of `SceneContainerFlag` /
 * `MediaControlsInComposeFlag` so the BB10 QS dropdown active media bar works reliably in both
 * legacy (`LegacyMediaDataManagerImpl`) and modern (`MediaCarouselInteractor`) pipelines.
 */
@SysUISingleton
class BB10MediaPlaybackTracker
@Inject
constructor(
    private val mediaDataManager: MediaDataManager,
) : CoreStartable {

    private val lock = Any()
    private val registered = AtomicBoolean(false)
    private val activePlayingByKey = LinkedHashMap<String, Boolean>()

    private val _isMediaPlaying = MutableStateFlow(false)
    val isMediaPlaying: StateFlow<Boolean> = _isMediaPlaying.asStateFlow()

    private val mediaListener =
        object : MediaDataManager.Listener {
            override fun onMediaDataLoaded(
                key: String,
                oldKey: String?,
                data: MediaData,
                immediately: Boolean,
            ) {
                val playing = data.active && !data.resumption && data.isPlaying == true
                synchronized(lock) {
                    if (oldKey != null && oldKey != key) {
                        activePlayingByKey.remove(oldKey)
                    }
                    activePlayingByKey[key] = playing
                    _isMediaPlaying.value = activePlayingByKey.values.any { it }
                }
            }

            override fun onMediaDataRemoved(key: String, userInitiated: Boolean) {
                synchronized(lock) {
                    if (activePlayingByKey.remove(key) != null) {
                        _isMediaPlaying.value = activePlayingByKey.values.any { it }
                    }
                }
            }
        }

    override fun start() {
        ensureRegistered()
    }

    fun ensureRegistered() {
        if (registered.compareAndSet(false, true)) {
            mediaDataManager.addListener(mediaListener)
        }
    }
}
