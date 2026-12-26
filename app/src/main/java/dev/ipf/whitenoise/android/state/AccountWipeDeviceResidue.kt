package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs per-account voice, outgoing-media, share, editor and scoped-settings wipe cleanup under the journal lock. */
@Suppress("CyclomaticComplexMethod", "LongParameterList")
internal suspend fun WhiteNoiseAppState.runAccountPrivateCleanupSteps(
    cleanup: AccountWipeCleanup,
    pending: AccountWipeCleanup,
    voiceDrafts: VoiceDraftStore,
    shareFiles: PrivateShareFiles,
    voiceOnlyAttempt: Boolean,
    settlePendingVoiceOnly: Boolean,
): Boolean {
    val voice = runCatching { voiceDrafts.purgeAccount(cleanup.account) }.getOrDefault(false)
    val shares =
        cleanup.shareAccount
            ?.takeIf { !voiceOnlyAttempt && it.isNotBlank() }
            ?.let { account ->
                runCatching { shareFiles.leases.releaseAccount(account) }.getOrDefault(false)
            } ?: true
    val needsEditor = !voiceOnlyAttempt && pending.editorPending
    val editor = !needsEditor || purgeWipedAccountEditorState(cleanup.account).complete
    val scopedSettingsCleared =
        voiceOnlyAttempt ||
            !(cleanup.removed || pending.removed) ||
            runCatchingCancellable {
                removeWipedScopedSettings(cleanup.account, cleanup.shareAccount).getOrThrow()
            }.isSuccess
    val leaving = voiceOnlyAttempt || cleanup.removed || pending.removed
    val legacyCache = voiceOnlyAttempt || cleanup.retiresSession || pending.retiresSession
    val outgoingMedia = !leaving || deleteDepartingOutgoingMedia(cleanup.account, includeLegacyCache = legacyCache)
    return if (settlePendingVoiceOnly) {
        voice && outgoingMedia
    } else {
        voice && shares && editor && scopedSettingsCleared && outgoingMedia
    }
}

/**
 * Settles [journal] for [cleanup] after private cleanup steps finish, preserving `deviceResiduePending` until a
 * confirmed native inventory or direct last-account wipe resolves it (#5398).
 */
@Suppress("LongParameterList") // Journal settlement combines private steps, deferred device residue, and inventory.
internal fun WhiteNoiseAppState.settleAccountWipeJournal(
    journal: AccountWipeCleanupJournal,
    cleanup: AccountWipeCleanup,
    pending: AccountWipeCleanup,
    settlePendingVoiceOnly: Boolean,
    accountPrivateDone: Boolean,
    needsDeviceResidue: Boolean,
    deviceEmpty: Boolean?,
): Boolean {
    val finished =
        when {
            settlePendingVoiceOnly ->
                accountPrivateDone &&
                    journal.record(pending.copy(voicePending = false, signOutPending = false))
            !accountPrivateDone -> false
            !needsDeviceResidue -> journal.finish(cleanup.account)
            deviceEmpty == null -> {
                val slimmed =
                    AccountWipeCleanup(
                        account = cleanup.account,
                        shareAccount = null,
                        removed = true,
                        deviceResiduePending = true,
                        deviceResidueOnly = true,
                    )
                if (!journal.record(slimmed)) unrecordedDeviceResidueCleanups += cleanup.account
                true
            }
            deviceEmpty -> clearLastAccountDeviceResidue(appContext) && journal.finish(cleanup.account)
            else -> journal.finish(cleanup.account)
        }
    if (finished) {
        unrecordedSignedOutVoiceCleanups -= cleanup.account
        if (!settlePendingVoiceOnly) {
            unrecordedAccountWipeRemovals -= cleanup.account
            unrecordedWipedEditorCleanups -= cleanup.account
            if (!needsDeviceResidue || deviceEmpty != null) {
                unrecordedDeviceResidueCleanups -= cleanup.account
            }
        }
    }
    return finished
}

/** Persists a confirmed device-residue cleanup obligation in the wipe journal for retry or post-refresh settlement. */
internal suspend fun WhiteNoiseAppState.recordWipedAccountDeviceResidueCleanup(account: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            if (existing == null && journal.hasRecord(account)) {
                unrecordedDeviceResidueCleanups += account
                return@withLock
            }
            val record =
                existing?.copy(removed = true, voiceOnly = false, deviceResiduePending = true)
                    ?: AccountWipeCleanup(
                        account = account,
                        shareAccount = null,
                        removed = true,
                        deviceResiduePending = true,
                        deviceResidueOnly = true,
                    )
            if (journal.record(record)) {
                unrecordedDeviceResidueCleanups -= account
            } else {
                unrecordedDeviceResidueCleanups += account
            }
        }
    }
}

/** Reports whether this journal record owes only deferred last-account device-residue cleanup. */
internal fun AccountWipeCleanup.isOnlyDeviceResidue(): Boolean =
    deviceResidueOnly &&
        !editorPending &&
        !voicePending &&
        !signOutPending &&
        !fcmTokenDelete &&
        shareAccount.isNullOrBlank()

/** Clears [account]'s `deviceResiduePending` journal obligation once direct last-account cleanup succeeds (#5398). */
internal suspend fun WhiteNoiseAppState.settleDeviceResidueInWipeJournal(account: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            val settled =
                when {
                    existing == null -> true
                    existing.isOnlyDeviceResidue() -> journal.finish(account)
                    else -> journal.record(existing.copy(deviceResiduePending = false, deviceResidueOnly = false))
                }
            if (settled) unrecordedDeviceResidueCleanups -= account
        }
    }
}

/**
 * Reconciles wipe-journal `deviceResiduePending` obligations against a confirmed native account inventory.
 * Accounts still listed in [confirmedAccounts] keep their journal record untouched (preventing a pre-removal refresh
 * from clearing an in-flight wipe). Uses [AccountWipeCleanupJournal.scan] so an unreadable journal is never mistaken
 * for an empty one: when [confirmedAccounts] is empty, an unreadable journal or [knownWipedAccount] obligation still
 * runs [clearLastAccountDeviceResidue], reports any deletion failure, and preserves unreadable records on disk for
 * recovery (#5398).
 */
internal suspend fun WhiteNoiseAppState.reconcilePendingLastAccountDeviceResidue(
    confirmedAccounts: List<AccountSummaryFfi>,
    knownWipedAccount: String? = null,
    isCurrent: () -> Boolean,
): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val present = confirmedAccounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
            val journal = accountWipeCleanupJournal()
            val scan = runCatching { journal.scan() }.getOrNull()
            val journalUnreadable = scan == null || scan.hasUnreadable
            val diskEntries = scan?.entries.orEmpty()
            val eligibleDisk = diskEntries.filter { it.deviceResiduePending && it.account !in present }
            val eligibleMemory = unrecordedDeviceResidueCleanups.filter { it !in present }
            val hasKnownObligation = knownWipedAccount != null && knownWipedAccount !in present
            val hasReadableObligation = eligibleDisk.isNotEmpty() || eligibleMemory.isNotEmpty()
            when {
                confirmedAccounts.isNotEmpty() ->
                    when {
                        !hasReadableObligation -> true
                        !isCurrent() -> false
                        else -> settlePendingDeviceResidueEntries(journal, eligibleDisk, eligibleMemory)
                    }
                !hasReadableObligation && !journalUnreadable && !hasKnownObligation -> true
                !isCurrent() -> false
                else ->
                    clearAndSettleEmptyDeviceResidue(
                        journal = journal,
                        eligibleDisk = eligibleDisk,
                        eligibleMemory = eligibleMemory,
                        knownWipedAccount = knownWipedAccount,
                        isCurrent = isCurrent,
                    )
            }
        }
    }

private fun WhiteNoiseAppState.clearAndSettleEmptyDeviceResidue(
    journal: AccountWipeCleanupJournal,
    eligibleDisk: List<AccountWipeCleanup>,
    eligibleMemory: List<String>,
    knownWipedAccount: String?,
    isCurrent: () -> Boolean,
): Boolean {
    val cleared = clearLastAccountDeviceResidue(appContext)
    if (cleared && isCurrent()) {
        // Settle only readable entries; any unreadable journal record stays on disk for recovery.
        return settlePendingDeviceResidueEntries(journal, eligibleDisk, eligibleMemory)
    }
    if (!cleared && knownWipedAccount != null && eligibleDisk.none { it.account == knownWipedAccount }) {
        unrecordedDeviceResidueCleanups += knownWipedAccount
    }
    return false
}

private fun settlePendingDeviceResidueEntries(
    journal: AccountWipeCleanupJournal,
    diskEntries: List<AccountWipeCleanup>,
    memoryAccounts: List<String>,
): Boolean {
    var allSettled = true
    diskEntries.forEach { entry ->
        val settled =
            if (entry.isOnlyDeviceResidue()) {
                journal.finish(entry.account)
            } else {
                journal.record(entry.copy(deviceResiduePending = false, deviceResidueOnly = false))
            }
        if (settled) {
            unrecordedDeviceResidueCleanups -= entry.account
        } else {
            allSettled = false
        }
    }
    memoryAccounts.forEach { account ->
        if (diskEntries.none { it.account == account }) {
            unrecordedDeviceResidueCleanups -= account
        }
    }
    return allSettled
}

/**
 * Collects persisted wipe-journal records together with private-cleanup in-memory fallbacks awaiting retry.
 * Device-only fallbacks in [unrecordedDeviceResidueCleanups] are reconciled exclusively by
 * [reconcilePendingLastAccountDeviceResidue] so they can never overwrite an unreadable private-cleanup record (#5398).
 */
internal fun AccountWipeCleanupJournal.pendingAccountWipeRetryEntries(): List<AccountWipeCleanup> {
    val disk = runCatching { pending() }.getOrDefault(emptyList())
    val known = disk.mapTo(mutableSetOf(), AccountWipeCleanup::account)
    val memoryEditor =
        unrecordedWipedEditorCleanups
            .filter { it !in known }
            .map { AccountWipeCleanup(it, shareAccount = null, removed = true, editorPending = true) }
    val memoryVoice =
        unrecordedSignedOutVoiceCleanups
            .filter { it !in known && it !in unrecordedWipedEditorCleanups }
            .map { AccountWipeCleanup(it, shareAccount = null, removed = true, voiceOnly = true) }
    return disk + memoryEditor + memoryVoice
}

/** Reports whether a pending wipe-journal record is eligible to run against the confirmed native inventory. */
internal fun isRetryEligible(
    cleanup: AccountWipeCleanup,
    present: Set<String>,
    signedIn: Set<String>,
): Boolean =
    when {
        cleanup.voiceOnly -> cleanup.account !in signedIn
        cleanup.account !in present -> true
        else -> (cleanup.voicePending || cleanup.signOutPending) && cleanup.account !in signedIn
    }

/** Builds the durable pre-removal wipe-journal record, preserving owed cleanup and setting `deviceResiduePending`. */
internal fun buildPreparedAccountWipeCleanup(
    existing: AccountWipeCleanup?,
    accountRef: String,
    shareAccount: String?,
    owed: Boolean,
    signedOut: Boolean,
): AccountWipeCleanup {
    val signOutPending = existing?.signOutPending == true || (existing?.voiceOnly == true && !existing.removed)
    val voicePending =
        (existing?.voiceOnly == true && existing.removed) ||
            existing?.voicePending == true ||
            accountRef in unrecordedSignedOutVoiceCleanups ||
            (signedOut && signOutPending)
    val editorPending = existing?.editorPending == true || accountRef in unrecordedWipedEditorCleanups
    return AccountWipeCleanup(
        account = accountRef,
        shareAccount = shareAccount,
        removed = owed,
        editorPending = editorPending,
        voicePending = voicePending,
        signOutPending = signOutPending && !signedOut,
        deviceResiduePending = true,
    )
}
