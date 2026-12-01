/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.qs

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.android.systemui.media.controls.ui.view.MediaHost
import com.android.systemui.media.remedia.shared.flag.MediaControlsInComposeFlag
import com.android.systemui.media.remedia.ui.compose.Media
import com.android.systemui.media.remedia.ui.compose.MediaPresentationStyle
import com.android.systemui.media.remedia.ui.compose.MediaUiBehavior
import com.android.systemui.media.remedia.ui.viewmodel.MediaViewModel

/**
 * Conditional compact active media control bar rendered inside the BB10 Quick Settings dropdown
 * ONLY when active media playback/session exists. When inactive, the caller omits this composable
 * entirely (0dp height) to preserve the clean Passport OS 10.3 layout.
 */
@Composable
fun BB10MediaBar(
    mediaHost: MediaHost,
    mediaViewModelFactory: MediaViewModel.Factory,
    behavior: MediaUiBehavior,
    onSwipeToDismiss: () -> Unit,
    visible: () -> Boolean,
    expansion: () -> Float,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBB10QsPalette.current
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(palette.mediaBarBg)
    ) {
        if (MediaControlsInComposeFlag.isEnabled) {
            Media(
                viewModelFactory = mediaViewModelFactory,
                presentationStyle = MediaPresentationStyle.Compressed,
                behavior = behavior,
                onDismissed = onSwipeToDismiss,
                modifier = Modifier.fillMaxWidth(),
                visible = visible,
                location = Media.Location.QS,
                expansion = expansion,
            )
        } else {
            AndroidView(
                modifier = Modifier.fillMaxWidth(),
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        val hostView = mediaHost.hostView
                        // Safely detach if previously mounted in native QS STL before BB10 mode
                        // toggle. Wrapping in a dedicated FrameLayout ensures onRelease only clears
                        // this wrapper and never detaches hostView if another host already claimed
                        // it.
                        (hostView.parent as? ViewGroup)?.removeView(hostView)
                        addView(
                            hostView,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                },
                update = { wrapper ->
                    val hostView = mediaHost.hostView
                    if (hostView.parent !== wrapper) {
                        (hostView.parent as? ViewGroup)?.removeView(hostView)
                        wrapper.removeAllViews()
                        wrapper.addView(
                            hostView,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                },
                onReset = {},
                onRelease = { wrapper -> wrapper.removeAllViews() },
            )
        }
    }
}
