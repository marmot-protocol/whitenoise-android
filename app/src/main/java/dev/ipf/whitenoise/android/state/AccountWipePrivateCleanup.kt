package dev.ipf.whitenoise.android.state

import android.util.AtomicFile
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

internal class AccountWipeCleanupPending : IllegalStateException("Removed account cleanup is still pending")

internal fun WhiteNoiseAppState.presentAccountWipeCleanupFailure() =
    presentFailure(
        R.string.toast_couldnt_sign_in_account,
        "ACCOUNT_WIPE_CLEANUP",
        AccountWipeCleanupPending(),
        detail = AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete),
    )

/** App-private drafts and editor state a departing account leaves behind. */
internal data class AccountWipeCleanup(
    val account: String,
    val shareAccount: String?,
    /** Native removal (or sign-out for [voiceOnly]) was confirmed; until then the account may still own its drafts. */
    val removed: Boolean = false,
    /** Plain sign-out retires only voice drafts while preserving retained shares and editor data. */
    val voiceOnly: Boolean = false,
    /** Wiped photo-editor sessions and source leases still require removal and reconciliation. */
    val editorPending: Boolean = false,
    /** An earlier plain sign-out still owes voice-draft deletion even if this wipe fails or crashes. */
    val voicePending: Boolean = false,
    /** Last-signer wipe still owes durable FCM token invalidation once native removal commits (#5129). */
    val fcmTokenDelete: Boolean = false,
)

/** Snapshot of all wipe-journal entries on disk, identifying any unreadable or mismatched records (#5129). */
internal data class AccountWipeJournalScan(
    val entries: List<AccountWipeCleanup>,
    val unreadableRecordFingerprints: Set<String>,
) {
    val hasUnreadable: Boolean get() = unreadableRecordFingerprints.isNotEmpty()
}

/** Persists unfinished wipe cleanup so a failed delete is retried after the process restarts. */
internal class AccountWipeCleanupJournal(
    private val directory: File,
) {
    /** Commits the account identifiers under a hashed filename and confirms the readback. */
    @Suppress("TooGenericExceptionCaught") // Release AtomicFile's temporary output on any failed write.
    fun record(cleanup: AccountWipeCleanup): Boolean =
        runCatching {
            check(directory.isDirectory || directory.mkdirs())
            val data =
                JSONObject()
                    .put("account", cleanup.account)
                    .put("shareAccount", cleanup.shareAccount ?: JSONObject.NULL)
                    .put("removed", cleanup.removed)
                    .put("voiceOnly", cleanup.voiceOnly)
                    .put("editorPending", cleanup.editorPending)
                    .put("voicePending", cleanup.voicePending)
                    .put("fcmTokenDelete", cleanup.fcmTokenDelete)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
            val file = fileFor(cleanup.account)
            val output = file.startWrite()
            try {
                output.write(data)
                output.fd.sync()
            } catch (failure: Throwable) {
                file.failWrite(output)
                throw failure
            }
            file.finishWrite(output)
            file.readFully().contentEquals(data)
        }.getOrDefault(false)

    /**
     * Reads every committed record and reports whether any `.json`/`.json.bak` file could not be read or validated.
     * Returns null when the journal directory exists but cannot be listed (#5129).
     */
    fun scan(): AccountWipeJournalScan? {
        if (!directory.exists()) return AccountWipeJournalScan(emptyList(), emptySet())
        val names = directory.list()
        return names?.let { listed ->
            val records =
                listed
                    .map { it.removeSuffix(".bak") }
                    .filter { it.endsWith(".json") }
                    .distinct()
            val entries = ArrayList<AccountWipeCleanup>(records.size)
            val unreadable = mutableSetOf<String>()
            for (name in records) {
                val entry = read(name)
                if (entry != null) entries += entry else unreadable += unreadableFingerprint(name)
            }
            AccountWipeJournalScan(entries, unreadable)
        }
    }

    private fun unreadableFingerprint(name: String): String {
        val digest =
            runCatching {
                val bytes = AtomicFile(File(directory, name)).readFully()
                val hash =
                    java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest(bytes)
                hash.joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
            }.getOrDefault("io-error")
        return "$name:$digest"
    }

    /** Reads committed records, including records left with an AtomicFile backup. */
    fun pending(): List<AccountWipeCleanup> =
        directory
            .list()
            .orEmpty()
            .map { it.removeSuffix(".bak") }
            .filter { it.endsWith(".json") }
            .distinct()
            .mapNotNull(::read)

    /** The unfinished cleanup recorded for [account], or null when none is committed. */
    fun pendingFor(account: String): AccountWipeCleanup? = read(fileFor(account).baseFile.name)

    /** Resolves [account]'s journal entry with in-process fallbacks when disk writes previously failed. */
    fun resolveForActivation(
        account: String,
        unrecordedRemovals: Set<String>,
        unrecordedEditors: Set<String>,
        unrecordedVoices: Set<String>,
    ): Pair<AccountWipeCleanup?, Boolean> {
        val pending = runCatching { pendingFor(account) }.getOrNull()
        val confirmed =
            when {
                pending != null ->
                    pending.copy(
                        removed = pending.removed || account in unrecordedRemovals,
                        voicePending = pending.voicePending || account in unrecordedVoices,
                    )
                account in unrecordedEditors ->
                    AccountWipeCleanup(account, shareAccount = null, removed = true, editorPending = true)
                account in unrecordedVoices ->
                    AccountWipeCleanup(account, shareAccount = null, removed = true, voiceOnly = true)
                else -> null
            }
        return confirmed to (pending == null && hasRecord(account))
    }

    /** Whether a version of [account]'s record is on disk, readable or not; an unknown state counts as present. */
    fun hasRecord(account: String): Boolean =
        runCatching {
            val file = fileFor(account).baseFile
            !Files.notExists(file.toPath()) || !Files.notExists(File(file.path + ".bak").toPath())
        }.getOrDefault(true)

    /** Drops a finished record only if no committed version remains on disk. */
    fun finish(account: String): Boolean =
        runCatching {
            val file = fileFor(account)
            val backup = File(file.baseFile.path + ".bak")
            file.delete()
            Files.notExists(file.baseFile.toPath()) && Files.notExists(backup.toPath())
        }.getOrDefault(false)

    /** Rejects missing or damaged records and any contents that disagree with their hashed identity. */
    private fun read(name: String): AccountWipeCleanup? =
        runCatching {
            val value = JSONObject(String(AtomicFile(File(directory, name)).readFully(), Charsets.UTF_8))
            val cleanup =
                AccountWipeCleanup(
                    account = value.getString("account"),
                    shareAccount = value.optString("shareAccount").takeUnless { value.isNull("shareAccount") },
                    removed = value.optBoolean("removed", false),
                    voiceOnly = value.optBoolean("voiceOnly", false),
                    editorPending = value.optBoolean("editorPending", false),
                    voicePending = value.optBoolean("voicePending", false),
                    fcmTokenDelete = value.optBoolean("fcmTokenDelete", false),
                )
            check(fileFor(cleanup.account).baseFile.name == name)
            cleanup
        }.getOrNull()

    private fun fileFor(account: String): AtomicFile {
        val name = "${attachmentIdentityDigest(account)}.json"
        return AtomicFile(File(directory, name))
    }
}

/** Serializes the wipe's own cleanup with the account-list retry so neither deletes under the other. */
internal val accountWipeCleanupMutex = Mutex()

/** Confirmed removals whose journal update failed, still treated as removed by this process. Guarded by the lock. */
private val unrecordedAccountWipeRemovals = mutableSetOf<String>()

/** Plain sign-out voice cleanups whose journal write failed. Guarded by [accountWipeCleanupMutex]. */
private val unrecordedSignedOutVoiceCleanups = mutableSetOf<String>()

/** Wiped editor cleanups whose journal write failed. Guarded by [accountWipeCleanupMutex]. */
private val unrecordedWipedEditorCleanups = mutableSetOf<String>()

internal fun WhiteNoiseAppState.accountWipeCleanupJournal(): AccountWipeCleanupJournal =
    AccountWipeCleanupJournal(appContext.noBackupFilesDir.resolve("account-wipe-cleanup"))

/** Whether an earlier confirmed removal of [account] still owes its cleanup. Call under the cleanup lock. */
private fun AccountWipeCleanupJournal.owesConfirmedCleanup(account: String): Boolean {
    val existing = pendingFor(account)
    return account in unrecordedAccountWipeRemovals || (existing?.removed == true && !existing.voiceOnly)
}

/** Reads the journal under the cleanup lock, because an AtomicFile read during a write discards that write. */
internal suspend fun <T> WhiteNoiseAppState.readAccountWipeCleanup(read: AccountWipeCleanupJournal.() -> T): T =
    withContext(Dispatchers.IO) { accountWipeCleanupMutex.withLock { accountWipeCleanupJournal().read() } }

/** Records the private draft cleanup with the shared-file obligation, failing closed before native removal. */
internal suspend fun WhiteNoiseAppState.prepareAccountWipeCleanup(
    accountRef: String,
    shareAccount: String?,
    retireSession: Boolean,
): Boolean {
    if (!prepareSharedPlaintextWipe(accountRef, retireSession)) return false
    val recorded =
        withContext(NonCancellable + Dispatchers.IO) {
            accountWipeCleanupMutex.withLock {
                val journal = accountWipeCleanupJournal()
                val existing = journal.pendingFor(accountRef)
                val voicePending =
                    (existing?.voiceOnly == true && existing.removed) ||
                        existing?.voicePending == true ||
                        accountRef in unrecordedSignedOutVoiceCleanups
                // An earlier confirmed removal's cleanup stays owed through this wipe, whatever its outcome.
                val owed = journal.owesConfirmedCleanup(accountRef)
                val editorPending = existing?.editorPending == true || accountRef in unrecordedWipedEditorCleanups
                val fcmTokenDelete =
                    (owed && existing?.fcmTokenDelete != false) ||
                        (retireSession && accounts.none { it.label != accountRef && it.isSignedInSigningAccount() })
                val record =
                    AccountWipeCleanup(
                        accountRef,
                        shareAccount,
                        removed = owed,
                        editorPending = editorPending,
                        voicePending = voicePending,
                        fcmTokenDelete = fcmTokenDelete,
                    )
                journal.record(record).also { recorded ->
                    if (recorded) unrecordedAccountWipeRemovals -= accountRef
                    if (recorded) unrecordedSignedOutVoiceCleanups -= accountRef
                }
            }
        }
    if (!recorded) discardRejectedSharedPlaintextWipe(accountRef, retireSession)
    return recorded
}

/** Disarms both obligations when a definitive native outcome keeps the account, except an owed earlier cleanup. */
internal suspend fun WhiteNoiseAppState.discardRejectedAccountWipeCleanup(
    accountRef: String,
    retireSession: Boolean,
) {
    discardRejectedSharedPlaintextWipe(accountRef, retireSession)
    val discarded =
        withContext(NonCancellable + Dispatchers.IO) {
            accountWipeCleanupMutex.withLock {
                val journal = accountWipeCleanupJournal()
                val existing = journal.pendingFor(accountRef)
                val voicePending =
                    existing?.voicePending == true ||
                        (existing?.voiceOnly == true && existing.removed) ||
                        accountRef in unrecordedSignedOutVoiceCleanups
                // A confirmed earlier removal still owes its cleanup, so only an unconfirmed record is dropped.
                when {
                    journal.owesConfirmedCleanup(accountRef) -> true
                    voicePending ->
                        journal
                            .record(AccountWipeCleanup(accountRef, null, removed = true, voiceOnly = true))
                            .also { recorded ->
                                if (recorded) {
                                    unrecordedSignedOutVoiceCleanups -= accountRef
                                } else {
                                    unrecordedSignedOutVoiceCleanups += accountRef
                                }
                            }
                    else -> journal.finish(accountRef)
                }
            }
        }
    if (!discarded) appStateDebug { "could not disarm rejected account draft cleanup" }
}

/** Persists a voice-only retry obligation when plain sign-out fails to delete voice drafts. */
internal suspend fun WhiteNoiseAppState.recordSignedOutVoiceCleanup(account: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            if (existing != null && !existing.voiceOnly && existing.removed) return@withLock
            val record =
                existing?.takeUnless { it.voiceOnly }?.copy(voicePending = true)
                    ?: AccountWipeCleanup(account, shareAccount = null, removed = true, voiceOnly = true)
            if (journal.record(record)) {
                unrecordedSignedOutVoiceCleanups -= account
            } else {
                unrecordedSignedOutVoiceCleanups += account
            }
        }
    }
}

/** Persists an editor retry obligation when wipe fails to remove editor sessions or reconcile source leases. */
internal suspend fun WhiteNoiseAppState.recordWipedAccountEditorCleanup(account: String) {
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            val record =
                existing?.copy(removed = true, voiceOnly = false, editorPending = true)
                    ?: AccountWipeCleanup(account, shareAccount = null, removed = true, editorPending = true)
            if (journal.record(record)) {
                unrecordedWipedEditorCleanups -= account
            } else {
                unrecordedWipedEditorCleanups += account
            }
        }
    }
}

/**
 * Deletes the removed account's private state, including its scoped settings after confirmed native removal.
 * Reports success only once cleanup finishes and the record is dropped; otherwise the record stays for a retry. A call
 * that waited behind another finds the record already dropped and deletes nothing, so a retry queued before the
 * account signed in again cannot remove the new session's drafts. [stillCurrent] is checked under the lock, so a
 * confirmation from an account list that went stale while waiting deletes nothing.
 */
@Suppress("CyclomaticComplexMethod") // Serializes voice, share, editor, scoped settings and journal settlement.
internal suspend fun WhiteNoiseAppState.finishAccountWipeCleanup(
    cleanup: AccountWipeCleanup,
    shareFiles: PrivateShareFiles,
    stillCurrent: () -> Boolean = { true },
): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            if (!stillCurrent()) return@withLock false
            val journal = accountWipeCleanupJournal()
            val recorded = journal.pendingFor(cleanup.account)
            val unrecordedVoice = cleanup.voiceOnly && cleanup.account in unrecordedSignedOutVoiceCleanups
            val unrecordedEditor = cleanup.editorPending && cleanup.account in unrecordedWipedEditorCleanups
            val hasUnrecorded = unrecordedVoice || unrecordedEditor
            // A damaged record may hold a confirmed removal, so only a caller that confirms removal finishes it.
            val pending =
                recorded
                    ?: cleanup.takeIf { it.removed && (journal.hasRecord(cleanup.account) || hasUnrecorded) }
                    ?: return@withLock !journal.hasRecord(cleanup.account)
            val voiceOnlyAttempt = cleanup.voiceOnly || pending.voiceOnly
            val settlePendingVoiceOnly = voiceOnlyAttempt && !pending.voiceOnly && !cleanup.removed
            // Keep the confirmation, readable, for activation and later retries if this attempt fails. Removal is
            // already confirmed, so the deletes still run when that write fails and this process remembers it.
            if (cleanup.removed && recorded?.removed != true && !journal.record(pending.copy(removed = true))) {
                if (!pending.voiceOnly) unrecordedAccountWipeRemovals += cleanup.account
            }
            val voiceDrafts = VoiceDraftStore(appContext.noBackupFilesDir.resolve("voice-drafts"))
            val voice = runCatching { voiceDrafts.purgeAccount(cleanup.account) }.getOrDefault(false)
            val shares =
                cleanup.shareAccount
                    ?.takeIf { !voiceOnlyAttempt && it.isNotBlank() }
                    ?.let { account ->
                        runCatching { shareFiles.leases.releaseAccount(account) }.getOrDefault(false)
                    } ?: true
            val needsEditor =
                !voiceOnlyAttempt &&
                    (pending.editorPending || cleanup.account in unrecordedWipedEditorCleanups)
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
            val finished =
                when {
                    settlePendingVoiceOnly -> voice && journal.record(pending.copy(voicePending = false))
                    !editor || !scopedSettingsCleared || !fcmDeleteHandedOff -> false
                    else -> voice && shares && journal.finish(cleanup.account)
                }
            if (finished) {
                unrecordedSignedOutVoiceCleanups -= cleanup.account
                if (!settlePendingVoiceOnly) {
                    unrecordedAccountWipeRemovals -= cleanup.account
                    unrecordedWipedEditorCleanups -= cleanup.account
                }
            }
            finished
        }
    }

/**
 * Finishes a removed account's recorded private cleanup before a session for the same label opens. Signing the account
 * in again restores its label, so the account-list retry would skip it and the old private data would return.
 * Returns false while cleanup still cannot finish, keeping the session closed. A record whose native removal was never
 * confirmed is left to the account-list retry, so drafts recorded under an account that was never removed survive.
 * An unreadable record may hold a confirmed removal, so signing that label in finishes it as removed: the label's
 * drafts and shares are deleted, or the session stays closed while they cannot be, including while the label's
 * share identity cannot be recovered.
 */
internal suspend fun WhiteNoiseAppState.clearWipedDrafts(
    account: String,
    reportFailure: Boolean = true,
): Boolean {
    val (pending, unreadable) =
        readAccountWipeCleanup {
            resolveForActivation(
                account = account,
                unrecordedRemovals = unrecordedAccountWipeRemovals,
                unrecordedEditors = unrecordedWipedEditorCleanups,
                unrecordedVoices = unrecordedSignedOutVoiceCleanups,
            )
        }
    if (!unreadable && pending?.removed != true && pending?.voicePending != true) return true
    // Without the share identity the shares cannot be released, so the record and the closed session both stay.
    val cleanup =
        when {
            unreadable ->
                shareAccountOf(account)?.let {
                    AccountWipeCleanup(account, it, removed = true, editorPending = true, fcmTokenDelete = true)
                }
            pending?.removed == true -> pending
            else -> pending?.copy(voiceOnly = true)
        }
    val finished =
        cleanup != null &&
            runCatchingCancellable { finishAccountWipeCleanup(cleanup, PrivateShareFiles(appContext)) }
                .getOrDefault(false)
    if (!finished && reportFailure) presentAccountWipeCleanupFailure()
    return finished
}

/** The share identity of [account], derived from its label when the account list no longer has it. */
private suspend fun WhiteNoiseAppState.shareAccountOf(account: String): String? =
    accounts.firstOrNull { it.label == account }?.accountIdHex
        ?: runCatchingCancellable { resolveAccountIdHex(account) }.getOrNull()

/** Retries recorded cleanup for accounts a successful, still-current native list no longer has. */
internal fun WhiteNoiseAppState.retryAccountWipeCleanup(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    val present = accounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    val signedIn = accounts.filterNot(AccountSummaryFfi::signedOut).mapTo(mutableSetOf(), AccountSummaryFfi::label)
    mutationsScope.launch(Dispatchers.IO) {
        val pending =
            readAccountWipeCleanup {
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
                disk + memoryEditor + memoryVoice
            }
        val eligible =
            pending
                .filter { cleanup ->
                    when {
                        cleanup.voiceOnly -> cleanup.account !in signedIn
                        cleanup.account !in present -> true
                        else -> cleanup.voicePending && cleanup.account !in signedIn
                    }
                }.takeIf { it.isNotEmpty() } ?: return@launch
        val shareFiles = runCatching { PrivateShareFiles(appContext) }.getOrNull()
        val current = { accountListLifetime.isCurrent(accountListToken) }
        eligible.forEach { cleanup ->
            if (!current()) return@launch
            // A current list without the account confirms its removal; record that before deleting anything.
            val settled =
                when {
                    shareFiles == null -> false
                    cleanup.voiceOnly || cleanup.account !in present ->
                        finishAccountWipeCleanup(cleanup.copy(removed = true), shareFiles, current)
                    else -> finishAccountWipeCleanup(cleanup.copy(voiceOnly = true), shareFiles, current)
                }
            if (!settled) {
                appStateDebug { "account wipe cleanup retry failed" }
            }
        }
    }
}
