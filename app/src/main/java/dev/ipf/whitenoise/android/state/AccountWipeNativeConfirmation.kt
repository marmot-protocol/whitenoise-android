package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Records a successful native removal before any local cleanup starts. */
internal suspend fun WhiteNoiseAppState.recordNativeWipeCompleted(account: String) {
    withContext(Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val pending = journal.pendingFor(account)
            if (pending != null && journal.record(pending.copy(removed = true, voiceOnly = false))) {
                unrecordedAccountWipeRemovals -= account
            } else {
                unrecordedAccountWipeRemovals += account
            }
        }
    }
}

/** An empty inventory and UnknownAccount can both come from unreadable native account directories. */
internal suspend fun WhiteNoiseAppState.hasNativeWipeEvidence(
    cleanup: AccountWipeCleanup,
    inventoryHasAccounts: Boolean,
): Boolean =
    cleanup.removed ||
        cleanup.account in unrecordedAccountWipeRemovals ||
        (inventoryHasAccounts && confirmNativeAccountRemoved(cleanup.account))
