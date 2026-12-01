/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10.lockscreen

import android.app.Notification
import android.app.role.OnRoleHoldersChangedListener
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.UserInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import android.util.LruCache
import android.util.SparseArray
import com.android.systemui.CoreStartable
import com.android.systemui.bb10.BB10Constants
import com.android.systemui.bb10.BB10UiModeRepository
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.NotificationLockscreenUserManager
import com.android.systemui.statusbar.notification.DynamicPrivacyController
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.CommonNotifCollection
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.io.PrintWriter
import java.util.EnumMap
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for BB10 Lockscreen categorized notifications (`BELL`, `EMAIL`, `SMS`,
 * `CHAT`, `CALL`), unseen Red Spark (`*`) badge state, and two-tap `点按打开` launch metadata.
 *
 * 1. **Direct-Boot Safe Primary Source**: Reads live notifications from [CommonNotifCollection]
 *    and enforces Android lockscreen visibility & sensitive-content redaction rules via
 *    [NotificationLockscreenUserManager] and [DynamicPrivacyController].
 * 2. **Post-Unlock Hub Fusion & Spark Sync**: Once the current user is unlocked
 *    (`UserManager.isUserUnlocked`) and BB10 UI Mode is active, binds to
 *    `org.p26.bb10launcher.hub.HubPeekService` as the foreground user, deduplicating and merging
 *    unread `SMS`/`MMS`/`CALL` & persisted Hub items, reconciling category counts, and advancing
 *    `lastHubSeenMs` when [MSG_FULL_HUB_VISIBLE] fires so unseen `#FF3333` Spark (`*`) badges
 *    clear automatically after visiting BlackBerry Hub.
 */
@SysUISingleton
class BB10LockscreenNotificationRepository
@Inject
constructor(
    @Application private val context: Context,
    private val commonNotifCollection: CommonNotifCollection,
    private val lockscreenUserManager: NotificationLockscreenUserManager,
    private val dynamicPrivacyController: DynamicPrivacyController,
    private val keyguardStateController: KeyguardStateController,
    private val roleManager: RoleManager,
    private val userManager: UserManager,
    private val userTracker: UserTracker,
    private val bb10UiModeRepository: BB10UiModeRepository,
    @Main private val mainHandler: Handler,
    @Main private val mainExecutor: Executor,
) : CoreStartable {

    private data class HubProviderRecord(
        val id: String,
        val category: BB10LockscreenCategory,
        val title: String,
        val body: String,
        val appName: String,
        val timestampMs: Long,
        val sbnKeys: Set<String>,
    )

    private data class LiveClassifiedEntry(
        val item: BB10LockscreenNotifItem,
        val rawTitle: String,
        val rawBody: String,
        val subText: String,
    )

    private val _state = MutableStateFlow(BB10LockscreenNotifState())
    val state: StateFlow<BB10LockscreenNotifState> = _state.asStateFlow()

    private val appLabelCache = object : LruCache<String, String>(128) {}

    private var started = false
    private var rebuildScheduled = false

    private var defaultSmsPackage: String? = null
    private var defaultDialerPackage: String? = null

    // Secondary HubPeekService IPC state (main-thread confined)
    private var hubBound = false
    private var hubBoundUserId: Int = UserHandle.USER_NULL
    private var hubServiceMessenger: Messenger? = null
    private var hubCounts: Map<BB10LockscreenCategory, Int> = emptyMap()
    private var hubProviderItems: List<HubProviderRecord> = emptyList()

    // Unseen Red Spark (*) tracking (main-thread confined)
    private var lastHubSeenMs: Long = 0L
    private val clearedCategoryMs =
        EnumMap<BB10LockscreenCategory, Long>(BB10LockscreenCategory::class.java)
    private val seenItemIds = HashSet<String>()

    private val incomingHubHandler =
        Handler(mainHandler.looper) { msg ->
            handleHubMessage(msg)
        }
    private val clientMessenger = Messenger(incomingHubHandler)

    private val rebuildRunnable = Runnable {
        rebuildScheduled = false
        rebuildStateOnMain()
    }

    private val rebindHubRunnable = Runnable {
        syncHubBindingOnMain()
    }

    private val hubConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) return
                val messenger = Messenger(service)
                hubServiceMessenger = messenger
                sendHubMessage(messenger, MSG_REGISTER_CLIENT)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                hubServiceMessenger = null
                clearHubDataAndRebuild()
                scheduleHubRebindIfNeeded()
            }

            override fun onBindingDied(name: ComponentName?) {
                unbindHubOnMain(sendUnregister = false)
                clearHubDataAndRebuild()
                scheduleHubRebindIfNeeded()
            }

            override fun onNullBinding(name: ComponentName?) {
                unbindHubOnMain(sendUnregister = false)
                clearHubDataAndRebuild()
            }
        }

    private val notifCollectionListener =
        object : NotifCollectionListener {
            override fun onEntryAdded(entry: NotificationEntry) = scheduleRebuild()
            override fun onEntryUpdated(entry: NotificationEntry) = scheduleRebuild()
            override fun onEntryRemoved(entry: NotificationEntry, reason: Int) = scheduleRebuild()
            override fun onRankingApplied() = scheduleRebuild()
        }

    private val notifStateChangedListener =
        NotificationLockscreenUserManager.NotificationStateChangedListener {
            scheduleRebuild()
        }

    private val lockscreenUserChangedListener =
        object : NotificationLockscreenUserManager.UserChangedListener {
            override fun onUserChanged(userId: Int) {
                refreshRoleHoldersOnMain(userId)
                syncHubBindingOnMain()
                scheduleRebuild()
            }

            override fun onCurrentProfilesChanged(currentProfiles: SparseArray<UserInfo>?) {
                scheduleRebuild()
            }
        }

    private val dynamicPrivacyListener =
        DynamicPrivacyController.Listener {
            scheduleRebuild()
        }

    private val keyguardCallback =
        object : KeyguardStateController.Callback {
            override fun onUnlockedChanged() = scheduleRebuild()
            override fun onKeyguardShowingChanged() = scheduleRebuild()
            override fun onPrimaryBouncerShowingChanged() = scheduleRebuild()
        }

    private val roleHoldersListener =
        OnRoleHoldersChangedListener { roleName, user ->
            if (roleName == RoleManager.ROLE_SMS || roleName == RoleManager.ROLE_DIALER) {
                val currentUserId = currentActiveUserId()
                if (user.identifier == UserHandle.USER_ALL || user.identifier == currentUserId) {
                    refreshRoleHoldersOnMain(currentUserId)
                    scheduleRebuild()
                }
            }
        }

    private val userTrackerCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                appLabelCache.evictAll()
                clearedCategoryMs.clear()
                seenItemIds.clear()
                lastHubSeenMs = 0L
                refreshRoleHoldersOnMain(newUser)
                syncHubBindingOnMain()
                scheduleRebuild()
            }
        }

    private val bb10ModeListener =
        BB10UiModeRepository.Listener {
            syncHubBindingOnMain()
            scheduleRebuild()
        }

    private val userUnlockedReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_UNLOCKED ||
                    intent?.action == Intent.ACTION_LOCALE_CHANGED
                ) {
                    if (intent.action == Intent.ACTION_LOCALE_CHANGED) {
                        appLabelCache.evictAll()
                    }
                    refreshRoleHoldersOnMain(currentActiveUserId())
                    syncHubBindingOnMain()
                    scheduleRebuild()
                }
            }
        }

    override fun start() {
        runOnMain {
            if (started) return@runOnMain
            started = true

            val initialUser = currentActiveUserId()
            refreshRoleHoldersOnMain(initialUser)

            commonNotifCollection.addCollectionListener(notifCollectionListener)
            lockscreenUserManager.addNotificationStateChangedListener(notifStateChangedListener)
            lockscreenUserManager.addUserChangedListener(lockscreenUserChangedListener)
            dynamicPrivacyController.addListener(dynamicPrivacyListener)
            keyguardStateController.addCallback(keyguardCallback)
            userTracker.addCallback(userTrackerCallback, mainExecutor)
            bb10UiModeRepository.addListener(bb10ModeListener)

            try {
                roleManager.addOnRoleHoldersChangedListenerAsUser(
                    mainExecutor,
                    roleHoldersListener,
                    UserHandle.ALL,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register role holders listener", e)
            }

            try {
                val filter =
                    IntentFilter().apply {
                        addAction(Intent.ACTION_USER_UNLOCKED)
                        addAction(Intent.ACTION_LOCALE_CHANGED)
                    }
                context.registerReceiverAsUser(
                    userUnlockedReceiver,
                    UserHandle.ALL,
                    filter,
                    null,
                    mainHandler,
                    Context.RECEIVER_EXPORTED,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register user unlocked receiver", e)
            }

            syncHubBindingOnMain()
            rebuildStateOnMain()
        }
    }

    /**
     * Marks all currently present items in [category] as seen so its `#FF3333` Red Spark (`*`)
     * badge clears immediately when an item is opened via `点按打开`.
     */
    fun clearSparkForCategory(category: BB10LockscreenCategory) {
        runOnMain {
            val currentItems = _state.value.itemsByCategory[category].orEmpty()
            var maxTs = System.currentTimeMillis()
            for (item in currentItems) {
                seenItemIds.add(item.id)
                if (item.timestampMs > maxTs) {
                    maxTs = item.timestampMs
                }
            }
            val prev = clearedCategoryMs[category] ?: 0L
            clearedCategoryMs[category] = maxOf(prev, maxTs)
            rebuildStateOnMain()
        }
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        val snap = _state.value
        pw.println("BB10LockscreenNotificationRepository:")
        pw.println("  started=$started")
        pw.println("  showNotifications=${snap.showNotifications}")
        pw.println("  counts=${snap.counts}")
        pw.println("  sparkCategories=${snap.sparkCategories}")
        pw.println("  activeCategories=${snap.activeCategories}")
        pw.println("  hubBound=$hubBound hubConnected=${hubServiceMessenger != null} hubUser=$hubBoundUserId")
        pw.println("  hubCounts=$hubCounts hubProvItems=${hubProviderItems.size} lastHubSeenMs=$lastHubSeenMs")
        pw.println("  defaultSms=$defaultSmsPackage defaultDialer=$defaultDialerPackage")
    }

    private fun currentActiveUserId(): Int {
        val lsUser = lockscreenUserManager.currentUserId
        return if (lsUser != UserHandle.USER_NULL) lsUser else userTracker.userId
    }

    private fun refreshRoleHoldersOnMain(userId: Int) {
        val handle = UserHandle.of(userId)
        defaultSmsPackage =
            runCatching {
                roleManager.getRoleHoldersAsUser(RoleManager.ROLE_SMS, handle).firstOrNull()
            }.getOrNull()
        defaultDialerPackage =
            runCatching {
                roleManager.getRoleHoldersAsUser(RoleManager.ROLE_DIALER, handle).firstOrNull()
            }.getOrNull()
    }

    private fun isUserUnlockedSafe(userId: Int): Boolean {
        return try {
            userManager.isUserUnlocked(userId)
        } catch (_: Exception) {
            false
        }
    }

    private fun shouldBindHub(userId: Int): Boolean {
        return bb10UiModeRepository.isEnabledNow &&
            userId >= 0 &&
            isUserUnlockedSafe(userId)
    }

    private fun syncHubBindingOnMain() {
        mainHandler.removeCallbacks(rebindHubRunnable)
        val userId = currentActiveUserId()
        if (!shouldBindHub(userId)) {
            if (hubBound) {
                unbindHubOnMain(sendUnregister = true)
                clearHubDataAndRebuild()
            }
            return
        }

        if (hubBound && hubBoundUserId != userId) {
            unbindHubOnMain(sendUnregister = true)
            hubCounts = emptyMap()
            hubProviderItems = emptyList()
        }

        if (!hubBound) {
            try {
                val intent =
                    Intent(ACTION_HUB_PEEK).apply {
                        component = ComponentName(HUB_PACKAGE, HUB_SERVICE_CLASS)
                    }
                val bound =
                    context.bindServiceAsUser(
                        intent,
                        hubConnection,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                        UserHandle.of(userId),
                    )
                if (bound) {
                    hubBound = true
                    hubBoundUserId = userId
                } else {
                    hubBound = false
                    hubBoundUserId = UserHandle.USER_NULL
                    scheduleHubRebindIfNeeded()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to bind HubPeekService for user $userId", e)
                hubBound = false
                hubBoundUserId = UserHandle.USER_NULL
                scheduleHubRebindIfNeeded()
            }
        }
    }

    private fun scheduleHubRebindIfNeeded() {
        mainHandler.removeCallbacks(rebindHubRunnable)
        if (shouldBindHub(currentActiveUserId())) {
            mainHandler.postDelayed(rebindHubRunnable, HUB_REBIND_DELAY_MS)
        }
    }

    private fun unbindHubOnMain(sendUnregister: Boolean) {
        mainHandler.removeCallbacks(rebindHubRunnable)
        val svc = hubServiceMessenger
        hubServiceMessenger = null
        if (sendUnregister && svc != null) {
            sendHubMessage(svc, MSG_UNREGISTER_CLIENT)
        }
        if (hubBound) {
            runCatching { context.unbindService(hubConnection) }
            hubBound = false
            hubBoundUserId = UserHandle.USER_NULL
        }
    }

    private fun sendHubMessage(service: Messenger, what: Int) {
        val msg = Message.obtain(null, what).apply { replyTo = clientMessenger }
        try {
            service.send(msg)
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed sending msg=$what to HubPeekService", e)
        }
    }

    private fun handleHubMessage(msg: Message): Boolean {
        when (msg.what) {
            MSG_FULL_HUB_VISIBLE -> {
                var maxKnownTs = System.currentTimeMillis()
                for (list in _state.value.itemsByCategory.values) {
                    for (item in list) {
                        seenItemIds.add(item.id)
                        if (item.timestampMs > maxKnownTs) {
                            maxKnownTs = item.timestampMs
                        }
                    }
                }
                for (prov in hubProviderItems) {
                    seenItemIds.add("hub:${prov.id}")
                    if (prov.timestampMs > maxKnownTs) {
                        maxKnownTs = prov.timestampMs
                    }
                }
                lastHubSeenMs = maxOf(lastHubSeenMs, maxKnownTs)
                scheduleRebuild()
                return true
            }
            MSG_UNREAD_COUNTS -> {
                val data = msg.data
                val nextCounts =
                    EnumMap<BB10LockscreenCategory, Int>(BB10LockscreenCategory::class.java)
                nextCounts[BB10LockscreenCategory.BELL] = msg.arg1.coerceAtLeast(0)
                nextCounts[BB10LockscreenCategory.SMS] = msg.arg2.coerceAtLeast(0)
                nextCounts[BB10LockscreenCategory.EMAIL] =
                    (data?.getInt(KEY_UNREAD_EMAIL, 0) ?: 0).coerceAtLeast(0)
                nextCounts[BB10LockscreenCategory.CHAT] =
                    (data?.getInt(KEY_UNREAD_MESSAGES, 0) ?: 0).coerceAtLeast(0)
                nextCounts[BB10LockscreenCategory.CALL] =
                    (data?.getInt(KEY_UNREAD_CALLS, 0) ?: 0).coerceAtLeast(0)

                val nextProv = ArrayList<HubProviderRecord>()
                if (data != null) {
                    val ids = data.getStringArrayList(KEY_LS_PROV_IDS)
                    val cats = data.getIntArray(KEY_LS_PROV_CATS)
                    val titles = data.getStringArrayList(KEY_LS_PROV_TITLES)
                    val bodies = data.getStringArrayList(KEY_LS_PROV_BODIES)
                    val times = data.getLongArray(KEY_LS_PROV_TIMES)
                    val sbnKeysRaw = data.getStringArrayList(KEY_LS_PROV_SBN_KEYS)
                    val appNames = data.getStringArrayList(KEY_LS_PROV_APP_NAMES)

                    if (ids != null &&
                        cats != null &&
                        titles != null &&
                        bodies != null &&
                        times != null
                    ) {
                        val n =
                            minOf(
                                ids.size,
                                cats.size,
                                titles.size,
                                bodies.size,
                                times.size,
                            )
                        for (i in 0 until n) {
                            val category = BB10LockscreenCategory.fromCode(cats[i]) ?: continue
                            val rawKeys = sbnKeysRaw?.getOrNull(i).orEmpty()
                            val parsedKeys =
                                if (rawKeys.isBlank()) {
                                    emptySet()
                                } else {
                                    rawKeys
                                        .split('\n')
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                        .toSet()
                                }
                            nextProv.add(
                                HubProviderRecord(
                                    id = ids[i],
                                    category = category,
                                    title = titles[i].orEmpty(),
                                    body = bodies[i].orEmpty(),
                                    appName = appNames?.getOrNull(i).orEmpty(),
                                    timestampMs = times[i],
                                    sbnKeys = parsedKeys,
                                ),
                            )
                        }
                    }
                }

                hubCounts = nextCounts
                hubProviderItems = nextProv
                scheduleRebuild()
                return true
            }
            else -> return false
        }
    }

    private fun clearHubDataAndRebuild() {
        if (hubCounts.isNotEmpty() || hubProviderItems.isNotEmpty()) {
            hubCounts = emptyMap()
            hubProviderItems = emptyList()
            scheduleRebuild()
        }
    }

    private fun scheduleRebuild() {
        if (Looper.myLooper() == mainHandler.looper) {
            if (!rebuildScheduled) {
                rebuildScheduled = true
                mainHandler.post(rebuildRunnable)
            }
        } else {
            mainHandler.post {
                if (!rebuildScheduled) {
                    rebuildScheduled = true
                    mainHandler.post(rebuildRunnable)
                }
            }
        }
    }

    private fun rebuildStateOnMain() {
        val currentUserId = currentActiveUserId()
        val dynamicallyUnlocked = dynamicPrivacyController.isDynamicallyUnlocked
        val inPublicMode =
            lockscreenUserManager.isLockscreenPublicMode(currentUserId) && !dynamicallyUnlocked

        if (!lockscreenUserManager.shouldShowLockscreenNotifications() ||
            (inPublicMode && !lockscreenUserManager.userAllowsNotificationsInPublic(currentUserId))
        ) {
            _state.value = BB10LockscreenNotifState(showNotifications = false)
            return
        }

        val hiddenText =
            context.getString(com.android.internal.R.string.notification_hidden_text)
        val allowPrivateCurrent =
            lockscreenUserManager.userAllowsPrivateNotificationsInPublic(currentUserId)

        val activeKnownSbnKeys = HashSet<String>()
        val liveByCategory =
            EnumMap<BB10LockscreenCategory, MutableList<LiveClassifiedEntry>>(
                BB10LockscreenCategory::class.java,
            )

        val allEntries =
            try {
                commonNotifCollection.allNotifs
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading CommonNotifCollection", e)
                emptyList()
            }

        for (entry in allEntries) {
            val sbn = entry.sbn ?: continue
            val notifUserId = sbn.user.identifier

            if (notifUserId != UserHandle.USER_ALL &&
                !lockscreenUserManager.isCurrentProfile(notifUserId)
            ) {
                continue
            }

            // Record every current-profile SBN key before visibility filtering so secondary Hub
            // fusion never resurfaces a VISIBILITY_SECRET or profile-hidden statusbar notification.
            activeKnownSbnKeys.add(sbn.key)

            val notif = sbn.notification ?: continue
            if (notif.visibility == Notification.VISIBILITY_SECRET ||
                entry.ranking.channel?.lockscreenVisibility == Notification.VISIBILITY_SECRET
            ) {
                continue
            }

            val isManagedProfile =
                notifUserId != UserHandle.USER_ALL && notifUserId != currentUserId
            val profileInPublicMode =
                inPublicMode ||
                    (isManagedProfile &&
                        lockscreenUserManager.isLockscreenPublicMode(notifUserId) &&
                        !dynamicallyUnlocked)
            if (isManagedProfile &&
                profileInPublicMode &&
                !lockscreenUserManager.userAllowsNotificationsInPublic(notifUserId)
            ) {
                continue
            }

            val classified =
                BB10NotificationClassifier.extractAndClassify(
                    sbn = sbn,
                    defaultSmsPackage = defaultSmsPackage,
                    defaultDialerPackage = defaultDialerPackage,
                ) ?: continue

            val appLabel = resolveAppLabel(classified.packageName, classified.userId)
            val allowPrivateProfile =
                if (isManagedProfile) {
                    lockscreenUserManager.userAllowsPrivateNotificationsInPublic(notifUserId)
                } else {
                    allowPrivateCurrent
                }

            val needsRedaction =
                profileInPublicMode &&
                    (!allowPrivateCurrent ||
                        !allowPrivateProfile ||
                        lockscreenUserManager.getRedactionType(entry) !=
                            NotificationLockscreenUserManager.REDACTION_TYPE_NONE)

            val displayTitle =
                if (needsRedaction) {
                    appLabel
                } else {
                    classified.rawTitle.ifBlank { appLabel }
                }
            val displayBody =
                if (needsRedaction) {
                    hiddenText
                } else {
                    classified.rawBody
                }

            val resolvedItemUserId =
                if (classified.userId == UserHandle.USER_ALL || classified.userId < 0) {
                    currentUserId
                } else {
                    classified.userId
                }

            val uiItem =
                BB10LockscreenNotifItem(
                    id = classified.sbnKey,
                    category = classified.category,
                    title = displayTitle,
                    body = displayBody,
                    timestampMs = classified.timestampMs,
                    contentIntent = notif.contentIntent,
                    packageName = classified.packageName,
                    userId = resolvedItemUserId,
                )
            liveByCategory
                .getOrPut(classified.category) { ArrayList() }
                .add(
                    LiveClassifiedEntry(
                        item = uiItem,
                        rawTitle = classified.rawTitle,
                        rawBody = classified.rawBody,
                        subText = classified.subText,
                    ),
                )
        }

        val itemsByCategory =
            EnumMap<BB10LockscreenCategory, MutableList<BB10LockscreenNotifItem>>(
                BB10LockscreenCategory::class.java,
            )
        for ((cat, list) in liveByCategory) {
            val dest = itemsByCategory.getOrPut(cat) { ArrayList(list.size) }
            for (entry in list) {
                dest.add(entry.item)
            }
        }

        val hubActive = hubBound && hubServiceMessenger != null
        if (hubActive && hubProviderItems.isNotEmpty()) {
            val redactHub = inPublicMode && !allowPrivateCurrent
            for (prov in hubProviderItems) {
                if (prov.sbnKeys.any { it in activeKnownSbnKeys }) {
                    continue
                }
                val livePeers = liveByCategory[prov.category]
                if (prov.sbnKeys.isEmpty() &&
                    !livePeers.isNullOrEmpty() &&
                    matchesAnyLivePeer(prov, livePeers)
                ) {
                    continue
                }

                val fallbackLabel =
                    prov.appName.ifBlank {
                        resolveCategoryDefaultAppLabel(prov.category, currentUserId)
                    }
                val displayTitle =
                    if (redactHub) {
                        fallbackLabel
                    } else {
                        prov.title.ifBlank { fallbackLabel }
                    }
                val displayBody =
                    if (redactHub) {
                        hiddenText
                    } else {
                        prov.body
                    }

                itemsByCategory
                    .getOrPut(prov.category) { ArrayList() }
                    .add(
                        BB10LockscreenNotifItem(
                            id = "hub:${prov.id}",
                            category = prov.category,
                            title = displayTitle,
                            body = displayBody,
                            timestampMs = prov.timestampMs,
                            contentIntent = null,
                            packageName = resolveCategoryLaunchPackage(prov.category),
                            userId = currentUserId,
                        ),
                    )
            }
        }

        val sortedItems =
            EnumMap<BB10LockscreenCategory, List<BB10LockscreenNotifItem>>(
                BB10LockscreenCategory::class.java,
            )
        val finalCounts =
            EnumMap<BB10LockscreenCategory, Int>(BB10LockscreenCategory::class.java)
        val sparks = EnumSet.noneOf(BB10LockscreenCategory::class.java)
        val allCurrentIds = HashSet<String>()

        for (cat in BB10LockscreenCategory.entries) {
            val list = itemsByCategory[cat]
            val sorted =
                if (list.isNullOrEmpty()) {
                    emptyList()
                } else {
                    list.sortedByDescending { it.timestampMs }
                }
            val count =
                if (hubActive) {
                    maxOf(sorted.size, hubCounts[cat] ?: 0)
                } else {
                    sorted.size
                }
            if (sorted.isNotEmpty()) {
                sortedItems[cat] = sorted
                for (item in sorted) {
                    allCurrentIds.add(item.id)
                }
            }
            if (count > 0) {
                finalCounts[cat] = count
                val thresholdMs = maxOf(lastHubSeenMs, clearedCategoryMs[cat] ?: 0L)
                val hasUnseenItem =
                    sorted.any { item ->
                        item.id !in seenItemIds && item.timestampMs > thresholdMs
                    }
                if (hasUnseenItem) {
                    sparks.add(cat)
                }
            } else {
                clearedCategoryMs.remove(cat)
            }
        }

        seenItemIds.retainAll(allCurrentIds)

        _state.value =
            BB10LockscreenNotifState(
                showNotifications = true,
                counts = finalCounts,
                itemsByCategory = sortedItems,
                sparkCategories = sparks,
            )
    }

    private fun resolveCategoryLaunchPackage(category: BB10LockscreenCategory): String {
        return when (category) {
            BB10LockscreenCategory.SMS ->
                defaultSmsPackage?.takeIf { it.isNotBlank() } ?: HUB_PACKAGE
            BB10LockscreenCategory.CALL ->
                defaultDialerPackage?.takeIf { it.isNotBlank() } ?: HUB_PACKAGE
            BB10LockscreenCategory.BELL,
            BB10LockscreenCategory.EMAIL,
            BB10LockscreenCategory.CHAT -> HUB_PACKAGE
        }
    }

    private fun matchesAnyLivePeer(
        prov: HubProviderRecord,
        livePeers: List<LiveClassifiedEntry>,
    ): Boolean {
        if (prov.category != BB10LockscreenCategory.SMS &&
            prov.category != BB10LockscreenCategory.CALL
        ) {
            return false
        }
        val provTitleNorm = normalizeSnippet(prov.title)
        val provBodyNorm = normalizeSnippet(prov.body)
        val provPhones = BB10NotificationClassifier.extractPhoneCandidates(prov.title, prov.body)

        for (peer in livePeers) {
            if (abs(prov.timestampMs - peer.item.timestampMs) > DEDUP_WINDOW_MS) continue
            val peerPhones =
                BB10NotificationClassifier.extractPhoneCandidates(
                    peer.rawTitle,
                    peer.rawBody,
                    peer.subText,
                )
            if (provPhones.isNotEmpty() && provPhones.any { it in peerPhones }) {
                return true
            }
            val peerTitleNorm = normalizeSnippet(peer.rawTitle)
            val peerBodyNorm = normalizeSnippet(peer.rawBody)
            if (provBodyNorm.length >= 4 &&
                peerBodyNorm.isNotEmpty() &&
                (peerBodyNorm.contains(provBodyNorm) || provBodyNorm.contains(peerBodyNorm))
            ) {
                return true
            }
            if (provTitleNorm.length >= 4 &&
                peerTitleNorm.length >= 4 &&
                (provTitleNorm.contains(peerTitleNorm) || peerTitleNorm.contains(provTitleNorm))
            ) {
                return true
            }
        }
        return false
    }

    private fun normalizeSnippet(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT).take(64)
    }

    private fun resolveCategoryDefaultAppLabel(
        category: BB10LockscreenCategory,
        userId: Int,
    ): String {
        val pkg =
            when (category) {
                BB10LockscreenCategory.SMS -> defaultSmsPackage
                BB10LockscreenCategory.CALL -> defaultDialerPackage
                else -> null
            }
        if (!pkg.isNullOrBlank()) {
            return resolveAppLabel(pkg, userId)
        }
        return context.packageManager.getApplicationLabel(context.applicationInfo).toString()
    }

    private fun resolveAppLabel(packageName: String, userId: Int): String {
        val resolvedUser =
            if (userId == UserHandle.USER_ALL || userId < 0) {
                currentActiveUserId()
            } else {
                userId
            }
        val cacheKey = "$packageName#$resolvedUser"
        appLabelCache.get(cacheKey)?.let { return it }

        val pm = context.packageManager
        val flags =
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        val label =
            try {
                val appInfo = pm.getApplicationInfoAsUser(packageName, flags, resolvedUser)
                pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { packageName }
            } catch (_: Exception) {
                try {
                    val appInfo = pm.getApplicationInfo(packageName, flags)
                    pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { packageName }
                } catch (_: Exception) {
                    packageName
                }
            }
        appLabelCache.put(cacheKey, label)
        return label
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "BB10LsNotifRepo"

        private const val HUB_PACKAGE = BB10Constants.BB10_LAUNCHER_PACKAGE
        private const val HUB_SERVICE_CLASS = "org.p26.bb10launcher.hub.HubPeekService"
        private const val ACTION_HUB_PEEK = "org.p26.bb10launcher.action.HUB_PEEK"

        private const val MSG_REGISTER_CLIENT = 1
        private const val MSG_UNREGISTER_CLIENT = 4
        private const val MSG_UNREAD_COUNTS = 102
        private const val MSG_FULL_HUB_VISIBLE = 103

        private const val KEY_UNREAD_EMAIL = "unread_email"
        private const val KEY_UNREAD_MESSAGES = "unread_messages"
        private const val KEY_UNREAD_CALLS = "unread_calls"

        private const val KEY_LS_PROV_IDS = "ls_prov_ids"
        private const val KEY_LS_PROV_CATS = "ls_prov_cats"
        private const val KEY_LS_PROV_TITLES = "ls_prov_titles"
        private const val KEY_LS_PROV_BODIES = "ls_prov_bodies"
        private const val KEY_LS_PROV_TIMES = "ls_prov_times"
        private const val KEY_LS_PROV_SBN_KEYS = "ls_prov_sbn_keys"
        private const val KEY_LS_PROV_APP_NAMES = "ls_prov_app_names"

        private const val HUB_REBIND_DELAY_MS = 2_000L
        private const val DEDUP_WINDOW_MS = 180_000L
    }
}
