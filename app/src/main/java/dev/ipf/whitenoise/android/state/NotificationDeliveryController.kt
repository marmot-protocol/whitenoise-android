package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.ForegroundStartTrigger
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NativePushRegistrationSyncScheduler
import dev.ipf.whitenoise.android.notifications.NotificationBatteryPolicy
import dev.ipf.whitenoise.android.notifications.NotificationBatteryPolicyRefresh
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenStorageException
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.advanceNativePushRegistrationSyncGenerationAndResetAttempts
import dev.ipf.whitenoise.android.notifications.notificationsAllowed
import dev.ipf.whitenoise.android.notifications.readNotificationBatteryPolicy
import dev.ipf.whitenoise.android.notifications.recordRotatedTokenAndPendingSync
import dev.ipf.whitenoise.android.notifications.resetNativePushRegistrationSyncAttempts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal const val FCM_REGISTRATION_BATCH_SIZE = 3

/**
 * Host surface the notification controller needs from [WhiteNoiseAppState]: account and runtime
 * identity for staleness checks, Marmot access, and user-facing failure presentation.
 */
internal interface NotificationDeliveryHost {
    val activeAccountRef: String?
    val marmotRuntime: AppMarmotRuntime?
    val runtimeGeneration: Int
    val accountSwitchHandoff: AccountSwitchLocalSnapshotHandoff
    val signOutInProgress: Boolean
    val wipeInProgress: Boolean
    val pushWakeServiceOwned: Boolean

    /** True until startup publishes its first account list, while an empty list is not yet authoritative. */
    val startupAccountListPending: Boolean

    /** Runs after each finished read of whether Android shows notifications, with what it found (#6381). */
    val onNotificationsRead: (LocalNotificationRead) -> Unit

    /** Settles initial default setup once an explicit delivery mode is confirmed (#6381). */
    fun onExplicitDeliveryModeCommitted() = Unit

    /** Signed-in signing accounts whose setup is eligible for native push registration. */
    fun nativePushAccountRefs(): List<String>

    suspend fun refreshAccounts()

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> withAccountLifetime(block: suspend () -> T): T

    fun present(
        @StringRes titleRes: Int,
    )

    fun present(
        @StringRes titleRes: Int,
        @StringRes detailRes: Int,
        copyable: Boolean,
    )

    fun presentTransient(
        @StringRes titleRes: Int,
    )

    fun presentFailure(
        @StringRes titleRes: Int,
        operationCode: String,
        throwable: Throwable,
    )
}

private const val DEFERRED_REGISTRATION_DRAIN_TIMEOUT_MS = 15_000L
private const val FCM_TOKEN_READ_TIMEOUT_MS = 30_000L

/**
 * Owns local notification settings, the notification delivery mode (rendering, foreground
 * connection, native push), native push registration sync and the native-push fallback runtime.
 *
 * Lock order is [notificationDeliveryModeMutex] before [nativePushSyncMutex]. Every async
 * continuation re-checks account, runtime and switch identity through [host] before committing.
 */
internal class NotificationDeliveryController(
    internal val appContext: Context,
    internal val marmotIoDispatcher: CoroutineDispatcher,
    internal val pushWakeStorageDispatcher: CoroutineDispatcher,
    internal val pushServerConfigProvider: () -> PushServerConfig?,
    internal val fcmTokenReaderOverride: (suspend () -> String?)?,
    internal val nativePushCapabilityResolver: (PushServerConfig?) -> NativePushCapability,
    internal val nativePushFallbackPlatform: NativePushFallbackPlatform,
    internal val pushTokenStore: PushTokenStore,
    internal val localNotificationPresenter: LocalNotificationPresenter,
    internal val notificationScope: CoroutineScope,
    internal val host: NotificationDeliveryHost,
) {
    internal val nativePushSyncMutex = Mutex()
    internal val pushTokenRotationSequence = AtomicLong()

    // The token of the latest onNewToken callback, published before its sequence increment so a token
    // read that sees the new sequence also sees which token caused it.
    internal val lastRotatedFcmToken = AtomicReference<String?>()

    // Native-push enables that can still roll back: a Push selection before its cutover commits, or a
    // per-account enable before it is confirmed. While any is open a sync leaves Firebase auto-init alone,
    // since turning it on starts an SDK token sync that no later off write cancels. Each sets it on commit.
    internal val uncommittedNativePushEnables = AtomicInteger()

    // Open device-wide delivery-mode changes, a reconciliation's handed-off cutover included. Each opens and
    // ends under the native sync lock. While any is open, a sync or per-account enable leaves Firebase auto-init
    // alone, since the change may still disable native push, and the last one to end drains the retry.
    internal val activeDeliveryModeTransactions = AtomicInteger()

    // Accounts whose worker timed out during the open delivery-mode changes. Every later call to that worker in
    // those changes would wait out the same timeout, so it fails at once instead until the last of them ends.
    // Guarded by its own monitor, which the last change also holds while it drops the count and clears it.
    internal val unresponsiveAccountWorkers: MutableSet<String> = mutableSetOf()

    // Held only while a delivery-mode change opens and while an on write checks it is still admitted and calls
    // the SDK setter, never across native work, so a newer choice still supersedes an older change at once.
    internal val fcmAutoInitAdmission = Any()

    // How long the last change's deferred registration retry may hold the native sync lock, such as on a stalled
    // Firebase token task, before it gives up and leaves its durable marker for the next sync.
    internal var deferredRegistrationDrainTimeoutMs = DEFERRED_REGISTRATION_DRAIN_TIMEOUT_MS

    // How long one Firebase token read may take. The SDK task has no cancel surface and can stay incomplete, and
    // a Push selection waits for it under the mode lock, so an unbounded read left the delivery choices disabled.
    internal var fcmTokenReadTimeoutMs = FCM_TOKEN_READ_TIMEOUT_MS

    // Whether the latest Firebase auto-init write failed. A failed write records the pending registration
    // sync, and no sync acknowledges it until a later write succeeds, so the next sync retries the write.
    internal val fcmAutoInitWriteFailed = AtomicBoolean()

    // Whether the latest failed Firebase auto-init write also failed to store its durable retry marker.
    internal val fcmAutoInitRetryUnstored = AtomicBoolean()
    internal val nativePushFallback = NativePushFallbackCoordinator(nativePushFallbackPlatform)
    internal val notificationDeliveryModeMutex = Mutex()
    internal val notificationDeliveryModeIntent = StalenessGuard()

    // Per-account (platform, token, server-pubkey, relay-hint) fingerprint
    // of the most recent successful `upsertPushRegistration`. Skip redundant
    // FFI calls when nothing has changed across foreground/token-rotation/
    // account-bind events. Keyed per account so multi-account devices keep a
    // working registration on every enabled account, not just the active
    // one. An entry is removed when the corresponding account disables
    // native push, signs out, or hits a sync failure that may indicate the
    // registration is stale.
    internal val perAccountSyncedFingerprints = mutableMapOf<String, PushFingerprint>()

    var localNotificationSettings by mutableStateOf<NotificationSettingsFfi?>(null)
        internal set

    var localNotificationPermissionGranted by mutableStateOf(localNotificationPresenter.canPostNotifications())
        private set

    private val notificationAvailability = LocalNotificationAvailability(localNotificationPermissionGranted)

    /** Local can run: the permission is granted and the last read did not find the app's switch off (#6381). */
    internal val localNotificationsShown
        get() = localNotificationPermissionGranted && !notificationAvailability.switchedOff

    var backgroundConnectionEnabled by mutableStateOf(BackgroundConnectionPreferences.isEnabled(appContext))
        internal set

    /** Set while the kept connection's service could not start and waits for its next try (#6352). */
    internal var connectionStalled by mutableStateOf(false)

    /** True while the user's Keep Connected choice is on but nothing is running for it. */
    val backgroundConnectionStalled: Boolean
        get() = backgroundConnectionEnabled && connectionStalled

    var notificationDeliveryModeBusy by mutableStateOf(false)
        internal set

    var notificationBatteryPolicy by mutableStateOf(NotificationBatteryPolicy.Unknown)
        internal set

    internal val nativePushCapabilityCache = NativePushCapabilityCache()

    internal var scheduleNativePushRegistrationSync: () -> Boolean = {
        NativePushRegistrationSyncScheduler.schedule(appContext)
    }

    internal val activeAccountRef get() = host.activeAccountRef
    internal val marmotRuntime get() = host.marmotRuntime
    internal val runtimeGeneration get() = host.runtimeGeneration
    internal val accountSwitchHandoff get() = host.accountSwitchHandoff
    private val signOutInProgress get() = host.signOutInProgress
    private val wipeInProgress get() = host.wipeInProgress

    suspend fun setLocalNotificationsEnabled(enabled: Boolean): Boolean {
        val account = activeAccountRef ?: return false
        if (!enabled) nativePushFallback.invalidateAll()
        refreshLocalNotificationPermission()
        if (enabled && !localNotificationPermissionGranted) {
            host.present(R.string.toast_notification_permission_needed)
            return false
        }
        return runCatching {
            val settings = host.marmotIo { setLocalNotificationsEnabled(account, enabled) }
            localNotificationSettings = settings
            if (!enabled) {
                updateBackgroundConnectionPreference(false)
                NotificationStreamForegroundService.stop(appContext)
            }
            appStateDebug {
                "local notifications account=${account.take(8)} enabled=${settings.localNotificationsEnabled} permission=$localNotificationPermissionGranted"
            }
            host.presentTransient(
                if (enabled) {
                    R.string.toast_local_notifications_enabled
                } else {
                    R.string.toast_local_notifications_disabled
                },
            )
            true
        }.getOrElse {
            rethrowIfCancellation(it)
            host.presentFailure(R.string.toast_couldnt_update_notifications, "NOTIFICATION_SETTINGS_UPDATE", it)
            false
        }
    }

    /** Projects the single delivery choice from the existing native and global runtime truths. */
    internal fun notificationDeliveryMode(): NotificationDeliveryMode =
        notificationDeliveryMode(
            settings = localNotificationSettings,
            persistentConnectionEnabled = backgroundConnectionEnabled,
            nativePushCapability = observedNativePushCapability(),
        )

    /** Refreshes Android's live battery policy only on an explicit lifecycle or UI edge. */
    internal val batteryPolicyRefresh =
        NotificationBatteryPolicyRefresh(
            scope = notificationScope,
            readDispatcher = Dispatchers.IO,
            read = { readNotificationBatteryPolicy(appContext) },
            publish = { notificationBatteryPolicy = it },
        )

    fun refreshNotificationBatteryPolicy() = batteryPolicyRefresh.refreshNow()

    /** App resume needs no synchronous answer: warms battery policy and cold push capability off-main. */
    fun refreshNotificationBatteryPolicyInBackground() = refreshBatteryAndWarmPushCapability()

    /**
     * Applies one latest-wins delivery choice. Replacement delivery is confirmed before the prior
     * path is disabled, and the existing native/global settings remain the only durable truth.
     */
    internal suspend fun setNotificationDeliveryMode(mode: NotificationDeliveryMode): Boolean = applyMode(mode, true)

    /**
     * Repairs legacy dual-on and capability-loss states without changing rendering preferences.
     * When Push works again it replaces an automatic fallback, never a connection the user chose (#6352).
     */
    internal suspend fun reconcileNotificationDeliveryMode(): Boolean {
        withContext(pushWakeStorageDispatcher) {
            observePushState { pushTokenStore.resetNativePushRegistrationSyncAttempts() }
        }
        refreshLocalNotificationPermission()
        val settings = localNotificationSettings
        if (!localNotificationsShown) return pauseNotificationDeliveryReconciliation()
        return if (settings == null) {
            syncNativePushRegistrationIfEnabled()
        } else {
            val wantsPush = if (backgroundConnectionEnabled) connectionReplacesPush else settings.nativePushEnabled
            val pushAvailable = nativePushCapability().isAvailable
            val desired =
                if (wantsPush && pushAvailable) {
                    NotificationDeliveryMode.Fcm
                } else {
                    NotificationDeliveryMode.Local
                }
            applyMode(desired, enableRendering = false, pushAvailable = pushAvailable)
        }
    }

    /** Reconciles the captured owner without changing its rendering preference or blocking activation. */
    @Suppress("ReturnCount") // Permission and owner-invalidated paths terminate before transport reconciliation.
    internal suspend fun reconcileNotificationDeliveryModeAfterActivation(
        includeBackgroundAccountModes: Boolean,
    ): Boolean {
        refreshLocalNotificationPermission()
        val settings = localNotificationSettings
        if (!localNotificationsShown) return pauseNotificationDeliveryReconciliation()
        if (settings == null) return syncNativePushRegistrationIfEnabled()
        val intentGeneration = beginDeliveryModeTransaction()
        var handedOff = false
        return try {
            notificationDeliveryModeMutex.withLock {
                if (!notificationDeliveryModeIntent.isCurrent(intentGeneration)) return@withLock false
                val owner = captureNotificationDeliveryModeOwner(intentGeneration) ?: return@withLock false
                val plan = notificationDeliveryActivationPlan(owner, includeBackgroundAccountModes)
                if (!ownsNotificationDeliveryMode(owner)) return@withLock false
                if (plan == null) return@withLock false
                if (!plan.requiresDeviceWideReconciliation) return@withLock true
                launchNotificationDeliveryModeReconciliation(
                    owner = owner,
                    mode = plan.mode,
                    applyDeviceWideMode = true,
                    pushAvailable = plan.pushAvailable,
                )
                handedOff = true
                true
            }
        } finally {
            if (!handedOff) {
                try {
                    finishNotificationDeliveryModeTransaction(intentGeneration)
                } finally {
                    endDeliveryModeTransaction()
                }
            }
        }
    }

    suspend fun setBackgroundConnectionEnabled(enabled: Boolean): Boolean {
        val account =
            activeAccountRef ?: run {
                host.present(R.string.toast_no_active_account)
                return false
            }
        refreshLocalNotificationPermission()
        if (enabled && !modeCanRun(NotificationDeliveryMode.Local, explicit = true)) {
            host.present(R.string.toast_notification_permission_needed)
            return false
        }
        if (enabled && localNotificationSettings?.localNotificationsEnabled != true) {
            val settings =
                runCatching {
                    host.marmotIo { setLocalNotificationsEnabled(account, true) }
                }.getOrElse {
                    rethrowIfCancellation(it)
                    host.presentFailure(R.string.toast_couldnt_enable_notifications, "NOTIFICATION_ENABLE", it)
                    return false
                }
            localNotificationSettings = settings
        }

        updateBackgroundConnectionPreference(enabled)
        val serviceUpdated =
            if (enabled) {
                startBackgroundConnectionService()
            } else {
                NotificationStreamForegroundService.stop(appContext)
            }
        if (enabled && !serviceUpdated) {
            updateBackgroundConnectionPreference(false)
            host.present(
                R.string.toast_couldnt_keep_connected,
                R.string.toast_android_blocked_foreground_service,
                copyable = true,
            )
            return false
        }
        host.presentTransient(
            if (enabled) {
                R.string.toast_background_connection_enabled
            } else {
                R.string.toast_background_connection_disabled
            },
        )
        return true
    }

    /**
     * Android refused the foreground service after `start()` had already returned true, so the
     * synchronous path could not see it (#164). The user's choice stays on: the next app return, reboot
     * or update starts the service again (#6352). Settings show that it is not running meanwhile.
     * Main-thread only (invoked from `onStartCommand`).
     */
    fun onBackgroundConnectionStartRejected() {
        assertMainThread { "onBackgroundConnectionStartRejected" }
        if (!backgroundConnectionEnabled) return
        connectionStalled = true
        host.present(
            R.string.toast_couldnt_keep_connected,
            R.string.toast_android_blocked_foreground_service,
            copyable = true,
        )
    }

    /** Returns the first unmet native-push prerequisite without reaching later SDKs. */
    @Suppress("MaxLineLength")
    internal fun nativePushCapability(config: PushServerConfig? = pushServerConfigProvider()): NativePushCapability =
        nativePushCapabilityResolver(config).also { nativePushCapabilityCache.capability = it }

    /** Atomically persists a rotated token and pending sync flag while advancing rotation order (#5384). */
    internal fun recordRotatedTokenAndPendingSync(token: String): Boolean {
        lastRotatedFcmToken.set(token)
        val rotation = pushTokenRotationSequence.incrementAndGet()
        return pushTokenStore.recordRotatedTokenAndPendingSync(token) {
            pushTokenRotationSequence.get() == rotation
        }
    }

    /**
     * Persist the FCM token and trigger a re-sync against the runtime. Called
     * by [dev.ipf.whitenoise.android.notifications.MarmotFirebaseMessagingService] on
     * every Firebase token rotation. The sync coroutine no-ops if any
     * precondition is missing, so the call is safe at any point in the app
     * lifecycle. Returns the re-sync job, or null if no rotation was queued.
     */
    fun onPushTokenRotated(token: String): Job? {
        if (token.isBlank()) return null
        lastRotatedFcmToken.set(token)
        val rotation = pushTokenRotationSequence.incrementAndGet()
        val ownerIsCurrent = capturePushTokenRotationOwner(rotation)
        val retained = retainRotatedToken(token, rotation)
        return if (retained) {
            notificationScope.launch {
                val recorded =
                    withContext(pushWakeStorageDispatcher) {
                        observePushState {
                            pushTokenStore.recordPendingNativePushRegistrationSync()
                            pushTokenStore.advanceNativePushRegistrationSyncGenerationAndResetAttempts()
                            true
                        }
                    }
                if (recorded != true) return@launch
                notificationDeliveryModeMutex.withLock {
                    if (!notificationDeliveryModeBusy) {
                        if (ownerIsCurrent()) syncNativePushRegistration(token, ownerIsCurrent)
                    }
                }
                scheduleDeferredNativePushSyncIfNeeded()
            }
        } else {
            null
        }
    }

    /** Captures runtime, account, and switch ownership for one rotated FCM token callback. */
    private fun capturePushTokenRotationOwner(rotation: Long): () -> Boolean {
        val runtime = marmotRuntime
        val generation = runtimeGeneration
        val account = activeAccountRef
        val accountSwitch = accountSwitchHandoff.capture()
        return {
            pushTokenRotationSequence.get() == rotation &&
                marmotRuntime === runtime &&
                runtimeGeneration == generation &&
                activeAccountRef == account &&
                accountSwitchHandoff.isCurrent(accountSwitch) &&
                !signOutInProgress &&
                !wipeInProgress
        }
    }

    /** Retains [token] in [pushTokenStore] only while [rotation] remains the latest rotation. */
    private fun retainRotatedToken(
        token: String,
        rotation: Long,
    ): Boolean =
        try {
            pushTokenStore.setTokenIfCurrent(token) { pushTokenRotationSequence.get() == rotation }
        } catch (_: PushTokenStorageException) {
            android.util.Log.w("PushTokenStorage", "token_rotation_deferred")
            false
        }

    /** Schedules durable WorkManager recovery when a warm sync or deferred drain left the marker pending. */
    internal suspend fun scheduleDeferredNativePushSyncIfNeeded() {
        if (!canScheduleDeferredNativePushSync()) return
        val pending =
            withContext(pushWakeStorageDispatcher) {
                observePushState { pushTokenStore.nativePushRegistrationSyncPending() } == true
            }
        if (!pending || !canScheduleDeferredNativePushSync()) return
        withContext(pushWakeStorageDispatcher) {
            scheduleNativePushRegistrationSync()
        }
    }

    /** True only when no delivery-mode transaction or account teardown currently owns push state. */
    private fun canScheduleDeferredNativePushSync(): Boolean =
        !notificationDeliveryModeBusy &&
            activeDeliveryModeTransactions.get() == 0 &&
            !(signOutInProgress || wipeInProgress)

    /**
     * Push the current FCM token to the runtime for every signed-in account
     * that requires native delivery, including background accounts so their
     * pushes can wake the device while another account is active.
     * Idempotent per account: a successful sync caches the
     * (token, server, relay) fingerprint and skips on the next call until
     * something changes. Returns true only when every account that currently
     * requires native push is registered (or does not require registration).
     */
    suspend fun syncNativePushRegistrationIfEnabled(): Boolean = syncNativePushRegistration()

    /** Accepts only the exact service generation that reached a successful supervised runtime boundary. */
    internal fun onNativePushFallbackRuntimeStarted(generation: Long): Job? {
        assertMainThread { "onNativePushFallbackRuntimeStarted" }
        refreshLocalNotificationPermission()
        val owner =
            nativePushFallback.acknowledge(generation) { candidate ->
                localNotificationsShown && ownsNativePushFallback(candidate)
            } ?: return null
        return notificationScope.launch {
            if (ownsNativePushFallback(owner) && !notificationDeliveryModeBusy) {
                syncNativePushRegistrationIfEnabled()
            }
        }
    }

    /** Drops a rejected, exhausted, recovery-fenced, or destroyed service generation. */
    internal fun onNativePushFallbackRuntimeUnavailable(generation: Long) {
        assertMainThread { "onNativePushFallbackRuntimeUnavailable" }
        nativePushFallback.invalidate(generation)
    }

    /**
     * Enable or disable real push on the active account. When enabling, also
     * triggers the registration sync; when disabling, clears the runtime
     * registration so the MIP-05 server stops trying to deliver to a token
     * the device no longer wants.
     */
    suspend fun setNativePushEnabled(enabled: Boolean): Boolean {
        val requested = activeAccountRef ?: return false
        val runtime = marmotRuntime
        val epoch = runtimeGeneration
        val intent = notificationDeliveryModeIntent.capture()
        return host.withAccountLifetime {
            notificationDeliveryModeMutex.withLock {
                val ownerCurrent =
                    activeAccountRef == requested && marmotRuntime === runtime && runtimeGeneration == epoch
                if (!ownerCurrent ||
                    !notificationDeliveryModeIntent.isCurrent(intent)
                ) {
                    return@withLock false
                }
                setNativePushEnabledSettlingAutoInit(requested, enabled)
            }
        }
    }

    /** Keeps permission checks current while reading the app-level notification switch off the UI thread. */
    fun refreshLocalNotificationPermission() {
        notificationScope.launch(start = CoroutineStart.UNDISPATCHED) { readLocalNotifications() }
    }

    /** Takes the permission at once, then returns after the switch read, recorded unless a newer one began (#6381). */
    internal suspend fun readLocalNotifications() {
        val granted = localNotificationPresenter.canPostNotifications()
        val read = notificationAvailability.begin()
        localNotificationPermissionGranted = granted
        val allowed = granted && withContext(Dispatchers.IO) { notificationsAllowed(appContext) }
        notificationAvailability.record(read, granted, allowed)?.let(host.onNotificationsRead)
    }

    /** Stores the setting. A changed one is the person's own choice, so it ends the memory of replaced Push. */
    private fun updateBackgroundConnectionPreference(enabled: Boolean) {
        if (!enabled) nativePushFallback.invalidateAll()
        if (backgroundConnectionEnabled != enabled) forgetReplacedPush()
        backgroundConnectionEnabled = enabled
        BackgroundConnectionPreferences.setEnabled(appContext, enabled)
        appStateDebug { "background connection enabled=$enabled" }
    }

    /** App return reuses an already published connection instead of re-entering onStartCommand (#3780). */
    internal fun resumeBackgroundConnectionService(): Boolean {
        val resumed = NotificationStreamForegroundService.resume(appContext)
        appStateDebug { "background connection service resume=$resumed" }
        return resumed
    }

    internal fun startBackgroundConnectionService(): Boolean {
        val started =
            NotificationStreamForegroundService.start(
                appContext,
                ForegroundStartTrigger.UserToggle,
            )
        appStateDebug { "background connection service start=$started" }
        return started
    }
}
