package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.Lud16Resolver
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.PerAccountConsentPreferences
import dev.ipf.whitenoise.android.media.clearInactivePlaybackAndCheckRemaining
import dev.ipf.whitenoise.android.media.discardSharedPlaintextWipe
import dev.ipf.whitenoise.android.media.publicJpegPreviewPreferences
import dev.ipf.whitenoise.android.media.recordSharedPlaintextWipe
import dev.ipf.whitenoise.android.media.remoteGiphyAutoLoadPreferences
import dev.ipf.whitenoise.android.media.wipeSessionAttachmentPlaintext
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.ui.conversation.media.clearRemoteGiphyPickerCaches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Builds the per-account public JPEG preview consent store on first access (#5663). */
internal fun WhiteNoiseAppState.createPublicJpegPreviewPreferences(): PerAccountConsentPreferences =
    publicJpegPreviewPreferences(appContext) { isLocalContactAccount(accounts, it) }

/** Builds the per-account remote GIPHY auto-load consent store on first access (#5663). */
internal fun WhiteNoiseAppState.createRemoteGiphyAutoLoadPreferences(): PerAccountConsentPreferences =
    remoteGiphyAutoLoadPreferences(appContext) { isLocalContactAccount(accounts, it) }

/** Fails closed before native deletion if Android cannot persist the share cleanup obligation. */
internal suspend fun WhiteNoiseAppState.prepareSharedPlaintextWipe(
    accountRef: String,
    retireSession: Boolean,
): Boolean {
    attachmentHandoffs.fenceAccount(accountRef)
    return runCatchingCancellable {
        recordSharedPlaintextWipe(appContext, accountRef, retireSession)
    }.getOrDefault(false)
}

/** Keeps the staged files when a definitive native outcome leaves the owning account intact. */
internal suspend fun WhiteNoiseAppState.discardRejectedSharedPlaintextWipe(
    accountRef: String,
    retireSession: Boolean,
) {
    val discarded =
        runCatchingCancellable {
            discardSharedPlaintextWipe(appContext, accountRef, retireSession)
        }.getOrDefault(false)
    if (!discarded) appStateDebug { "could not disarm rejected shared plaintext wipe" }
}

/**
 * Wipes the session plaintext caches. Only a destructive wipe also ends FileProvider access to
 * previously shared files, so ordinary sign-out and leaving a chat preserve active external readers.
 */
internal suspend fun WhiteNoiseAppState.wipeDecryptedMediaFromDisk(
    wipedAccountRef: String? = null,
    retireSession: Boolean = true,
    wipedShareAccount: String? = null,
    shareFiles: () -> PrivateShareFiles = { PrivateShareFiles(appContext) },
): WipeFailureItem? =
    withContext(NonCancellable + Dispatchers.IO) {
        var failed = false
        var retained = false
        val onFailure: (String, Throwable) -> Unit = { area, failure ->
            failed = true
            appStateDebug { "$area cleanup failed: ${failure.javaClass.simpleName}" }
        }
        // Revoke provider links before waiting on any plaintext writer or retiring the wipe record.
        if (wipedAccountRef != null) attachmentHandoffs.retireAccount(wipedAccountRef)
        // An inactive wipe owns the departing records and keyed copies, never an unclaimed camera or paste.
        val scope = if (retireSession) null else emptySet<String>()
        if (wipedAccountRef != null && !deleteDepartingOutgoingMedia(wipedAccountRef, originalsAtDeparture = scope)) {
            failed = true
        }
        if (retireSession) {
            Nip05Resolver.clearCache()
            Lud16Resolver.clearCache()
            clearRemoteGiphyPickerCaches()
            AttachmentCachePublication.onWipeStarted()
            try {
                val reportDiskFailure: (Throwable) -> Unit = { onFailure("disk media cache", it) }
                runCatching { clearMediaDiskCaches(reportDiskFailure) }.onFailure(reportDiskFailure)
                attachmentCollections.withJournaledOriginals { kept ->
                    wipeSessionAttachmentPlaintext(appContext.cacheDir, appContext.noBackupFilesDir, kept, onFailure)
                }
                if (wipedAccountRef == null) {
                    runCatching { forwardRequestPersistence.clear() }
                        .onFailure { onFailure("pending forward request", it) }
                }
            } finally {
                AttachmentCachePublication.onWipeFinished()
            }
        } else if (wipedAccountRef != null) {
            retained =
                runCatching {
                    attachmentCollections.withJournaledOriginals { kept ->
                        clearInactivePlaybackAndCheckRemaining(appContext.cacheDir, appContext.noBackupFilesDir, kept)
                    }
                }.onFailure { onFailure("unattributed media", it) }
                    .getOrDefault(true)
        }
        if (wipedAccountRef != null) {
            runCatching { check(displayAvatars.clearAccount(wipedAccountRef)) }
                .onFailure { onFailure("display avatar cache", it) }
            runCatching { forwardRequestPersistence.removeForAccount(wipedAccountRef) }
                .onFailure { onFailure("pending forward request", it) }
            wipeSharedPlaintext(appContext, wipedAccountRef, retireSession, onFailure)
            attachmentHandoffs.retireAccountAndAwait(wipedAccountRef, onFailure)
            val cleanup = AccountWipeCleanup(wipedAccountRef, wipedShareAccount, removed = true)
            if (!runCatching { finishAccountWipeCleanup(cleanup, shareFiles()) }.getOrDefault(false)) {
                failed = true
                appStateDebug { "account wipe cleanup failed" }
            }
        }
        val reasons =
            listOfNotNull(
                appContext.getString(R.string.wipe_media_cleanup_failed).takeIf { failed },
                appContext.getString(R.string.wipe_media_ownership_unknown).takeIf { retained },
            )
        reasons.takeIf { it.isNotEmpty() }?.let { WipeFailureItem(null, it.joinToString("\n")) }
    }

/** Outcome of removing a wiped account's photo-editor sessions and reconciling source leases. */
internal data class WipedAccountEditorCleanupResult(
    val sessionsRemoved: Boolean,
    val sourcesReconciled: Boolean,
    val failure: WipeFailureItem? = null,
) {
    val complete: Boolean get() = sessionsRemoved && sourcesReconciled
}

/**
 * Removes [wipedRef]'s photo-editor sessions and reconciles remaining source leases on the caller's thread. When no
 * lease is left, it also deletes the source payloads and retires their keys.
 */
internal fun WhiteNoiseAppState.purgeWipedAccountEditorState(wipedRef: String): WipedAccountEditorCleanupResult {
    var sessionsRemoved = false
    var sourcesReconciled = false
    runCatching {
        sessionsRemoved = editorSessionStore.removeAccount(wipedRef)
        if (sessionsRemoved) {
            val reconciled = editorSessionStore.sourceLeaseReferenceCounts()?.let(editorSourceStore::reconcile)
            sourcesReconciled = reconciled != null && editorSourceStore.clearIfUnused()
        }
    }.onFailure {
        appStateDebug(it) { "editor purge failed after wipe: ${it.readableMessage()}" }
    }
    return WipedAccountEditorCleanupResult(sessionsRemoved, sourcesReconciled)
}

/** Drops the removed profile’s preview consent and key reminder, and releases its editor leases. */
internal suspend fun WhiteNoiseAppState.purgeWipedAccountSources(
    wipedRef: String,
    wipedShareAccount: String?,
): WipedAccountEditorCleanupResult {
    wipedShareAccount?.let { id ->
        publicJpegPreviewPreferences.removeAccount(id)
        remoteGiphyAutoLoadPreferences.removeAccount(id)
        forgetWipedAccountLeftovers(id)
        publicJpegPreviewLoader.clearPixels(id)
    }
    dev.ipf.whitenoise.android.media.RemoteGiphyAutoLoadSession
        .clearAccount(wipedRef)
    val result = withContext(NonCancellable + Dispatchers.IO) { purgeWipedAccountEditorState(wipedRef) }
    if (!result.complete) {
        recordWipedAccountEditorCleanup(wipedRef)
        return result.copy(failure = WipeFailureItem(null, appContext.getString(R.string.wipe_media_cleanup_failed)))
    }
    return result
}

/** Retains per-account remote preview consent for surviving accounts and drops removed accounts' pixels. */
internal fun WhiteNoiseAppState.retainRemotePreviewConsent(survivingAccounts: Collection<AccountSummaryFfi>) {
    val retainedIds = survivingAccounts.map { it.accountIdHex }
    publicJpegPreviewPreferences.retainAccounts(retainedIds).forEach(publicJpegPreviewLoader::clearPixels)
    remoteGiphyAutoLoadPreferences.retainAccounts(retainedIds)
}

/** Whether received remote GIPHY links may auto-load for [accountRef] under opt-in and image download rules. */
internal fun WhiteNoiseAppState.shouldAutoDownloadRemoteGiphy(accountRef: String?): Boolean {
    val accountId = accounts.firstOrNull { it.label == accountRef }?.accountIdHex ?: return false
    return remoteGiphyAutoLoadPreferences.enabled(accountId) &&
        shouldAutoDownloadMedia(MediaAutoDownloadType.Image)
}

/** Signs out the departing profile's avatar cache alongside the existing media cleanup. */
internal suspend fun WhiteNoiseAppState.wipeSignedOutMedia(accountRef: String): Boolean {
    var avatarFailed = false
    withContext(NonCancellable + Dispatchers.IO) {
        runCatching {
            if (accounts.any { it.label != accountRef && !it.signedOut }) {
                check(displayAvatars.clearAccount(accountRef))
            } else {
                displayAvatars.clearAll()
            }
        }.onFailure { failure ->
            avatarFailed = true
            appStateDebug { "display avatar cleanup failed: ${failure.javaClass.simpleName}" }
        }
    }
    val handoffsCleared = attachmentHandoffs.retireAccountAndAwait(accountRef)
    val outgoingCleared = withContext(NonCancellable + Dispatchers.IO) { deleteDepartingOutgoingMedia(accountRef) }
    val mediaWiped = wipeDecryptedMediaFromDisk() == null
    return !avatarFailed && handoffsCleared && outgoingCleared && mediaWiped
}

/** Replays deferred derivative cleanup only for a successful, still-current native inventory. */
internal fun WhiteNoiseAppState.scheduleDisplayAvatarAccountReconciliation(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    val active = accounts.filterNot(AccountSummaryFfi::signedOut).mapTo(mutableSetOf(), AccountSummaryFfi::label)
    mutationsScope.launch(Dispatchers.IO) {
        runCatchingCancellable {
            displayAvatars.retainAccounts(active) { retire ->
                accountListLifetime.runIfCurrent(accountListToken, retire)
            }
        }.onFailure {
            appStateDebug { "display avatar account reconciliation failed: ${it.javaClass.simpleName}" }
        }
    }
}
