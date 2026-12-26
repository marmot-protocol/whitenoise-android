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

/** Native account lists can omit an unreadable account, and a lookup may then report UnknownAccount. */
internal fun AccountWipeCleanup.hasNativeWipeEvidence(): Boolean = removed || account in unrecordedAccountWipeRemovals

/** A missing row still needs a recorded or observed removal before its device cleanup can settle. */
internal fun AccountWipeCleanup.canSettleDeviceResidue(
    present: Set<String>,
    knownWipedAccount: String?,
): Boolean = deviceResiduePending && account !in present && (hasNativeWipeEvidence() || account == knownWipedAccount)
