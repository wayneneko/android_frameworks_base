/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.bb10

import android.app.role.OnRoleHoldersChangedListener
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import java.io.PrintWriter
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth in SystemUI for global BB10 UI Mode.
 *
 * Maintains bidirectional, loop-free synchronization between:
 * - {@code Settings.Secure} key {@code "bb10_ui_enabled"} (written by BB10Launcher & DeviceSettings)
 * - {@link RoleManager#ROLE_HOME} holder ({@code org.p26.bb10launcher} vs native launcher)
 */
@SysUISingleton
class BB10UiModeRepository
@Inject
constructor(
    @Application private val context: Context,
    private val userTracker: UserTracker,
    private val roleManager: RoleManager,
    @Main private val mainExecutor: Executor,
    @Main private val mainHandler: Handler,
    @Application private val applicationScope: CoroutineScope,
) : CoreStartable {

    /** Java- and Kotlin-friendly listener for BB10 UI Mode transitions. */
    fun interface Listener {
        fun onBB10UiModeChanged(enabled: Boolean)
    }

    private val _isBB10UiEnabled = MutableStateFlow(false)
    val isBB10UiEnabled: StateFlow<Boolean> = _isBB10UiEnabled.asStateFlow()

    val isEnabledNow: Boolean
        get() = _isBB10UiEnabled.value

    private val _hubCardLeftEdgeClaimed = MutableStateFlow(false)
    val hubCardLeftEdgeClaimed: StateFlow<Boolean> = _hubCardLeftEdgeClaimed.asStateFlow()

    /**
     * Lock-free snapshot read by `EdgeBackGestureHandler` on `@BackPanelUiThread`.
     * Automatically false whenever BB10 UI Mode is disabled.
     */
    val isHubCardLeftEdgeClaimed: Boolean
        get() = _isBB10UiEnabled.value && _hubCardLeftEdgeClaimed.value

    private val leftEdgeClaimGen = AtomicLong(0L)

    private val listeners = CopyOnWriteArraySet<Listener>()

    private var started = false
    private var activeRoleRequestTarget: String? = null
    private var activeRoleRequestUserId: Int = UserHandle.USER_NULL
    private var activeRoleRequestToken: Long = 0L
    private var queuedRoleTarget: String? = null
    private var queuedRoleUserHandle: UserHandle? = null

    private val clearInFlightTimeoutRunnable = Runnable {
        val timedOutTarget = activeRoleRequestTarget
        if (timedOutTarget != null) {
            Log.w(TAG, "Timed out waiting for ROLE_HOME callback for target=$timedOutTarget")
            activeRoleRequestToken++
            activeRoleRequestTarget = null
            activeRoleRequestUserId = UserHandle.USER_NULL
            drainQueuedOrReconcile(userTracker.userHandle)
        }
    }

    private val settingsObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                onSecureSettingChanged()
            }
        }

    private val roleHoldersChangedListener =
        OnRoleHoldersChangedListener { roleName, user ->
            onRoleHoldersChangedOnMain(roleName, user)
        }

    private val userTrackerCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                setHubCardLeftEdgeClaimed(false, "onUserChanged")
                resetRoleRequestQueue()
                reconcileForUser(UserHandle.of(newUser))
            }
        }

    init {
        instance = this
    }

    override fun start() {
        runOnMain {
            if (started) return@runOnMain
            started = true

            reconcileForUser(userTracker.userHandle)

            try {
                context.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(BB10Constants.SECURE_KEY_BB10_UI_ENABLED),
                    false,
                    settingsObserver,
                    UserHandle.USER_ALL,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register bb10_ui_enabled ContentObserver", e)
            }

            try {
                roleManager.addOnRoleHoldersChangedListenerAsUser(
                    mainExecutor,
                    roleHoldersChangedListener,
                    UserHandle.ALL,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register OnRoleHoldersChangedListener", e)
            }

            userTracker.addCallback(userTrackerCallback, mainExecutor)
        }
    }

    /**
     * Registers a listener notified on the main thread whenever BB10 UI Mode changes.
     * Does not invoke immediately on registration; read [isEnabledNow] for initial state.
     */
    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    /** Unregisters a previously registered [Listener]. */
    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Updates whether an active BB10 Hub-launched Card session currently claims the left screen
     * edge on `Display.DEFAULT_DISPLAY`.
     *
     * Thread-safe & race-free: clearing (`claimed = false`) takes effect immediately with zero
     * handler latency and invalidates any earlier queued `claimed = true` post; claiming
     * (`claimed = true`) marshals onto [mainHandler] and only activates if [isEnabledNow] is true.
     */
    @JvmOverloads
    fun setHubCardLeftEdgeClaimed(claimed: Boolean, reason: String = "ipc") {
        val gen = leftEdgeClaimGen.incrementAndGet()
        if (!claimed) {
            if (_hubCardLeftEdgeClaimed.value) {
                Log.d(TAG, "Clearing hubCardLeftEdgeClaimed (reason=$reason)")
            }
            _hubCardLeftEdgeClaimed.value = false
            return
        }
        runOnMain {
            if (leftEdgeClaimGen.get() != gen) {
                return@runOnMain
            }
            val effective = _isBB10UiEnabled.value
            if (_hubCardLeftEdgeClaimed.value != effective) {
                Log.d(TAG, "Updating hubCardLeftEdgeClaimed=$effective (reason=$reason)")
                _hubCardLeftEdgeClaimed.value = effective
            }
        }
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("BB10UiModeRepository:")
        pw.println("  started=$started")
        pw.println("  isBB10UiEnabled=${_isBB10UiEnabled.value}")
        pw.println("  isHubCardLeftEdgeClaimed=$isHubCardLeftEdgeClaimed")
        pw.println("  activeRoleRequestTarget=$activeRoleRequestTarget")
        pw.println("  queuedRoleTarget=$queuedRoleTarget")
        pw.println("  currentUserId=${userTracker.userId}")
        pw.println("  listenersCount=${listeners.size}")
    }

    private fun reconcileForUser(userHandle: UserHandle) {
        val userId = userHandle.identifier
        val holder = getCurrentHomeRoleHolder(userHandle)
        val currentSetting = readSecureSetting(userId)

        val effectiveEnabled =
            if (holder != null) {
                // Honor ROLE_HOME as initial authority on boot/user-switch so fresh users
                // or externally changed default home apps never remain out of sync.
                val roleEnabled = holder == BB10Constants.BB10_LAUNCHER_PACKAGE
                if (currentSetting == -1 || (currentSetting == 1) != roleEnabled) {
                    writeSecureSetting(userId, roleEnabled)
                }
                roleEnabled
            } else if (currentSetting != -1) {
                val wantEnabled =
                    currentSetting == 1 &&
                        isPackageInstalled(BB10Constants.BB10_LAUNCHER_PACKAGE, userId)
                if ((currentSetting == 1) != wantEnabled) {
                    writeSecureSetting(userId, wantEnabled)
                }
                wantEnabled
            } else {
                writeSecureSetting(userId, false)
                false
            }

        if (!effectiveEnabled) {
            setHubCardLeftEdgeClaimed(false, "reconcileDisabled")
        }
        updateEnabledState(effectiveEnabled)
    }

    private fun onSecureSettingChanged() {
        val userHandle = userTracker.userHandle
        val userId = userHandle.identifier
        val settingVal = readSecureSetting(userId)
        if (settingVal == -1) {
            return
        }

        val enabled = settingVal == 1
        if (enabled && !isPackageInstalled(BB10Constants.BB10_LAUNCHER_PACKAGE, userId)) {
            Log.w(
                TAG,
                "Cannot enable BB10 UI Mode: ${BB10Constants.BB10_LAUNCHER_PACKAGE} is not " +
                    "installed for user $userId",
            )
            updateEnabledState(false)
            writeSecureSettingIfNeeded(userId, false)
            return
        }

        updateEnabledState(enabled)

        val currentHolder = getCurrentHomeRoleHolder(userHandle)
        if (enabled) {
            if (
                currentHolder != BB10Constants.BB10_LAUNCHER_PACKAGE ||
                    activeRoleRequestTarget != null
            ) {
                enqueueHomeRoleChange(BB10Constants.BB10_LAUNCHER_PACKAGE, userHandle)
            }
        } else {
            val isBB10CurrentOrPending =
                currentHolder == BB10Constants.BB10_LAUNCHER_PACKAGE ||
                    activeRoleRequestTarget == BB10Constants.BB10_LAUNCHER_PACKAGE ||
                    queuedRoleTarget == BB10Constants.BB10_LAUNCHER_PACKAGE
            if (
                isBB10CurrentOrPending &&
                    isPackageInstalled(BB10Constants.NATIVE_LAUNCHER_PACKAGE, userId)
            ) {
                enqueueHomeRoleChange(BB10Constants.NATIVE_LAUNCHER_PACKAGE, userHandle)
            }
        }
    }

    private fun onRoleHoldersChangedOnMain(roleName: String, user: UserHandle) {
        if (roleName != RoleManager.ROLE_HOME) {
            return
        }
        if (user.identifier != userTracker.userId) {
            return
        }

        // Ignore ROLE_HOME broadcasts while a self-initiated serialized role change is in flight;
        // once the active request finishes, onHomeRoleRequestComplete drains any queued target or
        // reconciles once against live ROLE_HOME state, preventing rapid-toggle ping-pong loops.
        if (activeRoleRequestTarget != null) {
            return
        }

        val holder = getCurrentHomeRoleHolder(user) ?: return
        val shouldEnable = holder == BB10Constants.BB10_LAUNCHER_PACKAGE
        updateEnabledState(shouldEnable)
        writeSecureSettingIfNeeded(user.identifier, shouldEnable)
    }

    private fun enqueueHomeRoleChange(targetPackage: String, userHandle: UserHandle) {
        if (activeRoleRequestTarget != null) {
            if (
                activeRoleRequestTarget == targetPackage &&
                    activeRoleRequestUserId == userHandle.identifier
            ) {
                queuedRoleTarget = null
                queuedRoleUserHandle = null
                return
            }
            queuedRoleTarget = targetPackage
            queuedRoleUserHandle = userHandle
            return
        }
        dispatchHomeRoleChange(targetPackage, userHandle)
    }

    private fun dispatchHomeRoleChange(targetPackage: String, userHandle: UserHandle) {
        if (getCurrentHomeRoleHolder(userHandle) == targetPackage) {
            return
        }

        val token = ++activeRoleRequestToken
        activeRoleRequestTarget = targetPackage
        activeRoleRequestUserId = userHandle.identifier
        mainHandler.removeCallbacks(clearInFlightTimeoutRunnable)
        mainHandler.postDelayed(clearInFlightTimeoutRunnable, IN_FLIGHT_ROLE_TIMEOUT_MS)

        try {
            roleManager.addRoleHolderAsUser(
                RoleManager.ROLE_HOME,
                targetPackage,
                0,
                userHandle,
                mainExecutor,
            ) { success ->
                onHomeRoleRequestComplete(token, targetPackage, userHandle, success)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception requesting ROLE_HOME=$targetPackage", e)
            onHomeRoleRequestComplete(token, targetPackage, userHandle, success = false)
        }
    }

    private fun onHomeRoleRequestComplete(
        token: Long,
        targetPackage: String,
        userHandle: UserHandle,
        success: Boolean,
    ) {
        if (token != activeRoleRequestToken) {
            return
        }
        mainHandler.removeCallbacks(clearInFlightTimeoutRunnable)
        activeRoleRequestTarget = null
        activeRoleRequestUserId = UserHandle.USER_NULL

        if (!success) {
            Log.w(
                TAG,
                "addRoleHolderAsUser failed for target=$targetPackage user=${userHandle.identifier}",
            )
        }

        drainQueuedOrReconcile(userHandle)
    }

    private fun drainQueuedOrReconcile(userHandle: UserHandle) {
        val nextTarget = queuedRoleTarget
        val nextUser = queuedRoleUserHandle
        queuedRoleTarget = null
        queuedRoleUserHandle = null

        if (nextTarget != null && nextUser != null && nextUser.identifier == userTracker.userId) {
            if (getCurrentHomeRoleHolder(nextUser) != nextTarget) {
                dispatchHomeRoleChange(nextTarget, nextUser)
                return
            }
        }

        if (userHandle.identifier == userTracker.userId) {
            val actualHolder = getCurrentHomeRoleHolder(userHandle)
            if (actualHolder != null) {
                val actualEnabled = actualHolder == BB10Constants.BB10_LAUNCHER_PACKAGE
                updateEnabledState(actualEnabled)
                writeSecureSettingIfNeeded(userHandle.identifier, actualEnabled)
            }
        }
    }

    private fun resetRoleRequestQueue() {
        activeRoleRequestToken++
        activeRoleRequestTarget = null
        activeRoleRequestUserId = UserHandle.USER_NULL
        queuedRoleTarget = null
        queuedRoleUserHandle = null
        mainHandler.removeCallbacks(clearInFlightTimeoutRunnable)
    }

    private fun updateEnabledState(enabled: Boolean) {
        if (!enabled) {
            setHubCardLeftEdgeClaimed(false, "modeDisabled")
        }
        if (_isBB10UiEnabled.value == enabled) {
            return
        }
        _isBB10UiEnabled.value = enabled
        _globalBB10UiEnabled.value = enabled
        for (listener in listeners) {
            try {
                listener.onBB10UiModeChanged(enabled)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying BB10UiModeRepository listener", e)
            }
        }
    }

    private fun getCurrentHomeRoleHolder(userHandle: UserHandle): String? {
        return try {
            roleManager.getRoleHoldersAsUser(RoleManager.ROLE_HOME, userHandle).firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query ROLE_HOME for user ${userHandle.identifier}", e)
            null
        }
    }

    private fun readSecureSetting(userId: Int): Int {
        return try {
            Settings.Secure.getIntForUser(
                context.contentResolver,
                BB10Constants.SECURE_KEY_BB10_UI_ENABLED,
                -1,
                userId,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read bb10_ui_enabled for user $userId", e)
            -1
        }
    }

    private fun writeSecureSettingIfNeeded(userId: Int, enabled: Boolean) {
        val desired = if (enabled) 1 else 0
        if (readSecureSetting(userId) != desired) {
            writeSecureSetting(userId, enabled)
        }
    }

    private fun writeSecureSetting(userId: Int, enabled: Boolean) {
        try {
            Settings.Secure.putIntForUser(
                context.contentResolver,
                BB10Constants.SECURE_KEY_BB10_UI_ENABLED,
                if (enabled) 1 else 0,
                userId,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write bb10_ui_enabled=$enabled for user $userId", e)
        }
    }

    private fun isPackageInstalled(packageName: String, userId: Int): Boolean {
        val flags =
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        return try {
            context.packageManager.getApplicationInfoAsUser(packageName, flags, userId) != null
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check installation of $packageName for user $userId", e)
            false
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "BB10UiModeRepository"
        private const val IN_FLIGHT_ROLE_TIMEOUT_MS = 2_000L

        @Volatile
        private var instance: BB10UiModeRepository? = null

        private val _globalBB10UiEnabled = MutableStateFlow(false)

        /**
         * Process-wide live mirror of [isBB10UiEnabled] for components (such as per-display
         * status bar interactors with fixed test constructors) that need reactive BB10 UI mode
         * observation without expanding Dagger constructor signatures.
         */
        val globalBB10UiEnabled: StateFlow<Boolean> = _globalBB10UiEnabled.asStateFlow()

        /**
         * Last-resort static accessor for legacy views that cannot receive constructor injection.
         * Prefer Dagger {@code @Inject} whenever possible.
         */
        @JvmStatic
        fun getInstanceOrNull(): BB10UiModeRepository? = instance
    }
}
