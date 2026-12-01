/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.app.Notification
import android.app.Person
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.android.systemui.bb10.BB10Constants
import java.util.Locale

/**
 * Deterministic notification classification and text extraction aligned 1:1 with
 * `org.p26.bb10launcher.hub.HubDeduplicator` and `HubNotificationListenerService`.
 *
 * Maps alerting/conversation notifications into the 5 BB10 OS 10.3 Lockscreen buckets (`BELL`,
 * `EMAIL`, `SMS`, `CHAT`, `CALL`), while filtering group summaries, ongoing foreground services,
 * media transport controls, active progress bars, and non-missed active calls.
 */
object BB10NotificationClassifier {

    private val PHONE_TOKEN_REGEX = Regex("\\+?[0-9][0-9\\s\\-().]{5,}[0-9]")

    private val KNOWN_SMS_PACKAGES = setOf(
        "com.android.messaging",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.moez.QKSMS",
        "dev.octoshrimpy.quik",
        "com.simplemobiletools.smsmessenger",
        "org.fossify.messages",
        "com.samsung.android.messaging",
    )

    private val KNOWN_DIALER_PACKAGES = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.incallui",
        "org.fossify.phone",
    )

    private val KNOWN_EMAIL_HINTS = listOf(
        "gmail",
        "email",
        "outlook",
        "k9",
        "thunderbird",
        "readdle.spark",
        "bluemail",
        "protonmail",
        "fairemail",
        "qqmail",
        "netease.mobimail",
        "netease.mail",
        "alimail",
        "foxmail",
        "mail189",
        "cj.peacock",
        "zoho.mail",
        "fastmail",
        "tutanota",
    )

    private val KNOWN_IM_PACKAGES_LOWER = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.wework",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "tw.nekomimi.nekogram",
        "uz.unnarsx.cherrygram",
        "org.aka.messenger",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.thoughtcrime.securesms",
        "com.discord",
        "com.slack",
        "jp.naver.line.android",
        "com.facebook.orca",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.larksuite.suite",
        "com.microsoft.teams",
        "im.vector.app",
        "chat.simplex.app",
        "network.loki.messenger",
    )

    private val KNOWN_SOCIAL_HINTS = listOf(
        "twitter",
        "instagram",
        "reddit",
        "weibo",
        "zhihu",
        "xingin.xhs",
        "bilibili",
        "mastodon",
        "threads",
    )

    private val KNOWN_CALENDAR_HINTS = listOf(
        "calendar",
        "etar",
        "agenda",
    )

    private val SYSTEM_HANDSHAKE_PACKAGES = setOf(
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.android.settings",
        "com.android.systemui",
        "com.google.android.gms",
        "com.android.nfc",
    )

    private val POSITIVE_CONFIRM_TOKENS = listOf(
        "接受", "同意", "允许", "确认", "配对", "连接", "接收",
        "accept", "allow", "approve", "confirm", "pair", "connect", "receive", "yes",
    )

    private val NEGATIVE_CONFIRM_TOKENS = listOf(
        "拒绝", "取消", "禁止", "忽略", "不",
        "decline", "reject", "cancel", "deny", "ignore", "dismiss", "no",
    )

    data class ClassifiedNotification(
        val sbnKey: String,
        val packageName: String,
        val userId: Int,
        val category: BB10LockscreenCategory,
        val rawTitle: String,
        val rawBody: String,
        val subText: String,
        val timestampMs: Long,
    )

    fun extractAndClassify(
        sbn: StatusBarNotification,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
    ): ClassifiedNotification? {
        val pkg = sbn.packageName ?: return null
        if (pkg == BB10Constants.BB10_LAUNCHER_PACKAGE) return null

        val notif = sbn.notification ?: return null
        val flags = notif.flags

        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null

        val extras: Bundle = notif.extras ?: Bundle.EMPTY
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            notif.category == Notification.CATEGORY_TRANSPORT
        ) {
            return null
        }

        val isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0

        // Skip active in-call timer notifications (handled by Telecom / InCallUI)
        if (isOngoing && notif.category == Notification.CATEGORY_CALL) return null

        // Route system confirmation popups (e.g. Bluetooth "Accept/Decline"), active transfer
        // progress bars (handled by BB10 Persistent Toast), and silent foreground-service daemons
        // out of Lockscreen/Hub unread buckets.
        if (!isEligibleLockscreenAlert(pkg, notif, extras, flags, isOngoing)) {
            return null
        }

        val extracted = extractTextContent(extras)
        if (extracted.isSelfSent) return null
        if (extracted.title.isBlank() &&
            extracted.body.isBlank() &&
            extracted.subText.isBlank()
        ) {
            return null
        }

        val category = classifyNotification(
            packageName = pkg,
            notificationCategory = notif.category,
            hasMessagingStyle = extracted.isMessagingStyle,
            title = extracted.title,
            body = extracted.body,
            defaultSmsPackage = defaultSmsPackage,
            defaultDialerPackage = defaultDialerPackage,
        ) ?: return null

        val body = extracted.body.ifBlank { extracted.subText }
        val timestamp = when {
            extracted.latestMessageTimestamp > 0L -> extracted.latestMessageTimestamp
            notif.`when` > 0L -> notif.`when`
            else -> sbn.postTime
        }

        return ClassifiedNotification(
            sbnKey = sbn.key,
            packageName = pkg,
            userId = sbn.user.identifier,
            category = category,
            rawTitle = extracted.title,
            rawBody = body,
            subText = extracted.subText,
            timestampMs = timestamp,
        )
    }

    /**
     * Mirrors `HubDeduplicator.classifyNotification`, returning `null` for non-missed active calls
     * and mapping `MISSED_CALL -> CALL`, `SMS -> SMS`, `EMAIL -> EMAIL`, `MESSAGE -> CHAT`,
     * and `CALL/CALENDAR/SOCIAL/SYSTEM -> BELL`.
     */
    fun classifyNotification(
        packageName: String,
        notificationCategory: String?,
        hasMessagingStyle: Boolean,
        title: String,
        body: String,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
    ): BB10LockscreenCategory? {
        val pkgLower = packageName.lowercase(Locale.ROOT)

        if (notificationCategory == Notification.CATEGORY_MISSED_CALL) {
            return BB10LockscreenCategory.CALL
        }

        if (isDialerPackage(packageName, defaultDialerPackage) ||
            notificationCategory == Notification.CATEGORY_CALL
        ) {
            val combined = "$title $body".lowercase(Locale.ROOT)
            return if (combined.contains("missed") || combined.contains("未接")) {
                BB10LockscreenCategory.CALL
            } else if (notificationCategory == Notification.CATEGORY_CALL) {
                // Skip non-missed active call notifications
                null
            } else {
                // Voicemail / finished call summary from dialer app
                BB10LockscreenCategory.BELL
            }
        }

        if (isSmsPackage(packageName, defaultSmsPackage)) {
            return BB10LockscreenCategory.SMS
        }

        if (notificationCategory == Notification.CATEGORY_EMAIL ||
            KNOWN_EMAIL_HINTS.any { pkgLower.contains(it) }
        ) {
            return BB10LockscreenCategory.EMAIL
        }

        if (notificationCategory == Notification.CATEGORY_EVENT ||
            notificationCategory == Notification.CATEGORY_REMINDER ||
            KNOWN_CALENDAR_HINTS.any { pkgLower.contains(it) }
        ) {
            return BB10LockscreenCategory.BELL
        }

        if (hasMessagingStyle ||
            notificationCategory == Notification.CATEGORY_MESSAGE ||
            pkgLower in KNOWN_IM_PACKAGES_LOWER
        ) {
            return BB10LockscreenCategory.CHAT
        }

        if (notificationCategory == Notification.CATEGORY_SOCIAL ||
            KNOWN_SOCIAL_HINTS.any { pkgLower.contains(it) }
        ) {
            return BB10LockscreenCategory.BELL
        }

        return BB10LockscreenCategory.BELL
    }

    fun isSmsPackage(packageName: String, defaultSmsPackage: String?): Boolean {
        return (!defaultSmsPackage.isNullOrBlank() && packageName == defaultSmsPackage) ||
            packageName in KNOWN_SMS_PACKAGES
    }

    fun isDialerPackage(packageName: String, defaultDialerPackage: String?): Boolean {
        return (!defaultDialerPackage.isNullOrBlank() && packageName == defaultDialerPackage) ||
            packageName in KNOWN_DIALER_PACKAGES
    }

    fun normalizePhoneDigits(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val digits = buildString(raw.length) {
            for (ch in raw) {
                if (ch in '0'..'9') append(ch)
            }
        }
        return if (digits.length >= 10) digits.substring(digits.length - 10) else digits
    }

    fun extractPhoneCandidates(vararg fields: String?): Set<String> {
        val candidates = HashSet<String>()
        for (field in fields) {
            if (field.isNullOrBlank()) continue
            val direct = normalizePhoneDigits(field)
            if (direct.length in 7..10 && field.all { it in '0'..'9' || it in "+- ()\t" }) {
                candidates.add(direct)
            }
            for (match in PHONE_TOKEN_REGEX.findAll(field)) {
                val norm = normalizePhoneDigits(match.value)
                if (norm.length >= 7) {
                    candidates.add(norm)
                }
            }
        }
        return candidates
    }

    private data class ExtractedText(
        val title: String,
        val body: String,
        val subText: String,
        val isMessagingStyle: Boolean,
        val isSelfSent: Boolean,
        val latestMessageTimestamp: Long,
    )

    @Suppress("DEPRECATION")
    private fun extractTextContent(extras: Bundle): ExtractedText {
        val conversationTitle =
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
                ?.toString()
                ?.trim()
                .orEmpty()
        val subText =
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
                ?.toString()
                ?.trim()
                .orEmpty()

        val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (!rawMessages.isNullOrEmpty()) {
            val messages =
                Notification.MessagingStyle.Message.getMessagesFromBundleArray(rawMessages)
            if (!messages.isNullOrEmpty()) {
                val latest = messages.last()
                val selfPerson =
                    extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
                val selfDisplayName =
                    extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)
                        ?.toString()
                        ?.trim()
                        .orEmpty()

                val latestPerson = latest.senderPerson
                val sender =
                    latestPerson?.name?.toString()?.trim()
                        ?: latest.sender?.toString()?.trim().orEmpty()
                val text = latest.text?.toString()?.trim().orEmpty()

                val isSelfSent =
                    (latestPerson == null && latest.sender == null) ||
                        (selfPerson != null &&
                            latestPerson != null &&
                            samePerson(selfPerson, latestPerson)) ||
                        (selfDisplayName.isNotEmpty() &&
                            sender.equals(selfDisplayName, ignoreCase = true))

                val fallbackIncomingSender =
                    messages
                        .lastOrNull { msg ->
                            val p = msg.senderPerson
                            val s =
                                p?.name?.toString()?.trim()
                                    ?: msg.sender?.toString()?.trim().orEmpty()
                            val self =
                                (p == null && msg.sender == null) ||
                                    (selfPerson != null &&
                                        p != null &&
                                        samePerson(selfPerson, p)) ||
                                    (selfDisplayName.isNotEmpty() &&
                                        s.equals(selfDisplayName, ignoreCase = true))
                            !self && s.isNotEmpty()
                        }
                        ?.let {
                            it.senderPerson?.name?.toString()?.trim()
                                ?: it.sender?.toString()?.trim()
                        }
                        .orEmpty()

                val title =
                    when {
                        conversationTitle.isNotEmpty() -> conversationTitle
                        !isSelfSent && sender.isNotEmpty() -> sender
                        fallbackIncomingSender.isNotEmpty() -> fallbackIncomingSender
                        else ->
                            extras.getCharSequence(Notification.EXTRA_TITLE)
                                ?.toString()
                                ?.trim()
                                .orEmpty()
                    }
                val body =
                    when {
                        conversationTitle.isNotEmpty() &&
                            sender.isNotEmpty() &&
                            sender != conversationTitle -> "$sender: $text"
                        else -> text
                    }

                return ExtractedText(
                    title = title,
                    body = body,
                    subText = subText,
                    isMessagingStyle = true,
                    isSelfSent = isSelfSent,
                    latestMessageTimestamp = latest.timestamp,
                )
            }
        }

        val title =
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG)
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)
                    ?.toString()
                    ?.trim()
                    .orEmpty()

        val bigText =
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?.toString()
                ?.trim()
                .orEmpty()
        val plainText =
            extras.getCharSequence(Notification.EXTRA_TEXT)
                ?.toString()
                ?.trim()
                .orEmpty()
        val textLines =
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.trim()?.takeIf { line -> line.isNotEmpty() } }
                .orEmpty()

        val body =
            when {
                bigText.isNotEmpty() -> bigText
                plainText.isNotEmpty() -> plainText
                textLines.isNotEmpty() -> textLines.takeLast(2).joinToString(" • ")
                else -> ""
            }

        return ExtractedText(
            title = title,
            body = body,
            subText = subText.ifEmpty { conversationTitle },
            isMessagingStyle = false,
            isSelfSent = false,
            latestMessageTimestamp = 0L,
        )
    }

    private fun isEligibleLockscreenAlert(
        pkg: String,
        notif: Notification,
        extras: Bundle,
        flags: Int,
        isOngoing: Boolean,
    ): Boolean {
        val isCallOrAlarm = notif.category == Notification.CATEGORY_CALL ||
            notif.category == Notification.CATEGORY_ALARM ||
            notif.category == Notification.CATEGORY_STOPWATCH
        if (isCallOrAlarm) {
            return true
        }

        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0).coerceAtLeast(0)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val hasProgress = indeterminate ||
            progressMax > 0 ||
            (isOngoing && notif.category == Notification.CATEGORY_PROGRESS)
        if (hasProgress) {
            return false
        }

        val actions = notif.actions
        val hasReplyInput = actions?.any { act ->
            act.remoteInputs?.any { it.allowFreeFormInput } == true
        } == true

        if (!hasReplyInput && !actions.isNullOrEmpty()) {
            var hasPositive = false
            var hasNegative = false
            for (act in actions) {
                if (act.actionIntent == null) continue
                val label = act.title?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (label.isEmpty()) continue
                if (POSITIVE_CONFIRM_TOKENS.any { label.contains(it) }) hasPositive = true
                if (NEGATIVE_CONFIRM_TOKENS.any { label.contains(it) }) hasNegative = true
            }
            val isBluetoothIncomingConfirm = pkg.contains("bluetooth", ignoreCase = true) &&
                (notif.group?.contains("INCOMING_FILE_CONFIRM", ignoreCase = true) == true ||
                    (hasPositive && hasNegative))
            val isSystemHandshake = (isOngoing || pkg in SYSTEM_HANDSHAKE_PACKAGES) &&
                hasPositive &&
                hasNegative
            if (isBluetoothIncomingConfirm || isSystemHandshake) {
                return false
            }
        }

        val isForegroundService = (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (isForegroundService) return false
        if (isOngoing &&
            (actions.isNullOrEmpty() || notif.category == Notification.CATEGORY_SERVICE)
        ) {
            return false
        }

        return true
    }

    private fun samePerson(a: Person, b: Person): Boolean {
        if (!a.key.isNullOrEmpty() && a.key == b.key) return true
        if (!a.uri.isNullOrEmpty() && a.uri == b.uri) return true
        val nameA = a.name?.toString()?.trim().orEmpty()
        val nameB = b.name?.toString()?.trim().orEmpty()
        return nameA.isNotEmpty() && nameA.equals(nameB, ignoreCase = true)
    }
}
