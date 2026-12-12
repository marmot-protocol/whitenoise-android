package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.clearPendingFcmTokenDelete
import dev.ipf.whitenoise.android.notifications.pendingNativePushOff
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long a cancelled sync may spend reading native-push demand before it leaves the retry to the next sync. */
internal const val CANCELLED_SYNC_DEMAND_READ_TIMEOUT_MS = 5_000L

/** Stops at the first account with native push on, and a failed read only counts when no account needs it. */
internal suspend fun NotificationDeliveryController.nativePushDemand(accountRefs: List<String>): NativePushDemand {
    val pendingDisables = withContext(pushWakeStorageDispatcher) { pushTokenStore.pendingNativePushOff() }
    val unreadAccounts = mutableListOf<String>()
    for (account in accountRefs) {
        val settings =
            runCatchingCancellable {
                accountWorkerCall(account) { host.marmotIo { notificationSettings(account) } }
            }.getOrNull()
        when {
            settings == null -> unreadAccounts += account
            settings.nativePushEnabled && account !in pendingDisables -> return NativePushDemand.Required
        }
    }
    return if (unreadAccounts.isEmpty()) NativePushDemand.None else NativePushDemand.Unknown
}

/**
 * Acknowledges a sync in which none of [accountRefs] needs native delivery, and turns Firebase auto-init off
 * so the SDK stops refreshing a token nobody registers. A Push selection in flight writes it on again under
 * the sync lock once its accounts are registered.
 */
internal suspend fun NotificationDeliveryController.completeSyncWithoutNativePush(
    accountRefs: List<String>,
    isCurrent: () -> Boolean,
): Boolean {
    disableFcmAutoInitIfUnchanged(accountRefs)
    // A failed off write keeps its pending marker for the next sync to retry.
    if (fcmAutoInitWriteFailed.get()) return false
    return withContext(pushWakeStorageDispatcher) {
        pushTokenStore.completeRegistrationSyncIfCurrent(ownerIsCurrent = isCurrent)
    }
}

/**
 * Applies Firebase auto-init off Main, a no-op in builds without Firebase. A failed SDK write records the
 * pending registration sync and marks the write failed, so syncs keep that marker until a write succeeds.
 * Returns whether the change is settled: the SDK write succeeded or its durable retry was stored.
 */
internal suspend fun NotificationDeliveryController.applyFcmAutoInit(enabled: Boolean): Boolean {
    val applied =
        withContext(Dispatchers.IO) { runCatching { nativePushFallbackPlatform.setFcmAutoInitEnabled(enabled) } }
    fcmAutoInitWriteFailed.set(applied.isFailure)
    val failure = applied.exceptionOrNull()
    if (failure == null) {
        fcmAutoInitRetryUnstored.set(false)
        return true
    }
    appStateDebug(failure) { "FCM auto-init update failed enabled=$enabled" }
    return recordPendingRegistrationSync().also { stored -> fcmAutoInitRetryUnstored.set(!stored) }
}

/**
 * Turns Firebase auto-init off when the settings of [accountRefs] show that none uses native push, and returns
 * the demand it read, null when unreadable. A settings or storage read failure changes nothing, so it can
 * never turn auto-init off for a Push account.
 */
@Suppress("MaxLineLength")
internal suspend fun NotificationDeliveryController.disableFcmAutoInitWithoutNativeDemand(accountRefs: List<String>): NativePushDemand? {
    val demand = runCatchingCancellable { nativePushDemand(accountRefs) }.getOrNull()
    if (demand == NativePushDemand.None) disableFcmAutoInitIfUnchanged(accountRefs)
    return demand
}

/**
 * Turns auto-init off only while the account list still equals [readAccountRefs]. Accounts are republished
 * without the sync lock, so a list that changed during the settings reads may hold a Push account they
 * never saw. That account's own sync decides auto-init instead. Returns whether the off write settled.
 */
@Suppress("MaxLineLength")
private suspend fun NotificationDeliveryController.disableFcmAutoInitIfUnchanged(readAccountRefs: List<String>): Boolean {
    if (host.nativePushAccountRefs() != readAccountRefs) return true
    return applyFcmAutoInit(enabled = false)
}

/**
 * Settles Firebase auto-init after a delivery change that did not complete. It turns auto-init off when no
 * account uses native push. Otherwise an account may be left on native push without its registration or
 * auto-init, for example after a failed rollback, or the demand could not be read, so it records the durable
 * pending registration sync for the next sync to settle both. It reads the live account list, since accounts
 * can change during the change, and the sync lock orders it after any registration or rollback.
 */
internal suspend fun NotificationDeliveryController.settleFcmAutoInitAfterFailedSelection() {
    nativePushSyncMutex.withLock {
        if (disableFcmAutoInitWithoutLoadedNativeDemand() != NativePushDemand.None) recordPendingRegistrationSync()
    }
}

/**
 * Turns auto-init off when the loaded accounts show that none uses native push, and returns the demand it
 * read. An empty list may only mean accounts have not loaded yet or are being republished, so it leaves
 * auto-init alone and returns null.
 */
internal suspend fun NotificationDeliveryController.disableFcmAutoInitWithoutLoadedNativeDemand(): NativePushDemand? {
    val accountRefs = host.nativePushAccountRefs()
    return if (accountRefs.isEmpty()) null else disableFcmAutoInitWithoutNativeDemand(accountRefs)
}

/** Drops the cached token, disables auto-init, and deletes the FCM token durably after the last account (#5129). */
internal suspend fun NotificationDeliveryController.forgetFcmTokenAfterLastAccount() {
    val recorded =
        withContext(pushWakeStorageDispatcher) {
            runCatching { pushTokenStore.recordPendingFcmTokenDelete() }.getOrDefault(false)
        }
    if (recorded) {
        clearJournalFcmTokenDeleteIntents(appContext)
    } else {
        runCatching { pushTokenStore.clear() }
    }
    applyFcmAutoInit(enabled = false)
    if (!fcmAutoInitWriteFailed.get()) {
        val deleted = runCatchingCancellable { nativePushFallbackPlatform.deleteFcmToken() }.getOrDefault(false)
        if (deleted) {
            withContext(pushWakeStorageDispatcher) { runCatching { pushTokenStore.clearPendingFcmTokenDelete() } }
            clearJournalFcmTokenDeleteIntents(appContext)
        }
    }
}

/**
 * After a sign-out, turns Firebase auto-init off under the native sync lock when no signed-in signing account
 * remains, since only those can use native push. A signed-out entry can stay in the list, so the cached token
 * is invalidated and deleted only when no account entry remains at all.
 */
internal suspend fun NotificationDeliveryController.settleFcmAfterSignOut(
    nextActiveRef: String?,
    remaining: List<AccountSummaryFfi>,
) {
    if (nextActiveRef != null || remaining.any { it.isSignedInSigningAccount() }) return
    nativePushSyncMutex.withLock {
        if (remaining.isEmpty()) {
            forgetFcmTokenAfterLastAccount()
        } else {
            applyFcmAutoInit(enabled = false)
        }
    }
}

/**
 * Runs [block], which holds the native sync lock, and settles auto-init from the loaded accounts' demand if
 * it is cancelled. The block may already have committed a native-push disable, such as a drained sign-out
 * disable, so the settle runs before the cancellation propagates. Push demand that the cancelled sync left
 * without its auto-init write, or demand it cannot read, records the pending registration sync.
 */
internal suspend inline fun NotificationDeliveryController.settlingFcmAutoInitOnCancel(block: () -> Boolean): Boolean {
    try {
        return block()
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) {
            // Bounded, so a stuck worker cannot hold the sync lock here for its whole timeout. A demand that is
            // not read in time keeps the durable retry for the next sync.
            val demand =
                withTimeoutOrNull(CANCELLED_SYNC_DEMAND_READ_TIMEOUT_MS) {
                    disableFcmAutoInitWithoutLoadedNativeDemand()
                }
            if (demand != NativePushDemand.None) recordPendingRegistrationSync()
        }
        throw cancelled
    }
}

/**
 * Sets Firebase auto-init once a native-push enable has committed, a Push cutover or a confirmed per-account
 * enable, under the native sync lock: on when a loaded account uses native push, off when none does, for
 * example after reconciliation with rendering off. When the enable is no longer [isCurrent], because a newer
 * change took over, or demand is unreadable, it records the pending registration sync, so the next sync
 * settles auto-init from live demand even if the newer change fails before touching it. Returns false when
 * auto-init could neither be written nor have its retry stored, so the change does not report success with
 * auto-init unsettled.
 */
@Suppress("MaxLineLength")
internal suspend fun NotificationDeliveryController.commitFcmAutoInitAfterEnable(isCurrent: () -> Boolean): Boolean {
    return nativePushSyncMutex.withLock {
        if (!isCurrent()) return@withLock recordPendingRegistrationSync()
        val accountRefs = host.nativePushAccountRefs()
        val demand =
            if (accountRefs.isEmpty()) {
                null
            } else {
                runCatchingCancellable { nativePushDemand(accountRefs) }.getOrNull()
            }
        when (demand) {
            // Admission is checked again with the write, since a newer change may open while demand is read.
            NativePushDemand.Required -> enableFcmAutoInitIfAdmitted(isCurrent) ?: recordPendingRegistrationSync()
            NativePushDemand.None -> disableFcmAutoInitIfUnchanged(accountRefs)
            NativePushDemand.Unknown, null -> recordPendingRegistrationSync()
        }
    }
}
