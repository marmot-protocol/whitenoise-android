package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.deleteUnkeptOriginals
import dev.ipf.whitenoise.android.media.retireSharedPlaintextWrites
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/** An empty best-effort native inventory can clear diagnostics but cannot authorize a whole outgoing-media sweep. */
internal fun WhiteNoiseAppState.clearLastAccountDeviceResidueForInventory(accountListToken: Long?): Boolean =
    accountListToken != null &&
        accountListLifetime.isCurrent(accountListToken) &&
        clearLastAccountDeviceResidue(appContext) &&
        accountListLifetime.isCurrent(accountListToken)

/**
 * Deletes a leaving account's collection records and waits for it, then its collection copies and every camera or
 * paste file no surviving account's record names. [includeLegacyCache] also sweeps older builds' cache folders, for
 * an account whose session is retired. A replay passes [originalsAtDeparture] to exclude files created after that
 * session ended. [delete] empties one folder on the journal thread. False when anything may remain, so the saved
 * obligation is kept. Blocks on the journal, so call it from I/O. Safe to repeat.
 */
internal suspend fun WhiteNoiseAppState.deleteDepartingOutgoingMedia(
    accountRef: String,
    includeLegacyCache: Boolean = false,
    originalsAtDeparture: Set<String>? = null,
    delete: (File, Set<String>, Set<String>?) -> Boolean = ::deleteUnkeptOriginals,
): Boolean {
    retireSharedPlaintextWrites(accountRef)
    return attemptResidueCleanup("outgoing media") {
        val records = attachmentCollections.forgetAccount(accountRef).get()
        val prefix = sharedPlaintextPrefix(appContext, accountRef)
        val copies = CollectionDraftSourceFiles(appContext).deleteOwnedBy(prefix)
        val noBackup = appContext.noBackupFilesDir
        // An inactive account's removal keeps and reports older builds' cache folders, which name no owner.
        val directories =
            if (includeLegacyCache) {
                OutgoingMediaDirs.originals(appContext.cacheDir, noBackup).map { it.second }
            } else {
                listOf(OutgoingMediaDirs.camera(noBackup), OutgoingMediaDirs.composerPaste(noBackup))
            }
        val originals =
            attachmentCollections.withJournaledOriginals { named ->
                val kept = checkNotNull(named) { "outgoing media ownership unknown" }
                directories
                    .map { directory ->
                        val scope = directory.originalKeyPrefix()
                        val eligible =
                            originalsAtDeparture
                                ?.filter { it.startsWith(scope) }
                                ?.mapTo(mutableSetOf()) { it.removePrefix(scope) }
                        delete(directory, kept, eligible)
                    }.all { it }
            }
        check(records && copies && originals) { "outgoing media cleanup incomplete" }
    }
}

/** An inactive wipe inherits a shared-folder snapshot only from a confirmed session departure. */
internal fun WhiteNoiseAppState.originalsForWipe(
    existing: AccountWipeCleanup?,
    owed: Boolean,
    retireSession: Boolean,
    prepared: AccountWipeCleanup,
): Set<String>? =
    when {
        !prepared.retiresSession -> emptySet()
        owed || !retireSession -> existing?.outgoingOriginalsAtDeparture.orEmpty()
        else -> runCatching { outgoingOriginalsAtDeparture() }.getOrNull()
    }

/** Captures the names that could be unattributed at departure, including old-version camera and paste folders. */
internal fun WhiteNoiseAppState.outgoingOriginalsAtDeparture(): Set<String> =
    OutgoingMediaDirs
        .originals(appContext.cacheDir, appContext.noBackupFilesDir)
        .flatMapTo(mutableSetOf()) { (_, directory) ->
            val prefix = directory.originalKeyPrefix()
            directory.originalEntries().map { prefix + it }
        }

/** Qualifies a basename so a legacy file cannot authorize deletion of a new durable file with the same name. */
private fun File.originalKeyPrefix(): String = "${parentFile?.name}/$name/"

/** An uninspectable folder must not broaden a later cleanup. */
private fun File.originalEntries(): List<String> {
    if (Files.notExists(toPath())) return emptyList()
    return checkNotNull(list()) { "outgoing media directory unreadable" }.asList()
}

/** Whether this cleanup belongs to a retired session. A pending sign-out cannot widen a destructive wipe. */
internal val AccountWipeCleanup.retiresSession: Boolean
    get() = sessionRetired || voiceOnly || voicePending

/**
 * Saves the plain sign-out obligation (voice drafts and outgoing media) before native sign-out, so a restart that
 * finds a native signed-out row still finishes it. A native sign-out confirmation also authorizes cleanup. False when
 * no record a restart can read was committed, so native sign-out must not be called.
 */
internal suspend fun WhiteNoiseAppState.prepareSignOutCleanup(account: String): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            // An unreadable record may hold a confirmed removal, which signing in finishes; leave it in place.
            if (existing == null && journal.hasRecord(account)) return@withLock false
            if (existing?.voiceOnly == true && existing.removed) return@withLock true
            val originals = runCatching { outgoingOriginalsAtDeparture() }.getOrNull() ?: return@withLock false
            val intent =
                existing?.copy(signOutPending = !existing.voiceOnly)
                    ?: AccountWipeCleanup(account, shareAccount = null, voiceOnly = true)
            journal.record(intent.copy(outgoingOriginalsAtDeparture = originals))
        }
    }

/** Settles the saved sign-out obligation once its cleanup ran; an incomplete one is kept as confirmed for a retry. */
internal suspend fun WhiteNoiseAppState.settleSignOutCleanup(
    account: String,
    cleared: Boolean,
) {
    if (!cleared) {
        recordSignedOutVoiceCleanup(account)
        return
    }
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account) ?: return@withLock
            val settled =
                if (existing.voiceOnly) {
                    journal.finish(account)
                } else {
                    journal.record(existing.copy(voicePending = false, signOutPending = false))
                }
            if (settled) unrecordedSignedOutVoiceCleanups -= account
        }
    }
}

/**
 * Saves the sign-out obligation and records the pending push disable before native sign-out. Returns whether the
 * disable was recorded, or null when the obligation could not be saved and sign-out must stop.
 */
internal suspend fun WhiteNoiseAppState.prepareSignOutAndPushDisable(
    account: String,
    storageDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    recordDisable: () -> Boolean,
): Boolean? {
    if (!prepareSignOutCleanup(account)) return null
    return withContext(storageDispatcher) { runCatching(recordDisable).getOrDefault(false) }
}

/** Whether [account] owes activation-time wipe or interrupted sign-out cleanup before opening. */
internal fun WhiteNoiseAppState.needsActivationWipeCleanup(
    account: String,
    pending: AccountWipeCleanup?,
    unreadable: Boolean,
): Boolean {
    val signingOut = pending?.voiceOnly == true || pending?.signOutPending == true
    val interruptedSignOut = signingOut && accounts.any { it.label == account && it.signedOut }
    val pendingRecord = pending?.removed == true || pending?.voicePending == true
    return unreadable || pendingRecord || interruptedSignOut
}

/** Resolves the activation-time wipe record for [account], or null when an unreadable record lacks a share identity. */
internal suspend fun WhiteNoiseAppState.buildActivationWipeCleanup(
    account: String,
    pending: AccountWipeCleanup?,
    unreadable: Boolean,
): AccountWipeCleanup? =
    when {
        unreadable ->
            shareAccountOf(account)?.let {
                AccountWipeCleanup(
                    account,
                    it,
                    removed = true,
                    reconstructed = true,
                    editorPending = true,
                    fcmTokenDelete = true,
                )
            }
        pending?.removed == true -> pending
        else -> pending?.copy(voiceOnly = true)
    }
