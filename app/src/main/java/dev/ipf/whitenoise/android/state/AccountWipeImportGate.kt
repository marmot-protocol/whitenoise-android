package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Settles wipes that a process stop cut short before an import or signer login can restore their label. A record
 * still awaiting its removal confirmation is checked against the native inventory: an absent account was removed, so
 * its cleanup runs, and the confirmation it leaves behind keeps the session closed until that cleanup succeeds.
 * Accounts still listed are never touched. Throws [AccountWipeCleanupPending], so nothing is imported, when the
 * removal cannot be recorded, or when an unreadable record leaves absent accounts' contact details undeletable.
 */
internal suspend fun WhiteNoiseAppState.settleInterruptedWipes() {
    val scan = readAccountWipeCleanup { scan() }
    // A journal that cannot be listed is treated like an unreadable record.
    val unreadable = scan?.hasUnreadable ?: true
    val unconfirmed = scan?.entries.orEmpty().filter { it.contactPending && !it.removed && !it.voiceOnly }
    if (unconfirmed.isEmpty() && !unreadable) return
    val listed = marmotIo { listAccounts() }
    val present = listed.mapTo(mutableSetOf()) { it.label }
    val absent = unconfirmed.filterNot { it.account in present }
    var settled = true
    if (absent.isNotEmpty()) {
        val shareFiles = PrivateShareFiles(appContext)
        absent.forEach { cleanup ->
            val finished =
                runCatchingCancellable {
                    finishAccountWipeCleanup(cleanup.copy(removed = true), shareFiles, deviceEmpty = listed.isEmpty())
                }.getOrDefault(false)
            val recorded = readAccountWipeCleanup { pendingFor(cleanup.account) }
            if (!finished && recorded?.removed != true) settled = false
        }
    }
    // An unreadable record names no account, so only absence from the inventory proves which details may go.
    if (unreadable) {
        val departed = AccountResidueMatch.absentFrom(listed)
        val removed =
            withContext(Dispatchers.IO) {
                attemptResidueCleanup("interrupted wipe contacts") { contactPictureStore.removeAccounts(departed) }
            }
        if (!removed) settled = false
    }
    if (!settled) {
        presentAccountWipeCleanupFailure()
        throw AccountWipeCleanupPending()
    }
}
