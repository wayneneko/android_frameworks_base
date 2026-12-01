/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.media.controls.domain.pipeline.MediaDataManager
import com.android.systemui.media.controls.shared.model.MediaData
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks active current-user media playback and dispatches transport controls for the minimalist
 * pure-white BB10 Lockscreen Media Strip positioned above the large clock.
 *
 * Combines [MediaDataManager.Listener] (pipeline semantic actions & metadata) with
 * [MediaSessionManager] live controller fallback so controls (`[⏮] [⏯] [⏭]`) and state stay
 * responsive across both legacy and Compose media pipelines.
 */
@SysUISingleton
class BB10LockscreenMediaController
@Inject
constructor(
    private val mediaDataManager: MediaDataManager,
    private val mediaSessionManager: MediaSessionManager,
    @Main private val mainExecutor: Executor,
) {

    private val started = AtomicBoolean(false)
    private val entriesByKey = LinkedHashMap<String, MediaData>()
    private val registeredControllers = LinkedHashMap<MediaSession.Token, MediaController>()

    @Volatile
    private var primaryMediaData: MediaData? = null

    @Volatile
    private var primaryController: MediaController? = null

    private val _state = MutableStateFlow(BB10LockscreenMediaState())
    val state: StateFlow<BB10LockscreenMediaState> = _state.asStateFlow()

    private val controllerCallback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                mainExecutor.execute { recomputeStateOnMain() }
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                mainExecutor.execute { recomputeStateOnMain() }
            }

            override fun onSessionDestroyed() {
                mainExecutor.execute { refreshActiveSessionsOnMain() }
            }
        }

    private val mediaDataListener =
        object : MediaDataManager.Listener {
            override fun onMediaDataLoaded(
                key: String,
                oldKey: String?,
                data: MediaData,
                immediately: Boolean,
            ) {
                mainExecutor.execute {
                    if (oldKey != null && oldKey != key) {
                        entriesByKey.remove(oldKey)
                    }
                    entriesByKey[key] = data
                    recomputeStateOnMain()
                }
            }

            override fun onMediaDataRemoved(key: String, userInitiated: Boolean) {
                mainExecutor.execute {
                    if (entriesByKey.remove(key) != null) {
                        recomputeStateOnMain()
                    }
                }
            }
        }

    private val activeSessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            mainExecutor.execute {
                updateRegisteredControllersOnMain(controllers.orEmpty())
                recomputeStateOnMain()
            }
        }

    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        mainExecutor.execute {
            mediaDataManager.addListener(mediaDataListener)
            try {
                mediaSessionManager.addOnActiveSessionsChangedListener(
                    activeSessionsListener,
                    null,
                    Handler(Looper.getMainLooper()),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering active media sessions listener", e)
            }
            refreshActiveSessionsOnMain()
        }
    }

    fun togglePlayPause() {
        mainExecutor.execute {
            val semantic = primaryMediaData?.semanticActions?.playOrPause?.action
            if (semantic != null) {
                runCatching { semantic.run() }
                return@execute
            }
            val ctrl = resolveTargetControllerOnMain() ?: return@execute
            runCatching {
                val pbState = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
                if (isPlaybackStatePlaying(pbState) || _state.value.isPlaying) {
                    ctrl.transportControls.pause()
                } else {
                    ctrl.transportControls.play()
                }
            }
        }
    }

    fun skipToPrevious() {
        mainExecutor.execute {
            val semantic = primaryMediaData?.semanticActions?.prevOrCustom?.action
            if (semantic != null) {
                runCatching { semantic.run() }
                return@execute
            }
            val ctrl = resolveTargetControllerOnMain() ?: return@execute
            runCatching { ctrl.transportControls.skipToPrevious() }
        }
    }

    fun skipToNext() {
        mainExecutor.execute {
            val semantic = primaryMediaData?.semanticActions?.nextOrCustom?.action
            if (semantic != null) {
                runCatching { semantic.run() }
                return@execute
            }
            val ctrl = resolveTargetControllerOnMain() ?: return@execute
            runCatching { ctrl.transportControls.skipToNext() }
        }
    }

    private fun refreshActiveSessionsOnMain() {
        val list =
            try {
                mediaSessionManager.getActiveSessionsForUser(null, UserHandle.ALL)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to query active MediaSessions", e)
                emptyList()
            }
        updateRegisteredControllersOnMain(list)
        recomputeStateOnMain()
    }

    private fun updateRegisteredControllersOnMain(controllers: List<MediaController>) {
        val nextTokens = HashSet<MediaSession.Token>(controllers.size)
        for (ctrl in controllers) {
            val token = ctrl.sessionToken
            nextTokens.add(token)
            if (!registeredControllers.containsKey(token)) {
                runCatching { ctrl.registerCallback(controllerCallback) }
                registeredControllers[token] = ctrl
            }
        }
        val iter = registeredControllers.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in nextTokens) {
                runCatching { entry.value.unregisterCallback(controllerCallback) }
                iter.remove()
            }
        }
    }

    private fun recomputeStateOnMain() {
        val activeCandidates =
            entriesByKey.values.filter { data ->
                if (!data.active || data.resumption) return@filter false
                val ctrl = data.token?.let { registeredControllers[it] }
                val pbState = ctrl?.playbackState?.state
                when {
                    data.isPlaying == true -> true
                    pbState != null -> isPlaybackStateActiveSession(pbState)
                    else -> false
                }
            }

        val chosenData =
            activeCandidates
                .sortedWith(
                    compareByDescending<MediaData> { it.isPlaying == true }
                        .thenByDescending { it.lastActive },
                )
                .firstOrNull()

        if (chosenData != null) {
            val matchingCtrl = chosenData.token?.let { registeredControllers[it] }
            val pbState = matchingCtrl?.playbackState?.state
            val playing =
                when {
                    pbState != null -> isPlaybackStatePlaying(pbState)
                    else -> chosenData.isPlaying == true
                }
            val meta = matchingCtrl?.metadata
            val title =
                chosenData.song?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_TITLE)
                        ?.toString()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
            val artist =
                chosenData.artist?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_ARTIST)
                        ?.toString()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                        ?.toString()
                        ?.trim()
                        .orEmpty()

            primaryMediaData = chosenData
            primaryController = matchingCtrl
            _state.value =
                BB10LockscreenMediaState(
                    active = true,
                    isPlaying = playing,
                    title = title.ifEmpty { chosenData.app.orEmpty() },
                    artist = artist,
                )
            return
        }

        // Fallback to live MediaController when an app plays audio via MediaSession before or
        // without a MediaDataManager notification card.
        val liveCtrl =
            registeredControllers.values.firstOrNull { ctrl ->
                val pb = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
                isPlaybackStatePlaying(pb)
            }
        if (liveCtrl != null) {
            val meta = liveCtrl.metadata
            val title =
                meta?.getText(MediaMetadata.METADATA_KEY_TITLE)
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
            val artist =
                meta?.getText(MediaMetadata.METADATA_KEY_ARTIST)
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: meta?.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
            if (title.isNotEmpty() || artist.isNotEmpty()) {
                primaryMediaData = null
                primaryController = liveCtrl
                _state.value =
                    BB10LockscreenMediaState(
                        active = true,
                        isPlaying = true,
                        title = title,
                        artist = artist,
                    )
                return
            }
        }

        primaryMediaData = null
        primaryController = null
        _state.value = BB10LockscreenMediaState(active = false)
    }

    private fun resolveTargetControllerOnMain(): MediaController? {
        primaryController?.let { return it }
        val token = primaryMediaData?.token ?: return null
        registeredControllers[token]?.let { return it }
        return try {
            mediaSessionManager
                .getActiveSessionsForUser(null, UserHandle.ALL)
                .firstOrNull { it.sessionToken == token }
        } catch (_: Exception) {
            null
        }
    }

    private fun isPlaybackStatePlaying(state: Int): Boolean {
        return state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_FAST_FORWARDING ||
            state == PlaybackState.STATE_REWINDING ||
            state == PlaybackState.STATE_SKIPPING_TO_NEXT ||
            state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ||
            state == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM
    }

    private fun isPlaybackStateActiveSession(state: Int): Boolean {
        return isPlaybackStatePlaying(state) || state == PlaybackState.STATE_PAUSED
    }

    companion object {
        private const val TAG = "BB10LsMediaCtrl"
    }
}
