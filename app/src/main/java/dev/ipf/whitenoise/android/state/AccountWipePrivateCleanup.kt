package dev.ipf.whitenoise.android.state

import android.util.AtomicFile
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.notifications.recordPendingFcmTokenDelete
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

internal class AccountWipeCleanupPending : IllegalStateException("Removed account cleanup is still pending")

/** App-private drafts, editor state and contact details a departing account leaves behind. */
internal data class AccountWipeCleanup(
    val account: String,
    val shareAccount: String?,
    /** A removal obligation, including conservative voice, share and editor cleanup after journal damage. */
    val removed: Boolean = false,
    /** Plain sign-out retires only voice drafts and outgoing media, preserving retained shares and editor data. */
    val voiceOnly: Boolean = false,
    /** Wiped photo-editor sessions and source leases still require removal and reconciliation. */
    val editorPending: Boolean = false,
    /** An earlier plain sign-out still owes voice-draft and media deletion even if this wipe fails or crashes. */
    val voicePending: Boolean = false,
    /**
     * A plain sign-out was asked for but not confirmed. It deletes nothing until the account is signed out, so a
     * refused sign-out keeps its drafts and queued photos.
     */
    val signOutPending: Boolean = false,
    /** Last-signer wipe still owes durable FCM token invalidation once native removal commits (#5129). */
    val fcmTokenDelete: Boolean = false,
    /** Wipe still owes last-account device-wide diagnostics and notification-emoji cleanup (#5398). */
    val deviceResiduePending: Boolean = false,
    /** Account-private cleanup already finished; only [deviceResiduePending] remains in this record (#5398). */
    val deviceResidueOnly: Boolean = false,
    /** The wiped account held the session, so a restart must also sweep older builds' cache camera and paste files. */
    val sessionRetired: Boolean = false,
    /** A replay can sweep only unattributed camera and paste files that were present when departure began. */
    val outgoingOriginalsAtDeparture: Set<String> = emptySet(),
    /** Wiped contact nicknames, notes, picture records, picture files and agent marks still require removal. */
    val contactPending: Boolean = false,
    /** Activation recovered the share identity but could not verify that removal committed. */
    val reconstructed: Boolean = false,
) {
    /** Only a confirmed wipe or sign-out can retire a queued collection and its source files. */
    val departureConfirmed: Boolean get() = removed && !reconstructed
}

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
    private val index: AccountWipeJournalIndex? = null,
) {
    /** Commits the account identifiers under a hashed filename and confirms the readback. */
    @Suppress("TooGenericExceptionCaught") // Release AtomicFile's temporary output on any failed write.
    fun record(cleanup: AccountWipeCleanup): Boolean {
        val file = fileFor(cleanup.account)
        index?.markPending(file.baseFile.name)
        val recorded =
            runCatching {
                check(directory.isDirectory || directory.mkdirs())
                val data =
                    JSONObject()
                        .put("account", cleanup.account)
                        .put("shareAccount", cleanup.shareAccount ?: JSONObject.NULL)
                        .put("removed", cleanup.removed)
                        .put("departureConfirmed", cleanup.departureConfirmed)
                        .put("reconstructed", cleanup.reconstructed)
                        .put("voiceOnly", cleanup.voiceOnly)
                        .put("editorPending", cleanup.editorPending)
                        .put("voicePending", cleanup.voicePending)
                        .put("signOutPending", cleanup.signOutPending)
                        .put("fcmTokenDelete", cleanup.fcmTokenDelete)
                        .put("deviceResiduePending", cleanup.deviceResiduePending)
                        .put("deviceResidueOnly", cleanup.deviceResidueOnly)
                        .put("sessionRetired", cleanup.sessionRetired)
                        .put("outgoingOriginalsAtDeparture", JSONArray(cleanup.outgoingOriginalsAtDeparture.sorted()))
                        .put("contactPending", cleanup.contactPending)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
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
        if (!recorded) index?.invalidate()
        return recorded
    }

    /**
     * Reads every committed record and reports whether any `.json`/`.json.bak` file could not be read or validated.
     * Returns null when the journal directory exists but cannot be listed (#5129).
     */
    fun scan(): AccountWipeJournalScan? {
        val records = listJournalRecordNames() ?: return null
        val entries = ArrayList<AccountWipeCleanup>(records.size)
        val unreadable = mutableSetOf<String>()
        for (name in records) {
            val entry = read(name)
            if (entry != null) entries += entry else unreadable += unreadableFingerprint(name)
        }
        return AccountWipeJournalScan(entries, unreadable)
    }

    /** Lists distinct `.json` record filenames and updates [index] atomically; returns null on list failure. */
    private fun listJournalRecordNames(): List<String>? =
        if (!directory.exists()) {
            index?.seed(emptyList())
            emptyList()
        } else {
            val names = directory.list()
            if (names == null) {
                index?.invalidate()
                null
            } else {
                names
                    .map { it.removeSuffix(".bak") }
                    .filter { it.endsWith(".json") }
                    .distinct()
                    .also { index?.seed(it) }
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
    fun pending(): List<AccountWipeCleanup> = listJournalRecordNames().orEmpty().mapNotNull(::read)

    /** The unfinished cleanup recorded for [account], or null when none is committed. */
    fun pendingFor(account: String): AccountWipeCleanup? = read(fileFor(account).baseFile.name)

    /** Resolves [account]'s journal entry with in-process fallbacks when disk writes previously failed. */
    fun resolveForActivation(
        account: String,
        unrecordedRemovals: Set<String>,
        unrecordedEditors: Set<String>,
        unrecordedVoices: Set<String>,
    ): Pair<AccountWipeCleanup?, Boolean> {
        if (index != null && !index.isSeeded()) listJournalRecordNames()
        val pending = runCatching { pendingFor(account) }.getOrNull()
        val confirmed =
            when {
                pending != null ->
                    pending.copy(
                        removed = pending.removed || account in unrecordedRemovals,
                        reconstructed = pending.reconstructed && account !in unrecordedRemovals,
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
    fun finish(account: String): Boolean {
        val file = fileFor(account)
        val finished =
            runCatching {
                val backup = File(file.baseFile.path + ".bak")
                file.delete()
                Files.notExists(file.baseFile.toPath()) && Files.notExists(backup.toPath())
            }.getOrDefault(false)
        if (finished) index?.markFinished(file.baseFile.name) else index?.invalidate()
        return finished
    }

    /** Rejects missing or damaged records and any contents that disagree with their hashed identity. */
    private fun read(name: String): AccountWipeCleanup? =
        runCatching {
            val value = JSONObject(String(AtomicFile(File(directory, name)).readFully(), Charsets.UTF_8))
            val originals = value.optJSONArray("outgoingOriginalsAtDeparture")
            val cleanup =
                AccountWipeCleanup(
                    account = value.getString("account"),
                    shareAccount = value.optString("shareAccount").takeUnless { value.isNull("shareAccount") },
                    removed = value.hasRemovalObligation(),
                    reconstructed = value.optBoolean("reconstructed"),
                    voiceOnly = value.optBoolean("voiceOnly", false),
                    editorPending = value.optBoolean("editorPending", false),
                    voicePending = value.optBoolean("voicePending", false),
                    signOutPending = value.optBoolean("signOutPending", false),
                    fcmTokenDelete = value.optBoolean("fcmTokenDelete", false),
                    deviceResiduePending = value.optBoolean("deviceResiduePending", false),
                    deviceResidueOnly = value.optBoolean("deviceResidueOnly", false),
                    sessionRetired = value.optBoolean("sessionRetired", false),
                    outgoingOriginalsAtDeparture =
                        originals
                            ?.let { names -> (0 until names.length()).mapTo(mutableSetOf(), names::getString) }
                            .orEmpty(),
                    contactPending = value.optBoolean("contactPending", false),
                )
            check(fileFor(cleanup.account).baseFile.name == name)
            cleanup
        }.getOrNull()

    /**
     * Older FCM settlement could set removed after a list omission. A legacy wipe therefore needs a fresh
     * absence check. Plain sign-outs and residue-only records never owed that token handoff.
     */
    private fun JSONObject.hasRemovalObligation(): Boolean =
        optBoolean("removed") &&
            (
                optBoolean("departureConfirmed") ||
                    optBoolean("reconstructed") ||
                    optBoolean("voiceOnly") ||
                    optBoolean("deviceResidueOnly")
            )

    private fun fileFor(account: String): AtomicFile = AtomicFile(File(directory, accountWipeJournalFileName(account)))
}

/** Serializes the wipe's own cleanup with the account-list retry so neither deletes under the other. */
internal val accountWipeCleanupMutex = Mutex()

/** Confirmed removals whose journal update failed, still treated as removed by this process. */
internal val unrecordedAccountWipeRemovals: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** Plain sign-out voice cleanups whose journal write failed. */
internal val unrecordedSignedOutVoiceCleanups: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** Wiped editor cleanups whose journal write failed. */
internal val unrecordedWipedEditorCleanups: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** Last-account device-residue cleanups whose journal write failed. */
internal val unrecordedDeviceResidueCleanups: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** Returns the wipe-cleanup journal bound to this app state's in-memory presence index. */
internal fun WhiteNoiseAppState.accountWipeCleanupJournal(): AccountWipeCleanupJournal =
    AccountWipeCleanupJournal(appContext.noBackupFilesDir.resolve("account-wipe-cleanup"), wipeJournalIndex)

/** Whether an earlier confirmed removal of [account] still owes its cleanup. Call under the cleanup lock. */
private fun AccountWipeCleanupJournal.owesConfirmedCleanup(account: String): Boolean {
    val existing = pendingFor(account)
    return account in unrecordedAccountWipeRemovals || (existing?.departureConfirmed == true && !existing.voiceOnly)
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
    evictWipedAccountSwitchCaches(accountRef)
    val recorded =
        withContext(NonCancellable + Dispatchers.IO) {
            accountWipeCleanupMutex.withLock {
                val journal = accountWipeCleanupJournal()
                val existing = journal.pendingFor(accountRef)
                val owed = journal.owesConfirmedCleanup(accountRef)
                val fcmTokenDelete =
                    (owed && existing?.fcmTokenDelete != false) ||
                        (retireSession && accounts.none { it.label != accountRef && it.isSignedInSigningAccount() })
                val record =
                    buildPreparedAccountWipeCleanup(
                        existing = existing,
                        accountRef = accountRef,
                        shareAccount = shareAccount,
                        owed = owed,
                        signedOut = accounts.any { it.label == accountRef && it.signedOut },
                    ).copy(
                        fcmTokenDelete = fcmTokenDelete,
                        // Only a confirmed prior removal can carry session-wide cleanup into an inactive wipe.
                        sessionRetired = retireSession || (owed && existing?.sessionRetired == true),
                    )
                val originals = originalsForWipe(existing, owed, retireSession, record) ?: return@withLock false
                journal.record(record.copy(outgoingOriginalsAtDeparture = originals)).also { recorded ->
                    if (recorded) {
                        unrecordedAccountWipeRemovals -= accountRef
                        unrecordedSignedOutVoiceCleanups -= accountRef
                        unrecordedDeviceResidueCleanups -= accountRef
                    }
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
                    !voicePending && existing?.signOutPending == true ->
                        journal.record(
                            AccountWipeCleanup(
                                accountRef,
                                null,
                                voiceOnly = true,
                                outgoingOriginalsAtDeparture = existing.outgoingOriginalsAtDeparture,
                            ),
                        )
                    voicePending ->
                        journal
                            .record(
                                AccountWipeCleanup(
                                    accountRef,
                                    null,
                                    removed = true,
                                    voiceOnly = true,
                                    outgoingOriginalsAtDeparture = existing?.outgoingOriginalsAtDeparture.orEmpty(),
                                ),
                            ).also { recorded ->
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
            if (existing != null && !existing.voiceOnly && existing.departureConfirmed) return@withLock
            val record =
                when {
                    existing == null ->
                        AccountWipeCleanup(account, shareAccount = null, removed = true, voiceOnly = true)
                    existing.voiceOnly -> existing.copy(removed = true)
                    else -> existing.copy(voicePending = true, signOutPending = false)
                }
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
                existing?.copy(
                    removed = true,
                    reconstructed = false,
                    voiceOnly = false,
                    editorPending = true,
                    deviceResidueOnly = false,
                ) ?: AccountWipeCleanup(account, shareAccount = null, removed = true, editorPending = true)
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
 * confirmation from an account list that went stale while waiting deletes nothing. [accountListToken] fences a
 * confirmed-empty inventory through the device-wide outgoing-media delete.
 */
@Suppress("CyclomaticComplexMethod") // Serializes private cleanup, device residue and journal settlement.
internal suspend fun WhiteNoiseAppState.finishAccountWipeCleanup(
    cleanup: AccountWipeCleanup,
    shareFiles: PrivateShareFiles,
    deviceEmpty: Boolean? = null,
    accountListToken: Long? = null,
    stillCurrent: () -> Boolean = { true },
): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            if (!stillCurrent()) return@withLock false
            val journal = accountWipeCleanupJournal()
            val recorded = journal.pendingFor(cleanup.account)
            if (recorded == null && cleanup.isOnlyDeviceResidue() && journal.hasRecord(cleanup.account)) {
                return@withLock false
            }
            val unrecordedVoice = cleanup.voiceOnly && cleanup.account in unrecordedSignedOutVoiceCleanups
            val unrecordedEditor = cleanup.editorPending && cleanup.account in unrecordedWipedEditorCleanups
            val unrecordedDeviceResidue = cleanup.account in unrecordedDeviceResidueCleanups
            val hasUnrecorded = unrecordedVoice || unrecordedEditor || unrecordedDeviceResidue
            // A damaged record can also require conservative voice, editor and share cleanup on activation.
            val pending =
                recorded
                    ?: cleanup.takeIf { it.removed && (journal.hasRecord(cleanup.account) || hasUnrecorded) }
                    ?: return@withLock !journal.hasRecord(cleanup.account)
            val voiceOnlyAttempt = cleanup.voiceOnly || pending.voiceOnly
            val settlePendingVoiceOnly = voiceOnlyAttempt && !pending.voiceOnly && !cleanup.removed
            // Carry the distinction through failed cleanup and a second process restart. Never turn a failed
            // write of a reconstructed record into in-memory proof of removal.
            val confirmation = pending.copy(removed = true, reconstructed = cleanup.reconstructed)
            if (cleanup.removed && recorded?.departureConfirmed != true && !journal.record(confirmation)) {
                if (!pending.voiceOnly && cleanup.departureConfirmed) unrecordedAccountWipeRemovals += cleanup.account
            }
            val fcmDeleteHandedOff =
                settlePendingVoiceOnly ||
                    !pending.fcmTokenDelete ||
                    withContext(notificationDelivery.pushWakeStorageDispatcher) {
                        runCatching { notificationDelivery.pushTokenStore.recordPendingFcmTokenDelete() }
                            .getOrDefault(false)
                    }
            val voiceDrafts = VoiceDraftStore(appContext.noBackupFilesDir.resolve("voice-drafts"))
            val accountPrivateDone =
                pending.isOnlyDeviceResidue() ||
                    (
                        runAccountPrivateCleanupSteps(
                            cleanup = cleanup,
                            pending = pending.copy(editorPending = pending.editorPending || unrecordedEditor),
                            voiceDrafts = voiceDrafts,
                            shareFiles = shareFiles,
                            voiceOnlyAttempt = voiceOnlyAttempt,
                            settlePendingVoiceOnly = settlePendingVoiceOnly,
                        ) &&
                            fcmDeleteHandedOff
                    )
            val needsDeviceResidue =
                !voiceOnlyAttempt && (pending.deviceResiduePending || unrecordedDeviceResidue)
            settleAccountWipeJournal(
                journal = journal,
                cleanup = cleanup,
                pending = pending,
                settlePendingVoiceOnly = settlePendingVoiceOnly,
                accountPrivateDone = accountPrivateDone,
                needsDeviceResidue = needsDeviceResidue,
                deviceEmpty = deviceEmpty,
                accountListToken = accountListToken,
            )
        }
    }

/**
 * Finishes a removed account's recorded private cleanup before a session for the same label opens. Signing the account
 * in again restores its label, so the account-list retry would skip it and the old private data would return.
 * Returns false while cleanup still cannot finish, keeping the session closed. A record whose native removal was never
 * confirmed is left to the account-list retry, so drafts recorded under an account that was never removed survive.
 * An unreadable record may hold a confirmed removal, so signing that label in finishes it as removed: the label's
 * drafts and shares are deleted, or the session stays closed while they cannot be, including while the label's
 * share identity cannot be recovered. It is no proof of native removal, so contact details are never deleted from it.
 */
internal suspend fun WhiteNoiseAppState.clearWipedDrafts(
    account: String,
    reportFailure: Boolean = true,
): Boolean {
    if (wipeJournalIndex.isKnownAbsent(account) && !hasUnrecordedActivationCleanup(account)) return true
    val (pending, unreadable) =
        readAccountWipeCleanup {
            resolveForActivation(
                account = account,
                unrecordedRemovals = unrecordedAccountWipeRemovals,
                unrecordedEditors = unrecordedWipedEditorCleanups,
                unrecordedVoices = unrecordedSignedOutVoiceCleanups,
            )
        }
    val needsCleanup = needsActivationWipeCleanup(account, pending, unreadable)
    return if (!needsCleanup) {
        true
    } else {
        // Without the share identity the shares cannot be released, so the record and the closed session both stay.
        val cleanup = buildActivationWipeCleanup(account, pending, unreadable)
        val finished =
            cleanup != null &&
                runCatchingCancellable {
                    finishAccountWipeCleanup(cleanup, PrivateShareFiles(appContext), deviceEmpty = false)
                }.getOrDefault(false)
        if (!finished && reportFailure) presentAccountWipeCleanupFailure()
        finished
    }
}

/** The share identity of [account], derived from its label when the account list no longer has it. */
internal suspend fun WhiteNoiseAppState.shareAccountOf(account: String): String? =
    accounts.firstOrNull { it.label == account }?.accountIdHex
        ?: runCatchingCancellable { resolveAccountIdHex(account) }.getOrNull()

/** Retries confirmed removals and sign-outs. An omitted account alone cannot establish a removal. */
internal fun WhiteNoiseAppState.retryAccountWipeCleanup(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
): Job {
    val present = accounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    val signedIn = accounts.filterNot(AccountSummaryFfi::signedOut).mapTo(mutableSetOf(), AccountSummaryFfi::label)
    return mutationsScope.launch(Dispatchers.IO) {
        val eligible =
            readAccountWipeCleanup { pendingAccountWipeRetryEntries() }
                .filter { cleanup -> isRetryEligible(cleanup, present, signedIn) }
                .takeIf { it.isNotEmpty() } ?: return@launch
        val shareFiles = runCatching { PrivateShareFiles(appContext) }.getOrNull()
        val current = { accountListLifetime.isCurrent(accountListToken) }
        eligible.forEach { cleanup ->
            if (!current()) return@launch
            // Persist the independently confirmed departure before deleting any account-owned files.
            val settled =
                when {
                    shareFiles == null -> false
                    cleanup.voiceOnly || cleanup.account !in present ->
                        finishAccountWipeCleanup(
                            cleanup.copy(removed = true, reconstructed = false),
                            shareFiles,
                            // A single absent label confirms only its own removal. Leave device residue to
                            // inventory reconciliation when this recovery first confirms a last-account wipe.
                            deviceEmpty = accounts.isEmpty().takeIf { !it || cleanup.departureConfirmed },
                            accountListToken = accountListToken,
                            stillCurrent = current,
                        )
                    else ->
                        finishAccountWipeCleanup(
                            cleanup.copy(voiceOnly = true),
                            shareFiles,
                            stillCurrent = current,
                        )
                }
            if (!settled) {
                appStateDebug { "account wipe cleanup retry failed" }
            }
        }
    }
}
