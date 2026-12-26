package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.deleteUnkeptOriginals
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Deletes a leaving account's collection records and waits for it, then its collection copies and every camera or
 * paste file no surviving account's record names. False when anything may remain, so the saved obligation is kept.
 * Blocks on the journal, so call it from I/O. Safe to repeat.
 */
internal fun WhiteNoiseAppState.deleteDepartingOutgoingMedia(accountRef: String): Boolean =
    attemptResidueCleanup("outgoing media") {
        val records = attachmentCollections.forgetAccount(accountRef).get()
        val prefix = sharedPlaintextPrefix(appContext, accountRef)
        val copies = CollectionDraftSourceFiles(appContext).deleteOwnedBy(prefix)
        val kept = checkNotNull(attachmentCollections.journaledOriginals()) { "outgoing media ownership unknown" }
        val noBackup = appContext.noBackupFilesDir
        // Older builds' cache folders stay with the session wipe: an inactive account's removal keeps and reports them.
        val originals =
            listOf(OutgoingMediaDirs.camera(noBackup), OutgoingMediaDirs.composerPaste(noBackup))
                .map { deleteUnkeptOriginals(it, kept) }
        check(records && copies && originals.all { it }) { "outgoing media cleanup incomplete" }
    }

/**
 * Saves the plain sign-out obligation (voice drafts and outgoing media) before native sign-out, so a restart that
 * finds the account signed out or gone still finishes it. Unconfirmed, it never runs for a signed-in account. False
 * when no record a restart can read was committed, so native sign-out must not be called.
 */
internal suspend fun WhiteNoiseAppState.prepareSignOutCleanup(account: String): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        accountWipeCleanupMutex.withLock {
            val journal = accountWipeCleanupJournal()
            val existing = journal.pendingFor(account)
            when {
                // An unreadable record may hold a confirmed removal, which signing in finishes; leave it in place.
                existing == null && journal.hasRecord(account) -> false
                existing == null -> journal.record(AccountWipeCleanup(account, shareAccount = null, voiceOnly = true))
                existing.voiceOnly -> true
                else -> journal.record(existing.copy(signOutPending = true))
            }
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
                AccountWipeCleanup(account, it, removed = true, editorPending = true, fcmTokenDelete = true)
            }
        pending?.removed == true -> pending
        else -> pending?.copy(voiceOnly = true)
    }
