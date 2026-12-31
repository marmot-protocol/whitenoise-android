package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.shouldAcceptMediaUploadForAccount

/** Waits for Cancel and for the old runner to yield a paused collection to this session. */
internal suspend fun WhiteNoiseAppState.awaitPausedCollectionForResume(
    operationId: String,
    sessionEpoch: Long,
): AttachmentCollectionOperation? {
    val registry = attachmentCollections
    registry.cancellations.awaitRecording(operationId)
    return registry.runners.withLock(operationId) {
        registry.operations.value[operationId]?.takeIf { it.paused && stillOwnsPausedCollection(it, sessionEpoch) }
    }
}

/** A token answer or PDF consent can arrive after this collection or account session changes. */
internal fun WhiteNoiseAppState.stillOwnsPausedCollection(
    paused: AttachmentCollectionOperation,
    sessionEpoch: Long,
): Boolean =
    shouldAcceptMediaUploadForAccount(paused.accountRef, sessionEpoch, activeAccountRef, mediaUploadSessionEpoch()) &&
        attachmentCollections.operations.value[paused.id] == paused

/** Finishes draft cleanup after token reconciliation and starts the runner for an active collection. */
internal suspend fun ConversationMediaSender.driveAfterCollectionReconciliation(
    resumed: AttachmentCollectionOperation,
    sessionEpoch: Long,
    skipped: Int,
    keepPdfMetadata: Set<Uri>,
) {
    if (resumed.needsStoredDraftCleanup) appState.finishCollectionDraftCleanup(resumed.id)
    if (resumed.cancelRequested || resumed.nextChunk == null) return
    val sourceAccount = appState.accounts.firstOrNull { it.label == resumed.accountRef }?.accountIdHex
    val lease =
        acquireStagedSources(context, resumed.items.map { Uri.parse(it.uri) }, sourceAccount).getOrElse {
            // Pause when a private source cannot be leased for the runner.
            val registry = appState.attachmentCollections
            registry.update(resumed.id) { op -> op.copy(paused = true, updatedAtMs = registry.now()) }
            appState.present(R.string.share_import_storage)
            return
        }
    if (skipped > 0) appState.presentSkippedAttachments(skipped, R.string.attachment_collection_reselect)
    driveResumedCollection(resumed, sessionEpoch, lease, this, keepPdfMetadata)
}
