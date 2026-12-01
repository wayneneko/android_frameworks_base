/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.statusbar

import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Icon
import com.android.internal.statusbar.StatusBarIcon
import com.android.systemui.res.R

/**
 * Slot partitioning and icon remapping rules for the BB10 OS 10.3 status bar.
 */
object BB10StatusBarSlots {

    /**
     * Returns the set of communication & wireless signal slot names that belong strictly on the
     * right cluster in BB10 UI Mode (and must be excluded from the left cluster).
     */
    @JvmStatic
    fun getCommunicationSlots(resources: Resources): Set<String> =
        linkedSetOf(
            resources.getString(com.android.internal.R.string.status_bar_wifi),
            resources.getString(com.android.internal.R.string.status_bar_mobile),
            resources.getString(com.android.internal.R.string.status_bar_stacked_mobile),
            resources.getString(com.android.internal.R.string.status_bar_airplane),
            resources.getString(com.android.internal.R.string.status_bar_no_calling),
            resources.getString(com.android.internal.R.string.status_bar_ethernet),
            resources.getString(com.android.internal.R.string.status_bar_oem_satellite),
            resources.getString(com.android.internal.R.string.status_bar_call_strength),
            resources.getString(com.android.internal.R.string.status_bar_data_connection),
            resources.getString(com.android.internal.R.string.status_bar_phone_signal),
            resources.getString(com.android.internal.R.string.status_bar_phone_evdo_signal),
            "oem_satellite",
        )

    /**
     * Returns the left-cluster fixed blocklist: all communication/network slots plus native
     * battery and clock slots (which have dedicated BB10 containers).
     */
    @JvmStatic
    fun getLeftClusterBlockedSlots(resources: Resources): Set<String> {
        val slots = LinkedHashSet<String>(getCommunicationSlots(resources))
        slots.add(resources.getString(com.android.internal.R.string.status_bar_battery))
        slots.add(resources.getString(com.android.internal.R.string.status_bar_clock))
        return slots
    }

    /**
     * Maps native Android status bar icons to their BB10 OS 10.3 equivalents without mutating
     * the caller's [StatusBarIcon] instance (preserving 100% lossless native fallback).
     */
    @JvmStatic
    fun mapIconForBB10(context: Context, slot: String, icon: StatusBarIcon): StatusBarIcon {
        val res = context.resources
        val targetDrawableRes =
            when (slot) {
                res.getString(com.android.internal.R.string.status_bar_airplane) ->
                    R.drawable.stat_sys_bb10_airplane
                res.getString(com.android.internal.R.string.status_bar_vpn) ->
                    R.drawable.stat_sys_bb10_vpn
                res.getString(com.android.internal.R.string.status_bar_mute) ->
                    R.drawable.stat_sys_bb10_ringer_silent
                res.getString(com.android.internal.R.string.status_bar_volume) ->
                    R.drawable.stat_sys_bb10_ringer_vibrate
                res.getString(com.android.internal.R.string.status_bar_zen) ->
                    R.drawable.stat_sys_bb10_zen
                res.getString(com.android.internal.R.string.status_bar_alarm_clock) ->
                    R.drawable.stat_sys_bb10_alarm
                res.getString(com.android.internal.R.string.status_bar_location) ->
                    R.drawable.stat_sys_bb10_location
                res.getString(com.android.internal.R.string.status_bar_rotate) ->
                    R.drawable.stat_sys_bb10_rotate
                res.getString(com.android.internal.R.string.status_bar_hotspot) ->
                    R.drawable.stat_sys_bb10_hotspot
                res.getString(com.android.internal.R.string.status_bar_headset) ->
                    R.drawable.stat_sys_bb10_headset
                res.getString(com.android.internal.R.string.status_bar_nfc) ->
                    R.drawable.stat_sys_bb10_nfc
                else -> 0
            }

        if (targetDrawableRes == 0) {
            return icon
        }

        val currentIcon = icon.icon
        if (
            currentIcon != null &&
                currentIcon.type == Icon.TYPE_RESOURCE &&
                currentIcon.resId == targetDrawableRes &&
                icon.preloadedIcon == null
        ) {
            return icon
        }

        val cloned = icon.clone()
        cloned.pkg = context.packageName
        cloned.icon = Icon.createWithResource(context, targetDrawableRes)
        cloned.preloadedIcon = null
        cloned.type = StatusBarIcon.Type.SystemIcon
        cloned.shape = StatusBarIcon.Shape.WRAP_CONTENT
        return cloned
    }
}
