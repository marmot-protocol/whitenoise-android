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
 * Returns null when the journal directory cannot be inspected so callers fail closed.
 */
internal suspend fun pendingFcmDeleteJournalEntries(appContext: Context): List<AccountWipeCleanup>? =
    withContext(Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val directory = appContext.noBackupFilesDir.resolve("account-wipe-cleanup")
            if (directory.exists() && directory.list() == null) return@withLock null
            runCatching {
                AccountWipeCleanupJournal(directory)
                    .pending()
                    .filter(AccountWipeCleanup::fcmTokenDelete)
            }.getOrNull()
        }
    }

/**
 * Reconciles wipe-journal FCM token deletion intents against [authoritativeAccounts] (#5129).
 *
 * Any intent whose account is confirmed removed or absent from [authoritativeAccounts] is promoted
 * durably to [PushTokenStore.recordPendingFcmTokenDelete] before clearing its journal intent flag.
 * An unconfirmed intent for a still-present account is disarmed only when no wipe is in progress;
 * while a wipe is in flight, reconciliation returns false so no token read can race it.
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
            if (directory.exists() && directory.list() == null) return@withLock false
            val journal = AccountWipeCleanupJournal(directory)
            val pending =
                runCatching { journal.pending().filter(AccountWipeCleanup::fcmTokenDelete) }.getOrNull()
                    ?: return@withLock false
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
            true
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
