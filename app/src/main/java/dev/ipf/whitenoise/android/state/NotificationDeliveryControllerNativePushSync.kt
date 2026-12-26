@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import dev.ipf.marmotkit.PushPlatformFfi
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenStorageException
import dev.ipf.whitenoise.android.notifications.clearPendingFcmTokenDelete
import dev.ipf.whitenoise.android.notifications.notificationsAllowed
import dev.ipf.whitenoise.android.notifications.pendingFcmTokenDelete
import dev.ipf.whitenoise.android.notifications.syncOutcomeBeforeRegistration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** True only when this already-initialized app state can immediately run native push registration sync. */
internal fun WhiteNoiseAppState.canSyncNativePushImmediately(): Boolean =
    notificationDelivery.marmotRuntime != null && !notificationDelivery.host.startupAccountListPending

/** A callback token is ephemeral authority for this rotation only, never a persisted-cache fallback. */
internal suspend fun NotificationDeliveryController.syncNativePushRegistration(
    freshCallbackToken: String? = null,
    callbackOwnerIsCurrent: () -> Boolean = { true },
): Boolean =
    try {
        nativePushSyncMutex.withLock {
            settlingFcmAutoInitOnCancel {
                syncNativePushRegistrationIfEnabledLocked(freshCallbackToken, callbackOwnerIsCurrent)
            }
        }
    } catch (_: PushTokenStorageException) {
        android.util.Log.w("PushTokenStorage", "registration_deferred")
        false
    }

/**
 * Whether Android shows the app's notifications: the permission, and the app's notification switch in system settings,
 * which below Android 13 is the only refusal. Delivery reconciliation pauses while it is false (#6381).
 */
internal suspend fun NotificationDeliveryController.notificationsShown(): Boolean =
    localNotificationPermissionGranted && withContext(Dispatchers.IO) { notificationsAllowed(appContext) }

/**
 * Answers for delivery reconciliation once it has read [notificationsShown]: the paused result while Android does not
 * show the app's notifications, false when an account switch began during that read, and null when reconciliation may
 * go on. The caller reads account settings only after this, so a switch cannot apply one account's settings to another.
 */
internal suspend fun NotificationDeliveryController.pauseOrDropStaleReconciliation(): Boolean? {
    val accountSwitch = accountSwitchHandoff.capture()
    if (!notificationsShown()) return pauseNotificationDeliveryReconciliation()
    return if (accountSwitchHandoff.isCurrent(accountSwitch)) null else false
}

/**
 * Retains required sign-out cleanup while refused notifications pause registration and fallback mutation. A running
 * Keep connected stops, since it may not run without notifications, but the choice stays so it returns with them
 * (#6381). Only delivery reconciliation reaches this, which a background service start skips, so a push wake cannot
 * stop itself.
 */
internal suspend fun NotificationDeliveryController.pauseNotificationDeliveryReconciliation(): Boolean {
    nativePushFallback.invalidateAll()
    if (backgroundConnectionEnabled) nativePushFallbackPlatform.stopBackgroundConnection()
    return nativePushSyncMutex.withLock {
        settlingFcmAutoInitOnCancel {
            drainPendingPushClears()
            drainPendingPushDisables()
            disableFcmAutoInitWithoutLoadedNativeDemand()
            false
        }
    }
}

internal suspend fun NotificationDeliveryController.hasConfirmedNativePushRegistration(account: String): Boolean =
    nativePushSyncMutex.withLock { perAccountSyncedFingerprints.containsKey(account) }

/** True when all signed-in accounts match [token] and the active push server config in this process. */
internal suspend fun NotificationDeliveryController.isAlreadySyncedForCurrentToken(token: String): Boolean =
    nativePushSyncMutex.withLock {
        if (!localNotificationPermissionGranted || fcmAutoInitWriteFailed.get()) return@withLock false
        val accountRefs = host.nativePushAccountRefs()
        if (accountRefs.isEmpty()) return@withLock false
        val config = pushServerConfigProvider() ?: return@withLock false
        if (!nativePushCapability(config).isAvailable) return@withLock false
        val expected = fcmPushFingerprint(token, config)
        accountRefs.all { account -> perAccountSyncedFingerprints[account] == expected }
    }

/** Replays pending cleanup before registration and gates token acquisition on capability. */
@Suppress("ReturnCount")
private suspend fun NotificationDeliveryController.syncNativePushRegistrationIfEnabledLocked(
    freshCallbackToken: String? = null,
    callbackOwnerIsCurrent: () -> Boolean = { true },
): Boolean {
    val rotation = pushTokenRotationSequence.get()
    val operationIsCurrent = { pushTokenRotationSequence.get() == rotation && callbackOwnerIsCurrent() }

    // Drain before resolving the push-server config so a clear that
    // failed earlier still retries even if the config is later blanked
    // or GMS is uninstalled — otherwise a stale server-side registration
    // would keep wrapping wake events for a device that can no longer
    // receive them. Only the upsert path is gated on config + GMS.
    drainPendingPushClears()
    drainPendingPushDisables()
    refreshLocalNotificationPermission()
    if (!localNotificationPermissionGranted) {
        nativePushFallback.invalidateAll()
        disableFcmAutoInitWithoutLoadedNativeDemand()
        return false
    }
    var accountRefs = host.nativePushAccountRefs()
    if (accountRefs.isEmpty()) {
        // Only clear the durable #755 retry flag when the account list is
        // authoritative. setAppInForeground() can trigger this before
        // bootstrap/refreshAccounts() has loaded accounts, and clearing then
        // would strand a signed-in device on a stale push token. Refreshing
        // while startup is still reading the list would also supersede that
        // read, so startup would see no accounts and open onboarding for a
        // signed-in profile. A foreground startup reconciles delivery after activation.
        if (marmotRuntime == null || host.startupAccountListPending) return false
        host.refreshAccounts()
        accountRefs = host.nativePushAccountRefs()
        if (accountRefs.isEmpty()) return completeSyncWithoutNativePush(accountRefs, operationIsCurrent)
    }
    val config = pushServerConfigProvider()
    val capability = nativePushCapability(config)
    if (!capability.isAvailable) {
        var reconciled = false
        try {
            reconciled = reconcileUnavailableNativePushFallback(capability, accountRefs)
            return reconciled
        } finally {
            // A cancelled fallback may already have committed a native disable, so this always runs.
            withContext(NonCancellable) { settleUnavailableNativePushSync(accountRefs, reconciled) }
        }
    }
    config ?: return false
    if (!withContext(pushWakeStorageDispatcher) { pushTokenStore.registrationAllowed() }) return false
    if (!operationIsCurrent()) return false
    return syncNativePushRegistrationForAccountsLocked(accountRefs, config, freshCallbackToken, operationIsCurrent)
}

/**
 * The caller holds the sync mutex through every account and the atomic pending-marker acknowledgement.
 * Every account is tried even when an earlier one fails, and the marker is kept until all are done (#6353).
 * No token is read unless at least one account still needs native delivery (#4081).
 */
@Suppress("ReturnCount")
private suspend fun NotificationDeliveryController.syncNativePushRegistrationForAccountsLocked(
    accountRefs: List<String>,
    config: PushServerConfig,
    freshCallbackToken: String?,
    operationIsCurrent: () -> Boolean,
): Boolean {
    when (nativePushDemand(accountRefs)) {
        NativePushDemand.Unknown -> return false
        NativePushDemand.None -> return completeSyncWithoutNativePush(accountRefs, operationIsCurrent)
        NativePushDemand.Required -> Unit
    }
    if (!drainPendingFcmTokenDelete(fence = null, ownerIsCurrent = operationIsCurrent)) {
        recordPendingRegistrationSync()
        return false
    }
    // An enable that can still roll back, or any active delivery-mode transaction (including a Local cutover
    // superseding a Push selection), settles auto-init itself. While one is open, read after demand so it
    // covers any flag that demand saw, this sync leaves auto-init alone and records the pending marker without
    // acknowledging it, so the next sync settles auto-init even if that change fails before touching it.
    // Without a stored marker it still registers every account, so a committed Push account keeps its token
    // current, but it does not report success, so an open enable cannot confirm on it.
    val autoInitDeferred = deferOrEnableFcmAutoInitForSync(operationIsCurrent)
    val retryStored = !autoInitDeferred || recordPendingRegistrationSync()
    val token =
        tokenForNativePushSync(freshCallbackToken, operationIsCurrent)
            ?: return false
    val tokenIsCurrent: suspend () -> Boolean = {
        operationIsCurrent() &&
            (
                freshCallbackToken == null ||
                    withContext(pushWakeStorageDispatcher) { pushTokenStore.lastToken() == token }
            ) &&
            operationIsCurrent()
    }
    if (!tokenIsCurrent()) return false
    val unregistered = accountRefs.filterNot { account -> syncPushForAccount(account, config, token, tokenIsCurrent) }
    return unregistered.isEmpty() &&
        tokenIsCurrent() &&
        acknowledgeRegistrationSyncUnlessUnsettled(token, autoInitDeferred, operationIsCurrent) &&
        retryStored
}

/**
 * Acknowledges the pending registration sync once this sync registered every account, unless auto-init is
 * still unsettled: deferred to an open enable/transaction, or its last write failed. A failed auto-init write
 * keeps the pending marker and reports success only when that retry marker was stored.
 */
private suspend fun NotificationDeliveryController.acknowledgeRegistrationSyncUnlessUnsettled(
    token: String,
    autoInitDeferred: Boolean,
    operationIsCurrent: () -> Boolean,
): Boolean =
    when {
        autoInitDeferred -> true
        fcmAutoInitWriteFailed.get() -> !fcmAutoInitRetryUnstored.get()
        else ->
            withContext(pushWakeStorageDispatcher) {
                pushTokenStore.completeRegistrationSyncIfCurrent(token, operationIsCurrent)
            }
    }

/**
 * Whether any captured account still needs an FCM token, as far as its settings could be read. Firebase
 * auto-init follows this demand (#4081): the manifest keeps it off, a sync for accounts already on Push
 * turns it on before its token read, and a change that leaves no account on native push turns it off.
 */
internal enum class NativePushDemand {
    Required,
    None,
    Unknown,
}

/** Only this invocation's fresh callback can replace a failed SDK acquisition after delete admission passes. */
@Suppress("ReturnCount")
private suspend fun NotificationDeliveryController.tokenForNativePushSync(
    freshCallbackToken: String?,
    operationIsCurrent: () -> Boolean,
): String? {
    if (!nativePushCapability().isAvailable) return null
    if (!operationIsCurrent()) return null
    if (!drainPendingFcmTokenDelete(fence = null, ownerIsCurrent = operationIsCurrent)) return null
    return fetchFcmTokenOrNull(freshCallbackToken, operationIsCurrent, skipDeleteDrain = true)
        ?: freshCallbackToken?.takeIf {
            operationIsCurrent() &&
                withContext(pushWakeStorageDispatcher) {
                    !pushTokenStore.pendingFcmTokenDelete() && pushTokenStore.lastToken() == it
                }
        }
}

/**
 * Registers [token] for [account] when its native push is enabled, caching the fingerprint only after a
 * settings re-read confirms it, and rolling back when a concurrent disable won. Returns whether the
 * account needs no retry.
 */
private suspend fun NotificationDeliveryController.syncPushForAccount(
    account: String,
    config: PushServerConfig,
    token: String,
    tokenIsCurrent: suspend () -> Boolean = { true },
): Boolean {
    val settings =
        runCatchingCancellable { host.marmotIo { notificationSettings(account) } }.getOrNull()
            ?: return false
    if (account == activeAccountRef) localNotificationSettings = settings
    withContext(pushWakeStorageDispatcher) {
        pushTokenStore.syncOutcomeBeforeRegistration(account, settings.nativePushEnabled)
    }?.let { return it }
    val fingerprint = fcmPushFingerprint(token, config)
    if (perAccountSyncedFingerprints[account] == fingerprint) return true
    return runCatching {
        val syncResult =
            host.marmotIo {
                if (!pushTokenStore.registrationAllowed() || !tokenIsCurrent()) throw PushTokenStorageException()
                upsertPushRegistrationV2(
                    accountRef = account,
                    platform = PushPlatformFfi.FCM,
                    rawToken = token,
                    serverPubkeyHex = config.serverPubkeyHex,
                    serverKemPk = config.serverKemPublicKeyBytes(),
                    relayHint = config.relayHint,
                )
            }
        logPushRegistrationShareOutcome("upsert", account, syncResult.share)
        // Re-read settings: a concurrent `setNativePushEnabled(false)` or
        // sign-out could have flipped the flag (and cleared the cache)
        // while upsertPushRegistrationV2 was suspended. If push is no
        // longer enabled, do NOT write the fingerprint back — otherwise
        // the cache restores a stale entry and the next enable
        // short-circuits without re-registering. Roll back instead.
        val settingsAfter = runCatchingCancellable { host.marmotIo { notificationSettings(account) } }.getOrNull()
        when {
            // Re-read failed: that's a transient error, not a disable —
            // the upsert itself succeeded, so keep the registration. Skip
            // the fingerprint write so the next sync re-verifies instead
            // of trusting a state we couldn't confirm.
            settingsAfter == null ->
                false.also {
                    appStateDebug {
                        "push settings re-read failed; keeping registration account=${account.take(8)}"
                    }
                }
            settingsAfter.nativePushEnabled && tokenIsCurrent() -> {
                perAccountSyncedFingerprints[account] = fingerprint
                appStateDebug { "push registration synced account=${account.take(8)}" }
                true
            }
            settingsAfter.nativePushEnabled -> false
            else -> {
                appStateDebug { "push registration raced disable; rolling back account=${account.take(8)}" }
                // Shares the pending-clear bookkeeping: a failed rollback
                // is queued for retry instead of stranding the account
                // registered server-side.
                clearPushRegistrationForAccountLocked(account)
                true
            }
        }
    }.getOrElse {
        rethrowIfCancellation(it)
        // Drop the fingerprint on failure so the next sync retries
        // rather than assuming the registration is fresh.
        perAccountSyncedFingerprints.remove(account)
        appStateDebug { "push registration sync failed: ${it.readableMessage()}" }
        false
    }
}

/**
 * Fetches and retains a non-blank FCM token when push is available. It never turns Firebase auto-init on: a
 * sync does that first through [enableFcmAutoInitIfAdmitted], fenced against a newer delivery-mode change, and
 * a provisional Push selection only once its whole cutover commits, because the SDK's background sync started
 * by turning auto-init on can retry registration after a later off write. A caller whose owner is no longer
 * current gets null, and its token is not kept. A caller that does not already hold the native sync lock passes
 * it as [ownerFence]. The owner check, and the recheck with the token store, then run under it, while the SDK
 * read does not.
 */
@Suppress("ReturnCount")
internal suspend fun NotificationDeliveryController.fetchFcmTokenOrNull(
    expectedCallbackToken: String? = null,
    tokenOwnerIsCurrent: () -> Boolean = { true },
    ownerFence: Mutex? = null,
    skipDeleteDrain: Boolean = false,
): String? {
    val rotation = pushTokenRotationSequence.get()
    if (!nativePushCapability().isAvailable) return null
    // A caller that already holds the native sync lock passes no fence, and a private mutex never contends.
    val fence = ownerFence ?: Mutex()
    val ownerAdmitted = fence.withLock { tokenOwnerIsCurrent() }
    if (!ownerAdmitted) return null
    if (!skipDeleteDrain && !drainPendingFcmTokenDelete(fence = ownerFence, ownerIsCurrent = tokenOwnerIsCurrent)) {
        return null
    }
    val token =
        runCatchingCancellable {
            val reader: suspend () -> String? = fcmTokenReaderOverride ?: this::readFcmTokenFromSdk
            // A read that never completes counts as no token, so the caller settles instead of holding its lock.
            withTimeoutOrNull(fcmTokenReadTimeoutMs) { reader() }
        }.onFailure {
            appStateDebug { "FCM token fetch failed: ${it.readableMessage()}" }
        }.getOrNull()
    return if (token.isNullOrBlank()) {
        null
    } else {
        val retained =
            fence.withLock {
                withContext(pushWakeStorageDispatcher) {
                    pushTokenStore.setTokenIfCurrent(token, expectedCallbackToken) {
                        // The SDK delivers a new token to onNewToken before getToken() resolves. A rotation
                        // caused by this same token does not make the read stale.
                        val rotationCurrent =
                            pushTokenRotationSequence.get() == rotation || lastRotatedFcmToken.get() == token
                        rotationCurrent && tokenOwnerIsCurrent()
                    }
                }
            }
        token.takeIf { retained }
    }
}

/** Reads the current FCM token from the Firebase SDK, or null when the task fails. */
private suspend fun NotificationDeliveryController.readFcmTokenFromSdk(): String? =
    suspendCancellableCoroutine<String?> { continuation ->
        // The Firebase Task API has no cancel surface, so the
        // completion listener can fire after this coroutine is
        // cancelled. Guard the resume on isActive so a stale
        // callback doesn't try to push a value onto a closed
        // continuation; the task completes in the background and
        // its result is dropped. The outer runCatching is a
        // belt — `getInstance()` itself can throw
        // IllegalStateException if FirebaseApp isn't initialized,
        // and we'd rather drop the token fetch than crash.
        FirebaseMessaging
            .getInstance()
            .token
            .addOnCompleteListener { task ->
                if (continuation.isActive) {
                    continuation.resume(if (task.isSuccessful) task.result else null)
                }
            }
    }

/**
 * Reads a Push selection's token explicitly, with Firebase auto-init still off, while [owner] still owns
 * delivery. The ownership checks and the token store run under the native sync lock, and the Firebase read
 * does not. A wipe ends ownership before it takes this lock, so a selection resumed after a wipe or an
 * account change keeps no token, and a stalled read never holds up the wipe. Auto-init is turned on only
 * once the whole cutover commits, in [commitFcmAutoInitAfterEnable].
 */
@Suppress("MaxLineLength")
internal suspend fun NotificationDeliveryController.fetchFcmTokenForOwner(owner: NotificationDeliveryModeOwner): String? =
    fetchFcmTokenOrNull(
        tokenOwnerIsCurrent = { ownsNotificationDeliveryMode(owner) },
        ownerFence = nativePushSyncMutex,
    )

/**
 * Reconciles wipe-journal deletion intents against the authoritative account list and completes any
 * pending last-account FCM token deletion before a new account can enable auto-init or read a token (#5129).
 * Returns true only when reconciliation, deletion, and flag cleanup all confirm.
 */
@Suppress("ReturnCount")
private suspend fun NotificationDeliveryController.drainPendingFcmTokenDelete(
    fence: Mutex?,
    ownerIsCurrent: () -> Boolean,
): Boolean {
    val coveredOnDelete = reconcileWipeJournalFcmDeletes(fence, ownerIsCurrent) ?: return false
    val pending =
        fence.withFence {
            if (!ownerIsCurrent()) return false
            withContext(pushWakeStorageDispatcher) { pushTokenStore.pendingFcmTokenDelete() }
        }
    if (!pending && coveredOnDelete.isEmpty()) return true
    val deleted = runCatchingCancellable { nativePushFallbackPlatform.deleteFcmToken() }.getOrDefault(false)
    if (!deleted) return false
    return fence.withFence {
        ownerIsCurrent() &&
            withContext(pushWakeStorageDispatcher) {
                pushTokenStore.clearPendingFcmTokenDelete(coveredUnreadableRecords = coveredOnDelete)
            }
    }
}

@Suppress("ReturnCount")
private suspend fun NotificationDeliveryController.reconcileWipeJournalFcmDeletes(
    fence: Mutex?,
    ownerIsCurrent: () -> Boolean,
): Set<String>? {
    val state = pendingFcmDeleteJournalState(appContext, pushTokenStore, pushWakeStorageDispatcher) ?: return null
    if (state.entries.isEmpty() && state.uncoveredUnreadable.isEmpty()) return emptySet()
    val listed = runCatchingCancellable { host.marmotIo { listAccounts() } }.getOrNull() ?: return null
    val knownEntries = state.entries.mapTo(mutableSetOf(), AccountWipeCleanup::account)
    return fence.withFenceResult {
        if (!ownerIsCurrent()) return@withFenceResult null
        reconcilePendingFcmDeleteJournal(
            appContext = appContext,
            pushTokenStore = pushTokenStore,
            storageDispatcher = pushWakeStorageDispatcher,
            authoritativeAccounts = listed,
            wipeInProgress = host.wipeInProgress,
            knownEntryAccounts = knownEntries,
        )
    }
}

private suspend inline fun Mutex?.withFence(block: () -> Boolean): Boolean = this?.withLock { block() } ?: block()

private suspend inline fun <T> Mutex?.withFenceResult(block: () -> T): T = this?.withLock { block() } ?: block()
