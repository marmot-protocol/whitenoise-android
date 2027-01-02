package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SendSummaryFfi

/** Runs local text admission off the UI thread, probing existing ownership only for retained tokens. */
internal suspend fun ConversationController.publishDurableComposerText(
    account: String,
    replyTarget: String?,
    text: String,
    token: String,
    probeExistingAdmission: Boolean = true,
    ensureCurrent: (suspend () -> Unit)? = null,
): SendSummaryFfi =
    appState.marmotIo(MarmotTraceSection.TEXT_SEND) {
        sendComposerTextWithToken(
            account,
            group.groupIdHex,
            replyTarget,
            text,
            token,
            probeExistingAdmission,
            ensureCurrent,
        )
    }

/** Captures a status-probe failure without intercepting VM errors or replacing the admission failure. */
private fun MarmotInterface.recoverLocalSendResult(
    account: String,
    group: String,
    token: String,
): Result<SendSummaryFfi?> =
    try {
        Result.success(recoveredLocalSend(account, group, token))
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Exception,
    ) {
        Result.failure(failure)
    }

/** Keeps one logical token across interrupted admissions and optionally probes ownership before retrying. */
internal suspend fun MarmotInterface.sendComposerTextWithToken(
    account: String,
    group: String,
    replyTarget: String?,
    text: String,
    token: String,
    probeExistingAdmission: Boolean = true,
    ensureCurrent: (suspend () -> Unit)? = null,
): SendSummaryFfi =
    admitLocalSend(account, group, token, probeExistingAdmission) {
        ensureCurrent?.invoke()
        if (replyTarget == null) {
            sendTextWithClientToken(account, group, text, token)
        } else {
            replyToMessageWithClientToken(account, group, replyTarget, text, token)
        }
    }

/**
 * Resolve ambiguous admission without duplicating a send. [onConfirmedMiss] runs only after a failed admission
 * and a successful lookup that found no submission. A failed lookup keeps ownership undecided.
 */
internal suspend fun MarmotInterface.admitLocalSend(
    account: String,
    group: String,
    token: String,
    probeExistingAdmission: Boolean = true,
    onConfirmedMiss: suspend (MarmotKitException) -> Unit = {},
    admit: suspend () -> LocalSendAcceptanceFfi,
): SendSummaryFfi {
    if (probeExistingAdmission) recoveredLocalSend(account, group, token)?.let { return it }
    return try {
        val acceptance = admit()
        check(acceptance.clientToken == token) { "local acceptance changed the caller token" }
        pendingLocalSend(listOf(acceptance.messageIdHex))
    } catch (failure: MarmotKitException) {
        val recovery = recoverLocalSendResult(account, group, token)
        recovery.getOrNull()
            ?: run {
                if (recovery.isSuccess) onConfirmedMiss(failure)
                recovery.exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
                throw failure
            }
    }
}

/** Upload outcome, or the send MDK already owns under the send's token. */
internal data class DurableComposerMediaUpload(
    val upload: MediaUploadResultFfi,
    val acceptance: SendSummaryFfi?,
    val recoveredWithoutUpload: Boolean,
    // The draft revision stored draft files uploaded under; their admission must use it.
    val draftRevision: MessageDraftRevisionFfi? = null,
    // No draft described this upload as it started, so its admission leaves every draft alone.
    val admitsWithoutDraft: Boolean = false,
)

/**
 * Uploads a composer send's attachments under [token] and admits nothing. Admission is a separate, short call under
 * the group commit lock once the references exist, so the network transfer never holds that lock (#4900). MarmotKit
 * accepts the message only after its upload either way, so the separate call loses no durability. Unless the send has
 * [preparedAdmission], a prepared selection or any reply, the upload notes as it starts whether a non-reply
 * draft describes it: only then may its admission consume a draft, so a draft saved during the upload is never taken.
 */
internal suspend fun MarmotInterface.uploadComposerMediaWithToken(
    account: String,
    group: String,
    request: MediaUploadRequestFfi,
    token: String,
    preparedAdmission: Boolean,
): DurableComposerMediaUpload {
    require(!request.send) { "composer uploads admit separately" }
    val descriptors = request.attachments.map { it.fileName to it.mediaType }
    val draftless = !preparedAdmission && !draftDescribesComposerUpload(account, group, descriptors)
    return uploadOnly(uploadMediaWithClientToken(account, group, request, token), draftless)
}

/**
 * File-backed twin of [uploadComposerMediaWithToken], with the same draft rule. MDK snapshots every source path before
 * its first upload, and [control] cancels that work. Replies pass [preparedAdmission] so they admit directly through
 * `sendPreparedMediaReplyWithClientToken` and never read ordinary composer drafts here.
 */
@Suppress("LongParameterList") // The cancellable file transfer and its admission rule travel with the token.
internal suspend fun MarmotInterface.uploadComposerMediaFilesWithToken(
    account: String,
    group: String,
    request: MediaFileUploadRequestFfi,
    control: MediaFileTransferControlFfi,
    token: String,
    preparedAdmission: Boolean,
): DurableComposerMediaUpload {
    require(!request.send) { "composer uploads admit separately" }
    val descriptors = request.attachments.map { it.fileName to it.mediaType }
    val draftless = !preparedAdmission && !draftDescribesComposerUpload(account, group, descriptors)
    return uploadOnly(uploadMediaFilesWithClientToken(account, group, request, control, token), draftless)
}

/** The upload of [submission], which must not have admitted a message. */
private fun uploadOnly(
    submission: MediaUploadSubmissionFfi,
    admitsWithoutDraft: Boolean,
): DurableComposerMediaUpload {
    check(submission.acceptance == null) { "upload-only media preparation unexpectedly admitted a message" }
    return DurableComposerMediaUpload(
        upload = submission.upload,
        acceptance = null,
        recoveredWithoutUpload = false,
        admitsWithoutDraft = admitsWithoutDraft,
    )
}

/** A send MDK already owns under [token], as the upload outcome its retry records, or null when there is none. */
internal fun MarmotInterface.ownedComposerUpload(
    account: String,
    group: String,
    token: String,
): DurableComposerMediaUpload? = recoveredLocalSend(account, group, token)?.let(::recoveredComposerUpload)

/**
 * The outcome for a submission MDK already owns. The completed native send owns its projection, but an interrupted
 * upload return did not give Android the references needed to build a truthful sent bridge, so the bubble stays
 * pending until that echo.
 */
internal fun recoveredComposerUpload(recovered: SendSummaryFfi) =
    DurableComposerMediaUpload(
        upload = MediaUploadResultFfi(emptyList(), null),
        acceptance = pendingLocalSend(recovered.messageIds),
        recoveredWithoutUpload = true,
    )
