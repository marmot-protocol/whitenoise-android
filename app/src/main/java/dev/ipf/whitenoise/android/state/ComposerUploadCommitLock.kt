package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Runs one composer upload with its network transfer outside the chat's group commit lock (#4900), so a slow or
 * stalled Blossom upload never holds up the chat's text sends, reactions, edits, notification replies or Cancel.
 * The lock covers only the short local step before it: the user's Cancel is checked, and a send MDK already owns
 * under this send's token is found by [recover] and recorded by [onOwned] before any Cancel can withdraw it. Then
 * [upload] runs unlocked. Admitting the uploaded references stays a separate step under the lock, which checks the
 * Cancel again, so a send cancelled during its upload is never published.
 */
@Suppress("LongParameterList") // Account, key, recovery callbacks, optional reply cleanup owner, and upload block.
internal suspend fun ConversationController.uploadOutsideCommitLock(
    account: String,
    key: String,
    recover: suspend MarmotInterface.() -> DurableComposerMediaUpload?,
    onOwned: (SendSummaryFfi) -> Unit,
    retainedReply: RetainedMediaUpload? = null,
    upload: suspend () -> DurableComposerMediaUpload,
): DurableComposerMediaUpload {
    var acceptedStagedReply: MediaReplyDraft? = null
    return try {
        val owned =
            appState.withGroupCommitLock(account, group.groupIdHex) {
                requireOptimisticSendNotCancelled(key)
                appState
                    .marmotIo(MarmotTraceSection.MEDIA_UPLOAD) { recover() }
                    ?.also { recovered ->
                        recovered.acceptance?.let { summary ->
                            acceptedStagedReply = retainedReply?.takeStagedReplyForAcceptance()
                            onOwned(summary)
                        }
                    }
            }
        owned ?: run {
            // A failed admission probe deferred the chat check. Only a confirmed miss permits a fresh transfer.
            if (retainedReply?.admissionDispatched == true && retainedReply.detachedAlbum != null) {
                retainedReply.admissionDispatched = false
                retainedReply.detachedAlbum?.requireOriginal(group.groupIdHex, key.removePrefix("msg:"))
                requireOptimisticSendNotCancelled(key)
                currentCoroutineContext().ensureActive()
            }
            upload()
        }
    } finally {
        acceptedStagedReply?.let { staged ->
            withContext(NonCancellable) { consumeAcceptedReplyDraft(account, staged) }
        }
    }
}

/**
 * [uploadOutsideCommitLock] for a send this controller admits by its optimistic token [tempId], with the outcome
 * kept on [retained] for its admission and any Retry.
 */
@Suppress("LongParameterList") // The send's key, token and retained state travel with the upload they describe.
internal suspend fun ConversationController.uploadComposerSend(
    account: String,
    key: String,
    tempId: String,
    retained: RetainedMediaUpload,
    startedAtMs: Long,
    upload: suspend () -> DurableComposerMediaUpload,
): MediaUploadResultFfi {
    val outcome =
        uploadOutsideCommitLock(
            account,
            key,
            recover = { ownedComposerUpload(account, group.groupIdHex, tempId) },
            onOwned = { summary -> recordOptimisticSendAcceptance(key, summary) },
            retainedReply = retained,
            upload = upload,
        )
    outcome.captureForRetry(retained, appState.pendingSendDiagnostics, tempId, startedAtMs)
    return outcome.upload
}

/**
 * Runs one file transfer of this send with a native control: the user's Cancel reaches it through
 * [RetainedMediaUpload.requestTransferCancel], its byte counter is the send's progress, and a transfer MDK has not
 * started within [FORWARD_UPLOAD_START_MILLIS], still waiting for the account worker or a shared transfer slot, is
 * abandoned as [ForwardUploadStalledException], as a forward's is, so the send fails and Retry uploads again.
 */
internal suspend fun <T> RetainedMediaUpload.boundedTransfer(upload: suspend (MediaFileTransferControlFfi) -> T): T =
    withNativeTransferControl(
        ::attachTransferCancel,
        onProgress = ::reportTransferProgress,
        newControl = newTransferControl,
    ) { control ->
        withUploadStartWatchdog(
            startMillis = FORWARD_UPLOAD_START_MILLIS,
            progress = { control.processedBytes().toLong() },
            cancel = control::cancel,
        ) { upload(control) }
    }
