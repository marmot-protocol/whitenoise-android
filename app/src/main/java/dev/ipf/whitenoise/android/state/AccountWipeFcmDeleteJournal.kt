package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads wipe-journal entries that still owe durable FCM token invalidation (#5129).
 * Returns null when the journal directory cannot be listed or any journal record is unreadable,
 * so callers fail closed and refuse token reads until recovery or confirmed invalidation.
 */
internal suspend fun pendingFcmDeleteJournalEntries(appContext: Context): List<AccountWipeCleanup>? {
    val scan =
        withContext(Dispatchers.IO) {
            accountWipeCleanupMutex.withLock {
                val directory = appContext.noBackupFilesDir.resolve("account-wipe-cleanup")
                runCatching { AccountWipeCleanupJournal(directory).scan() }.getOrNull()
            }
        }
    return scan
        ?.takeUnless(AccountWipeJournalScan::hasUnreadable)
        ?.entries
        ?.filter(AccountWipeCleanup::fcmTokenDelete)
}

/**
 * Reconciles wipe-journal FCM token deletion intents against [authoritativeAccounts] (#5129).
 *
 * Any intent whose account is confirmed removed or absent from [authoritativeAccounts] is promoted
 * durably to [PushTokenStore.recordPendingFcmTokenDelete] before clearing its journal intent flag.
 * An unconfirmed intent for a still-present account is disarmed only when no wipe is in progress;
 * while a wipe is in flight, or if any journal record is unreadable, reconciliation returns false
 * so no token read can proceed with an unresolved deletion obligation.
 */
@Suppress("ReturnCount")
internal suspend fun reconcilePendingFcmDeleteJournal(
    appContext: Context,
    pushTokenStore: PushTokenStore,
    storageDispatcher: CoroutineDispatcher,
    authoritativeAccounts: List<AccountSummaryFfi>,
    wipeInProgress: Boolean,
): Boolean {
    val presentLabels = authoritativeAccounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    return withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val directory = appContext.noBackupFilesDir.resolve("account-wipe-cleanup")
            val journal = AccountWipeCleanupJournal(directory)
            val scan = runCatching { journal.scan() }.getOrNull() ?: return@withLock false
            val pending = scan.entries.filter(AccountWipeCleanup::fcmTokenDelete)
            for (entry in pending) {
                val settled =
                    when {
                        entry.removed || entry.account !in presentLabels -> {
                            val recorded =
                                withContext(storageDispatcher) {
                                    runCatching { pushTokenStore.recordPendingFcmTokenDelete() }.getOrDefault(false)
                                }
                            recorded && journal.record(entry.copy(removed = true, fcmTokenDelete = false))
                        }
                        wipeInProgress -> false
                        else -> journal.record(entry.copy(fcmTokenDelete = false))
                    }
                if (!settled) return@withLock false
            }
            !scan.hasUnreadable
        }
    }
}

/**
 * Clears wipe-journal FCM-delete intent flags once [PushTokenStore.recordPendingFcmTokenDelete]
 * has durably taken ownership of token invalidation.
 */
internal suspend fun clearJournalFcmTokenDeleteIntents(appContext: Context) {
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = AccountWipeCleanupJournal(appContext.noBackupFilesDir.resolve("account-wipe-cleanup"))
            val pending =
                runCatching { journal.pending().filter(AccountWipeCleanup::fcmTokenDelete) }
                    .getOrDefault(emptyList())
            pending.forEach { entry ->
                journal.record(entry.copy(fcmTokenDelete = false))
            }
        }
    }
}
