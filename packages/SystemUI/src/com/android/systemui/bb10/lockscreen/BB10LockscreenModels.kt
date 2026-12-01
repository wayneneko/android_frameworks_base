/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.app.PendingIntent

enum class BB10LockscreenCategory(val code: Int) {
    BELL(1),
    EMAIL(2),
    SMS(3),
    CHAT(4),
    CALL(5);

    companion object {
        @JvmStatic
        fun fromCode(code: Int): BB10LockscreenCategory? =
            entries.firstOrNull { it.code == code }
    }
}

data class BB10LockscreenNotifItem(
    val id: String,
    val category: BB10LockscreenCategory,
    val title: String,
    val body: String,
    val timestampMs: Long,
    val contentIntent: PendingIntent? = null,
    val packageName: String = "",
    val userId: Int = 0,
)

data class BB10LockscreenNotifState(
    val showNotifications: Boolean = true,
    val counts: Map<BB10LockscreenCategory, Int> = emptyMap(),
    val itemsByCategory: Map<BB10LockscreenCategory, List<BB10LockscreenNotifItem>> = emptyMap(),
    val sparkCategories: Set<BB10LockscreenCategory> = emptySet(),
) {
    val activeCategories: List<BB10LockscreenCategory>
        get() =
            BB10LockscreenCategory.entries
                .filter { (counts[it] ?: 0) > 0 }
                .sortedWith(
                    compareByDescending<BB10LockscreenCategory> { cat ->
                        itemsByCategory[cat]?.maxOfOrNull { it.timestampMs } ?: 0L
                    }.thenBy { it.ordinal }
                )
}

data class BB10LockscreenMediaState(
    val active: Boolean = false,
    val isPlaying: Boolean = false,
    val title: String = "",
    val artist: String = "",
)
