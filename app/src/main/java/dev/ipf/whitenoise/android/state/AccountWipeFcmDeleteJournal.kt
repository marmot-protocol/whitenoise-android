@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.coveredUnreadableFcmWipeRecords
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Pending readable wipe-journal FCM intents and uncovered unreadable wipe records (#5129). */
internal data class PendingFcmJournalState(
    val entries: List<AccountWipeCleanup>,
    val uncoveredUnreadable: Set<String>,
)

/**
 * Reads wipe-journal entries and uncovered unreadable records that still owe FCM token invalidation (#5129).
 * Returns null when the journal directory cannot be listed or covered-record state cannot be read.
 */
internal suspend fun pendingFcmDeleteJournalState(
    appContext: Context,
    pushTokenStore: PushTokenStore,
    storageDispatcher: CoroutineDispatcher,
): PendingFcmJournalState? {
    val scan =
        withContext(Dispatchers.IO) {
            accountWipeCleanupMutex.withLock {
                val directory = appContext.noBackupFilesDir.resolve("account-wipe-cleanup")
                runCatching { AccountWipeCleanupJournal(directory).scan() }.getOrNull()
            }
        }
    val covered =
        scan?.let {
            withContext(storageDispatcher) {
                runCatching { pushTokenStore.coveredUnreadableFcmWipeRecords() }.getOrNull()
            }
        }
    return if (scan != null && covered != null) {
        PendingFcmJournalState(
            entries = scan.entries.filter(AccountWipeCleanup::fcmTokenDelete),
            uncoveredUnreadable = scan.unreadableRecordFingerprints - covered,
        )
    } else {
        null
    }
}

/**
 * Reconciles wipe-journal FCM token deletion intents against [authoritativeAccounts] (#5129).
 *
 * Readable intents whose account is removed or absent from [authoritativeAccounts] are promoted durably to
 * [PushTokenStore.recordPendingFcmTokenDelete] before clearing their journal intent flag. Uncovered unreadable
 * journal records also persist a durable token deletion obligation without removing the damaged file (retained
 * for private-data cleanup) and are returned so the caller marks them covered for FCM only after Firebase
 * confirms deletion. Returns null if reconciliation fails or a wipe is currently in progress.
 */
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun reconcilePendingFcmDeleteJournal(
    appContext: Context,
    pushTokenStore: PushTokenStore,
    storageDispatcher: CoroutineDispatcher,
    authoritativeAccounts: List<AccountSummaryFfi>,
    wipeInProgress: Boolean,
    knownEntryAccounts: Set<String>? = null,
): Set<String>? {
    val presentLabels = authoritativeAccounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    return withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val directory = appContext.noBackupFilesDir.resolve("account-wipe-cleanup")
            val journal = AccountWipeCleanupJournal(directory)
            val scan = runCatching { journal.scan() }.getOrNull() ?: return@withLock null
            val covered =
                withContext(storageDispatcher) {
                    runCatching { pushTokenStore.coveredUnreadableFcmWipeRecords() }.getOrNull()
                } ?: return@withLock null
            val pending = scan.entries.filter(AccountWipeCleanup::fcmTokenDelete)
            for (entry in pending) {
                val settled =
                    when {
                        isUncoveredBySnapshot(entry, presentLabels, knownEntryAccounts) -> false
                        entry.removed || entry.account !in presentLabels -> {
                            val recorded =
                                withContext(storageDispatcher) {
                                    runCatching { pushTokenStore.recordPendingFcmTokenDelete() }.getOrDefault(false)
                                }
                            // Settling a device token cannot prove that an omitted account lost its local data.
                            recorded && journal.record(entry.copy(fcmTokenDelete = false))
                        }
                        wipeInProgress -> false
                        else -> journal.record(entry.copy(fcmTokenDelete = false))
                    }
                if (!settled) return@withLock null
            }
            val uncovered = scan.unreadableRecordFingerprints - covered
            if (uncovered.isNotEmpty()) {
                if (wipeInProgress) return@withLock null
                val recorded =
                    withContext(storageDispatcher) {
                        runCatching { pushTokenStore.recordPendingFcmTokenDelete() }.getOrDefault(false)
                    }
                if (!recorded) return@withLock null
            }
            uncovered
        }
    }
}

private fun isUncoveredBySnapshot(
    entry: AccountWipeCleanup,
    presentLabels: Set<String>,
    knownEntryAccounts: Set<String>?,
): Boolean =
    knownEntryAccounts != null &&
        !entry.removed &&
        entry.account !in presentLabels &&
        entry.account !in knownEntryAccounts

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
