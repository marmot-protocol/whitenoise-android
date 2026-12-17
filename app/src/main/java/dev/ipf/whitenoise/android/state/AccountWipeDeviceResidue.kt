package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs per-account voice, share, editor, scoped-settings and FCM-handoff wipe cleanup under the journal lock. */
@Suppress("CyclomaticComplexMethod")
internal suspend fun WhiteNoiseAppState.runAccountPrivateCleanupSteps(
    cleanup: AccountWipeCleanup,
    pending: AccountWipeCleanup,
    shareFiles: PrivateShareFiles,
    voiceOnlyAttempt: Boolean,
    settlePendingVoiceOnly: Boolean,
): Boolean {
    val voiceDrafts = VoiceDraftStore(appContext.noBackupFilesDir.resolve("voice-drafts"))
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
    val fcmDeleteHandedOff =
        settlePendingVoiceOnly ||
            !pending.fcmTokenDelete ||
            withContext(notificationDelivery.pushWakeStorageDispatcher) {
                runCatching { notificationDelivery.pushTokenStore.recordPendingFcmTokenDelete() }
                    .getOrDefault(false)
            }
    return if (settlePendingVoiceOnly) {
        voice
    } else {
        voice && shares && editor && scopedSettingsCleared && fcmDeleteHandedOff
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
): Boolean =
    when {
        settlePendingVoiceOnly -> accountPrivateDone && journal.record(pending.copy(voicePending = false))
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

/** Collects persisted wipe-journal records together with in-memory fallbacks awaiting retry. */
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
    val memoryDeviceResidue =
        unrecordedDeviceResidueCleanups
            .filter {
                it !in known &&
                    it !in unrecordedWipedEditorCleanups &&
                    it !in unrecordedSignedOutVoiceCleanups
            }.map {
                AccountWipeCleanup(
                    it,
                    shareAccount = null,
                    removed = true,
                    deviceResiduePending = true,
                    deviceResidueOnly = true,
                )
            }
    return disk + memoryEditor + memoryVoice + memoryDeviceResidue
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
        else -> cleanup.voicePending && cleanup.account !in signedIn
    }

/** Builds the durable pre-removal wipe-journal record, preserving owed cleanup and setting `deviceResiduePending`. */
internal fun WhiteNoiseAppState.buildPreparedAccountWipeCleanup(
    journal: AccountWipeCleanupJournal,
    accountRef: String,
    shareAccount: String?,
    retireSession: Boolean,
    owed: Boolean,
): AccountWipeCleanup {
    val existing = journal.pendingFor(accountRef)
    val voicePending =
        (existing?.voiceOnly == true && existing.removed) ||
            existing?.voicePending == true ||
            accountRef in unrecordedSignedOutVoiceCleanups
    val editorPending = existing?.editorPending == true || accountRef in unrecordedWipedEditorCleanups
    val fcmTokenDelete =
        (owed && existing?.fcmTokenDelete != false) ||
            (retireSession && accounts.none { it.label != accountRef && it.isSignedInSigningAccount() })
    return AccountWipeCleanup(
        account = accountRef,
        shareAccount = shareAccount,
        removed = owed,
        editorPending = editorPending,
        voicePending = voicePending,
        fcmTokenDelete = fcmTokenDelete,
        deviceResiduePending = true,
    )
}
