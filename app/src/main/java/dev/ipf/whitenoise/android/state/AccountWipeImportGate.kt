package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Settles recorded wipes before import can restore their labels, and protects records that still lack proof. */
internal suspend fun WhiteNoiseAppState.settleInterruptedWipes(target: WipeImportTarget = WipeImportTarget.PrivateKey) {
    val scan = readAccountWipeCleanup { scan() } ?: blockImportForWipe()
    val wipes = scan.entries.filterNot(AccountWipeCleanup::voiceOnly)
    if (marmotOrNull() == null && wipes.isEmpty() && !scan.hasUnreadable) return
    val listed = marmotIo { listAccounts() }
    val present = listed.mapTo(hashSetOf()) { it.label }
    if (scan.hasUnreadable && scan.hasUnreadableWipeOutside(present)) blockImportForWipe()
    val absent = wipes.filterNot { it.account in present }
    val (confirmed, pending) = absent.partition(AccountWipeCleanup::hasNativeWipeEvidence)
    if (pending.isNotEmpty()) {
        if (scan.hasUnreadable || !target.canLeaveWipesPending(pending)) blockImportForWipe()
        // The Amber request reads a public ID only. Recheck the journal against that ID before native sign-in.
        return
    }
    finishWipesBeforeImport(confirmed.filter(AccountWipeCleanup::contactPending), listed.isEmpty())
    if (listed.isNotEmpty()) {
        val departed = AccountResidueMatch.absentFrom(listed)
        val removed =
            withContext(Dispatchers.IO) {
                attemptResidueCleanup("interrupted wipe contacts") {
                    contactPictureStore.removeAccounts(departed, allowUnreadableDetails = !scan.hasUnreadable)
                }
            }
        if (!removed) blockImportForWipe()
    }
}

/** A corrupt record is safe to leave alone during the sweep only if its account is still listed. */
private fun AccountWipeJournalScan.hasUnreadableWipeOutside(present: Set<String>): Boolean {
    val listedRecords = present.mapTo(hashSetOf(), ::accountWipeJournalFileName)
    return unreadableRecordFingerprints.any { it.substringBefore(':') !in listedRecords }
}

/** A different Amber profile has its own local state, even while the old profile stays blocked. */
private fun WipeImportTarget.canLeaveWipesPending(pending: List<AccountWipeCleanup>): Boolean =
    when (this) {
        WipeImportTarget.PrivateKey -> false
        WipeImportTarget.RequestAmberIdentity -> pending.all { it.shareAccount.publicId() != null }
        is WipeImportTarget.AmberIdentity ->
            accountIdHex.publicId()?.let { id ->
                pending.all { record -> record.shareAccount.publicId()?.let { it != id } == true }
            } == true
    }

/** Normalizes exactly the public ID form stored by the wipe journal and returned by native account lookup. */
private fun String?.publicId(): String? = this?.trim()?.lowercase()?.takeIf(ACCOUNT_ID_HEX::matches)

private val ACCOUNT_ID_HEX = Regex("[0-9a-f]{64}")

/** Finishes confirmed contact cleanup before a signer or key can restore the old label. */
private suspend fun WhiteNoiseAppState.finishWipesBeforeImport(
    confirmed: List<AccountWipeCleanup>,
    deviceEmpty: Boolean,
) {
    if (confirmed.isEmpty()) return
    val shareFiles = PrivateShareFiles(appContext)
    confirmed.forEach { cleanup ->
        val finished =
            runCatchingCancellable {
                finishAccountWipeCleanup(cleanup.copy(removed = true), shareFiles, deviceEmpty = deviceEmpty)
            }.getOrDefault(false)
        if (!finished && readAccountWipeCleanup { pendingFor(cleanup.account) }?.removed != true) {
            blockImportForWipe()
        }
    }
}

/** Keeps the sign-in flow closed and reports the reason through the existing notice. */
private fun WhiteNoiseAppState.blockImportForWipe(): Nothing {
    presentAccountWipeCleanupFailure()
    throw AccountWipeCleanupPending()
}
