package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceRecorder
import dev.ipf.whitenoise.android.media.VideoMetadataScrubber
import dev.ipf.whitenoise.android.share.PrivateShareSendLease
import dev.ipf.whitenoise.android.state.ATTACHMENT_CHUNK_MAX_ITEMS
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSendWithSeededMembership
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.withSafeUploadFileName
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfMetadataChoices
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.PreparedVideoCheck
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.isVideoMediaType
import dev.ipf.whitenoise.android.ui.conversation.media.nativeFileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import dev.ipf.whitenoise.android.ui.conversation.media.removePreparedDocumentMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.removePreparedVideoMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.conversation.share.VCARD_MIME_TYPE
import dev.ipf.whitenoise.android.ui.conversation.share.buildVCard
import dev.ipf.whitenoise.android.ui.conversation.share.contactVCardFileName
import dev.ipf.whitenoise.android.ui.conversation.share.formatContactShareText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// Keep picker limits aligned with the retained-upload LRU. A larger value
// could evict an attachment during its own insert and make retries impossible.
internal const val MEDIA_ALBUM_MAX_TOTAL_BYTES = ConversationController.MEDIA_RETAINED_MAX_BYTES

/**
 * Media read/transform/send operations owned by a conversation.
 *
 * Keeping this holder outside [ConversationScreen] removes blocking I/O and
 * attachment policy from the screen's already busy composition scope while
 * preserving the controller and app-state lifetime of each operation.
 * `fileBackedLimits` and `usableSpace` pass straight to its [ConversationAttachmentReader].
 */
internal class ConversationMediaSender(
    internal val appState: WhiteNoiseAppState,
    internal val controller: ConversationController,
    internal val context: Context,
    fileBackedLimits: () -> FileBackedSendLimits? = ::nativeFileBackedSendLimits,
    usableSpace: (java.io.File) -> Long = ::usableSpaceFor,
    internal val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    internal val onRevealSent: () -> Unit,
) {
    private val attachmentReader =
        ConversationAttachmentReader(
            appState,
            context,
            fileBackedLimits,
            usableSpace,
            controller::outgoingMediaTrustDomain,
            providerReadTimeoutMs,
        )

    /** The composer's PDFs that keep their metadata and which of them the person chose to send as they are. */
    internal val pdfChoices = createStoredPdfChoices()
    internal val collectionResumePdfChoices = ComposerPdfMetadataChoices()

    init {
        bindCollectionSender(this)
    }

    /** Captures the reply before contact serialization can suspend. */
    fun sendSharedContact(contact: SharedContact) {
        val replyTarget = controller.replyingTo?.messageIdHex
        val replyVersion = controller.replySelectionVersion
        val outboundVisibleStartedAtElapsedMs = SystemClock.elapsedRealtime()
        appState.launchMutation {
            val vcardBytes =
                withContext(Dispatchers.IO) {
                    buildVCard(contact).toByteArray(Charsets.UTF_8)
                }
            // The vCard rides the existing media pipeline as a text/vcard
            // attachment (portable — any client can save it), and the caption
            // carries the human-readable name/phone so a peer with no contact
            // renderer still reads it, and our own bubble draws a card from it.
            val attachment =
                PendingAttachment(
                    plaintextBytes = vcardBytes,
                    mediaType = VCARD_MIME_TYPE,
                    fileName = contactVCardFileName(contact),
                )
            val caption = formatContactShareText(contact).ifBlank { null }
            val seeded =
                controller.queueAttachments(
                    attachments = listOf(attachment),
                    caption = caption,
                    canQueue = { controller.replySelectionVersion == replyVersion },
                    outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                    replyTarget = replyTarget,
                    replyVersion = replyVersion,
                    stageReplyInDraft = false,
                ) ?: return@launchMutation
            onRevealSent()
            controller.uploadQueued(seeded)
        }
    }

    /** Queues the retained audio only when [retireDraft] has committed the reviewed take's retirement. */
    fun sendVoiceAttachment(
        file: java.io.File,
        durationMs: Long,
        canSend: () -> Boolean,
        retireDraft: () -> Boolean = { true },
        onQueued: (Boolean) -> Unit,
    ) {
        val replyTarget = controller.replyingTo?.messageIdHex
        val replyVersion = controller.replySelectionVersion
        val outboundVisibleStartedAtElapsedMs = SystemClock.elapsedRealtime()
        appState.launchMutation {
            var accepted = false
            try {
                if (!canSend()) return@launchMutation
                val bytes =
                    withContext(Dispatchers.IO) {
                        val raw = runCatching { VoiceDraftStore.readAudioBytes(file) }.getOrNull()
                        raw?.let(VideoMetadataScrubber::scrubbedOrNull)
                    }
                if (!canSend() || bytes == null || bytes.isEmpty()) return@launchMutation
                val fileName = "voice-${durationMs}ms.${VoiceRecorder.FILE_EXTENSION}"
                val attachment = PendingAttachment(bytes, VoiceRecorder.MIME_TYPE, fileName)
                val seeded =
                    controller.queueAttachments(
                        listOf(attachment),
                        null,
                        canQueue = {
                            canSend() &&
                                controller.canSendWithSeededMembership &&
                                controller.replySelectionVersion == replyVersion
                        },
                        outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                        replyTarget = replyTarget,
                        replyVersion = replyVersion,
                        beforeQueue = retireDraft,
                        stageReplyInDraft = false,
                    ) ?: return@launchMutation
                // The seeded row owns the take from here, reply or not: its retained bytes back Retry and Discard.
                accepted = true
                onQueued(true)
                onRevealSent()
                controller.uploadQueued(seeded)
            } finally {
                if (!accepted) onQueued(false)
            }
        }
    }

    internal data class PreparedStagedAttachments(
        val images: List<PendingAttachment>,
        val documents: DocumentReadOutcome,
        val imageOverflowed: Boolean,
        val visualFailureToast: Int,
        val imageStorageUnavailable: Boolean = false,
        val videoMetadataRefused: Boolean = false,
        val providerTimedOut: Boolean = false,
        val providerSaturated: Boolean = false,
    ) {
        val isEmpty: Boolean
            get() = images.isEmpty() && documents.attachments.isEmpty()

        val documentFailureMessageRes: Int?
            get() =
                documents.failures.firstOrNull()?.messageResource
                    ?: DocumentReadFailure.UNREADABLE.messageResource.takeIf { isEmpty && providerSaturated }
    }

    /**
     * Sends the staged images and documents with the caption. One pick, or any reply of at most
     * [ATTACHMENT_CHUNK_MAX_ITEMS], goes as one message; several picks become a collection operation whose
     * bounded chunks carry the caption on chunk 1 only. The picks keep their draft's outgoing worker for the whole
     * send, its reads, pending previews and just-sent thumbnails, while a pick made after this call starts a new
     * draft. The draft's worker retires once the send has ended and no sent pick remains staged. A send with
     * [unpreparedPhotos] is always a collection, which copies those photos and prepares them after acceptance.
     */
    @Suppress("LongMethod") // The collection hand-off precedes the unchanged single-message path.
    fun sendStagedAttachments(
        imageSlots: List<PendingMediaSlot>,
        documentUris: List<android.net.Uri>,
        caption: String,
        preparedImageAttachments: Map<String, PendingAttachment> = emptyMap(),
        preparedDocumentAttachments: Map<android.net.Uri, PendingAttachment> = emptyMap(),
        onAccepted: () -> Unit = {},
        onRejected: () -> Unit = {},
        onSettled: (lateSettlement: Boolean) -> Unit = {},
        onAfterSend: () -> Unit = {},
        keepPdfMetadata: Set<android.net.Uri> = emptySet(),
        releasedModelChoices: AgentModelPromptChoices? = null,
        unpreparedPhotos: Map<String, String> = emptyMap(),
        admission: StagedSendAdmission = StagedSendAdmission(),
    ) {
        val replyTarget = controller.replyingTo?.messageIdHex
        val replyVersion = controller.replySelectionVersion
        val completion = stagedSendCompletion(onAccepted, onRejected, onSettled, admission, replyTarget, replyVersion)
        // A reply is one message, so it keeps the one-message attachment limit; the shelf stays.
        val replyTooLarge = replyTarget != null && imageSlots.size + documentUris.size > ATTACHMENT_CHUNK_MAX_ITEMS
        if (replyTooLarge || (imageSlots.isEmpty() && documentUris.isEmpty())) {
            if (replyTooLarge) appState.present(R.string.media_album_too_large)
            return completion.reject()
        }
        val pendingDraftClear = appState.captureDraftForSend(controller.boundAccountRef, controller.group.groupIdHex)
        val trimmedCaption = caption.trim().takeIf { it.isNotBlank() }
        val sendDrafts = controller.beginOutgoingSend(imageSlots.map { it.id } + documentUris.map { it.toString() })
        val pickCount = imageSlots.size + documentUris.size
        if (replyTarget == null && sendsAsCollection(pickCount, unpreparedPhotos.keys)) {
            // Several picks become one ordered collection operation, sent as bounded chunks (#2576).
            val request =
                CollectionSendRequest(
                    imageSlots,
                    documentUris,
                    trimmedCaption,
                    preparedImageAttachments,
                    preparedDocumentAttachments,
                    pendingDraftClear,
                    keepPdfMetadata,
                    releasedModelChoices,
                    unpreparedPhotos,
                    admission.canQueue,
                )
            return startCollectionSend(request, completion, onAfterSend, sendDrafts)
        }
        val sourceAccount = appState.accounts.firstOrNull { it.label == controller.boundAccountRef }?.accountIdHex
        val outboundVisibleStartedAtElapsedMs = SystemClock.elapsedRealtime()
        appState.launchMutation {
            var accepted = false
            var sourceLease: PrivateShareSendLease? = null
            val stagedSources = java.util.concurrent.ConcurrentLinkedQueue<StagedUploadSource>()
            var adoptedSources = emptySet<StagedUploadSource>()
            try {
                sourceLease =
                    acquireStagedSources(context, imageSlots.map { it.uri } + documentUris, sourceAccount).getOrElse {
                        return@launchMutation appState.present(R.string.share_import_storage)
                    }
                val prepared =
                    prepareStagedAttachments(
                        imageSlots,
                        documentUris,
                        preparedImageAttachments,
                        preparedDocumentAttachments,
                        allowFileBacked = true,
                        staging = FileBackedSendStaging { stagedSources += it },
                        keepPdfMetadata = keepPdfMetadata,
                    ).let { preparedForReplySend(it, imageSlots.size, documentUris.size, replyTarget != null) }
                        ?: return@launchMutation
                val seeded =
                    seedPreparedAttachments(
                        prepared,
                        trimmedCaption,
                        outboundVisibleStartedAtElapsedMs,
                        replyTarget,
                        replyVersion,
                        releasedModelChoices = releasedModelChoices,
                        admission = admission.copy(draftCaption = admission.draftCaption ?: caption),
                    )
                adoptedSources = adoptedStagedSources(controller, seeded)
                if (seeded.isEmpty()) return@launchMutation
                val sourceReleases = retainStagedSources(appState, controller, sourceLease, seeded)
                accepted = true
                if (replyTarget == null) completion.accept()
                onAfterSend()
                settleStagedUpload(seeded, sourceReleases, pendingDraftClear, replyTarget != null, completion)
            } finally {
                controller.endOutgoingSend(sendDrafts)
                releaseUnadoptedStagedSources(stagedSources.toList(), adoptedSources)
                if (!accepted) withContext(NonCancellable) { rejectStagedSend(sourceLease, completion) }
            }
        }
    }

    /** Gives back the sources of a send that was not accepted, then tells the composer it keeps its picks. */
    private suspend fun rejectStagedSend(
        sourceLease: PrivateShareSendLease?,
        completion: StagedMediaSendCompletion,
    ) {
        withContext(Dispatchers.IO) { sourceLease?.release() }
        completion.reject()
    }

    /** Replies cannot silently drop failed picks; all prepared items share one typed native draft. */
    private suspend fun preparedForReplySend(
        prepared: PreparedStagedAttachments,
        imageCount: Int,
        documentCount: Int,
        isReply: Boolean,
    ): PreparedStagedAttachments? {
        val incomplete = prepared.images.size != imageCount || prepared.documents.attachments.size != documentCount
        if (isReply && incomplete) {
            // Surface document, video-metadata, size, or storage failures instead of a generic draft conflict.
            val firstDocumentFailure = prepared.documents.failures.firstOrNull()
            val documentFailure = firstDocumentFailure?.messageResource
            val visualFailure =
                when {
                    prepared.videoMetadataRefused -> prepared.visualFailureToast
                    prepared.imageOverflowed || prepared.documents.albumOverflowed -> R.string.media_album_too_large
                    prepared.imageStorageUnavailable -> R.string.share_import_storage
                    else -> null
                }
            appState.present(documentFailure ?: visualFailure ?: R.string.media_reply_draft_conflict)
            return null
        }
        return if (acceptPreparedAttachments(prepared, imageCount)) {
            val documents =
                prepared.documents.copy(
                    attachments =
                        addMissingThumbhashes(prepared.documents.attachments),
                )
            prepared.copy(documents = documents)
        } else {
            null
        }
    }

    /**
     * Reads the shelf's visual album and documents for one message send. [allowFileBacked] lets picks that do
     * not fit the in-memory budget be staged to private files, sharing one file-backed message budget across
     * images and documents. [staging] hears about every snapshot as soon as it exists, so a preparation that
     * fails part-way can still be cleaned up by its caller, and reserves disk for the whole send across the
     * album and documents. Prepared draft attachments, including native drafts an older app version saved, are
     * re-checked for private video metadata before anything reuses them, visual drafts by reported type and
     * Files drafts by content. A video that cannot be cleaned is refused, never sent as saved. [pickKey] turns
     * a slot id or document URI into the pick its draft is looked up by, so a resumed collection's items never
     * take a composer pick's draft. [firstByteMs] is how long an unprepared visual pick may take to open.
     */
    @Suppress("LongParameterList") // The shelf, its prepared bytes, its file budget, staging and its draft keys.
    internal suspend fun prepareStagedAttachments(
        imageSlots: List<PendingMediaSlot>,
        documentUris: List<android.net.Uri>,
        preparedImageAttachments: Map<String, PendingAttachment>,
        preparedDocumentAttachments: Map<android.net.Uri, PendingAttachment>,
        allowFileBacked: Boolean,
        staging: FileBackedSendStaging,
        keepPdfMetadata: Set<android.net.Uri> = emptySet(),
        pickKey: (String) -> String = { it },
        ownedMime: Map<android.net.Uri, String> = emptyMap(),
        firstByteMs: Long = providerReadTimeoutMs,
    ): PreparedStagedAttachments {
        val albumFileBudget =
            if (allowFileBacked) withContext(Dispatchers.IO) { attachmentReader.fileBackedBudget(staging) } else null
        val checkedImages = withContext(Dispatchers.IO) { removePreparedVideoMetadata(preparedImageAttachments) }
        val rawImages = readStagedImages(imageSlots, checkedImages, albumFileBudget, pickKey, ownedMime, firstByteMs)
        val images = limitAttachmentsToBudget(rawImages.attachments, MEDIA_ALBUM_MAX_TOTAL_BYTES)
        val documentBudget = (MEDIA_ALBUM_MAX_TOTAL_BYTES - images.totalBytes).coerceAtLeast(0L)
        val documents =
            if (documentUris.isEmpty()) {
                DocumentReadOutcome(emptyList(), emptySet(), albumOverflowed = false, totalBytes = 0L)
            } else {
                val cleanDocs =
                    withContext(Dispatchers.IO) {
                        removePreparedDocumentMetadata(preparedDocumentAttachments, keepPdfMetadata)
                    }
                readStagedDocuments(
                    documentUris,
                    cleanDocs,
                    documentBudget,
                    allowFileBacked,
                    staging,
                    albumFileBudget,
                    keepPdfMetadata,
                    pickKey,
                    ownedMime,
                )
            }
        val skipMimeProbe = rawImages.providerTimedOut || rawImages.providerSaturated
        val pickHasVideo =
            rawImages.attachments.size < imageSlots.size &&
                imageSlots.any { slot ->
                    val mime =
                        ownedMime[slot.uri]
                            ?: if (skipMimeProbe) {
                                ""
                            } else {
                                val probe =
                                    runBoundedProviderRead(providerReadTimeoutMs, authority = slot.uri.authority) {
                                        safeGetType(context.contentResolver, slot.uri)
                                    }
                                (probe as? ProviderReadResult.Completed)?.value.orEmpty()
                            }
                    isVideoMediaType(mime)
                }
        return PreparedStagedAttachments(
            images = images.attachments,
            documents = documents,
            imageOverflowed = rawImages.albumOverflowed || images.overflowed,
            visualFailureToast =
                when {
                    rawImages.videoMetadataRefused -> R.string.toast_video_metadata_not_removable
                    pickHasVideo -> R.string.toast_couldnt_process_video
                    else -> R.string.toast_couldnt_decode_image
                },
            imageStorageUnavailable = rawImages.storageUnavailable,
            videoMetadataRefused = rawImages.videoMetadataRefused,
            providerTimedOut = rawImages.providerTimedOut || documents.providerTimedOut,
            providerSaturated = rawImages.providerSaturated || documents.providerSaturated,
        )
    }

    /**
     * Reuses native-draft bytes and reads only picks that have not finished staging. With
     * [allowFileBacked], a draft document that no longer fits the in-memory budget is copied to a
     * private file, and an unstaged pick may be read straight into one. [staging] hears about each copy.
     * A prepared video refused for its private metadata is reported, never re-read or sent as saved. Each document
     * decodes in the draft of its pick, [pickKey] of its URI.
     */
    @Suppress("LongParameterList") // Documents, prepared bytes, budgets, staging, PDF consent and draft keys.
    private suspend fun readStagedDocuments(
        documentUris: List<android.net.Uri>,
        preparedDocuments: PreparedVideoCheck<android.net.Uri>,
        bytesBudget: Long,
        allowFileBacked: Boolean,
        staging: FileBackedSendStaging,
        fileBacked: FileBackedPickBudget?,
        keepPdfMetadata: Set<android.net.Uri>,
        pickKey: (String) -> String,
        ownedMime: Map<android.net.Uri, String>,
    ): DocumentReadOutcome {
        val acc = DocumentReadAccumulator()
        documentUris.forEach { uri ->
            // A sent document keeps its draft's worker for its thumbhash and its pending preview.
            val domain = controller.outgoingMediaTrustDomain(pickKey(uri.toString()))
            val remaining = (bytesBudget - acc.totalBytes).coerceAtLeast(0L)
            if (remaining == 0L && !allowFileBacked) {
                acc.albumOverflowed = true
                return@forEach
            }
            val staged = preparedDocuments.ready[uri]
            val firstOfUri = acc.attachments.size
            val keeps = uri in keepPdfMetadata
            val storedPdf =
                staged?.let { appState.prepareStoredPdfForSend(controller, it, allowFileBacked, keeps) { fileBacked } }
            if (storedPdf != null) {
                val owned = storedPdf.attachments.map { it.withSafeUploadFileName().copy(outgoingDomain = domain) }
                acc.attachments += owned
                acc.failures += storedPdf.failures
            } else if (uri in preparedDocuments.refused) {
                acc.failures += DocumentReadFailure.VIDEO_METADATA
            } else if (staged != null && staged.plaintextBytes.size.toLong() <= remaining) {
                acc.attachments += staged.withSafeUploadFileName().copy(outgoingDomain = domain)
                acc.totalBytes += staged.plaintextBytes.size
            } else if (staged != null && !allowFileBacked) {
                acc.albumOverflowed = true
            } else if (staged != null) {
                val copied = withContext(Dispatchers.IO) { stageDraftDocumentToFile(staged, fileBacked) }
                acc.attachments += copied.attachments.map { it.withSafeUploadFileName().copy(outgoingDomain = domain) }
                acc.failures += copied.failures
            } else {
                val read =
                    attachmentReader.readPickedDocuments(
                        listOf(uri),
                        remaining,
                        allowFileBacked,
                        staging,
                        pickKey,
                        ownedMime,
                        keepPdfMetadata,
                        fileBacked,
                    )
                val owned = read.attachments.map { it.copy(outgoingDomain = domain) }
                acc.merge(read.copy(attachments = owned))
            }
            acc.totalBytes -=
                withContext(Dispatchers.IO) {
                    acc.attachments.finalizeStagedDocument(firstOfUri, acc.failures, keeps, staged != null, fileBacked)
                }
        }
        return acc.outcome()
    }

    /**
     * Reads the visual album in slot order. Without [fileBacked] each slot is read against the whole
     * in-memory budget and trimmed afterwards, as before; with it, each read sees what is left so a
     * video that no longer fits in memory is staged to a file instead of dropped. A prepared video refused
     * for its private metadata is reported, never re-read or sent as saved. Each slot decodes in the draft of
     * its pick, [pickKey] of its id.
     */
    @Suppress("LongParameterList") // The slots, what is prepared, the file budget, their draft keys and their patience.
    private suspend fun readStagedImages(
        imageSlots: List<PendingMediaSlot>,
        preparedImages: PreparedVideoCheck<String>,
        fileBacked: FileBackedPickBudget?,
        pickKey: (String) -> String,
        ownedMime: Map<android.net.Uri, String>,
        firstByteTimeoutMs: Long,
    ): VisualReadOutcome {
        val acc = VisualReadAccumulator()
        imageSlots.forEach { slot ->
            // A sent pick keeps its draft's worker for its pending preview and its just-sent thumbnail.
            val pick = pickKey(slot.id)
            val domain = controller.outgoingMediaTrustDomain(pick)
            val prepared = preparedImages.ready[slot.id]
            // A draft item after large videos must fit the same native bound and the send's disk, or the album fails.
            // Draft visuals are always held in memory, only a pick staged through the budget lives in a file.
            // The disk check asks the filesystem for free space, so it runs on the IO pool rather than Main.
            val refusal =
                if (prepared != null && fileBacked != null) {
                    withContext(Dispatchers.IO) { fileBacked.admitAttachment(prepared) }
                } else {
                    null
                }
            if (slot.id in preparedImages.refused) {
                acc.videoMetadataRefused = true
            } else if (refusal != null) {
                acc.overflowed = acc.overflowed || refusal == FileBackedPickFailure.TOO_LARGE
                acc.storageUnavailable = acc.storageUnavailable || refusal == FileBackedPickFailure.STORAGE
            } else if (prepared != null) {
                acc.attachments += prepared.withSafeUploadFileName().copy(outgoingDomain = domain)
                acc.consumedBytes += prepared.plaintextBytes.size
            } else {
                val remaining = (MEDIA_ALBUM_MAX_TOTAL_BYTES - acc.consumedBytes).coerceAtLeast(0L)
                val read =
                    attachmentReader.readPickedImages(
                        listOf(slot.uri),
                        fileBacked,
                        if (fileBacked == null) MEDIA_ALBUM_MAX_TOTAL_BYTES else remaining,
                        pick,
                        ownedMime[slot.uri],
                        firstByteTimeoutMs,
                    )
                acc.mergeOutcome(read, domain)
            }
        }
        return acc.outcome()
    }

    /** Presents one notice for what preparation dropped or refused, and reports whether anything is left to send. */
    private fun acceptPreparedAttachments(
        prepared: PreparedStagedAttachments,
        imagePickCount: Int,
    ): Boolean {
        if (prepared.isEmpty && imagePickCount > 0) {
            val toast =
                when {
                    prepared.imageOverflowed -> R.string.media_album_too_large
                    prepared.imageStorageUnavailable -> R.string.share_import_storage
                    else -> prepared.visualFailureToast
                }
            appState.present(toast, copyable = toast == prepared.visualFailureToast)
            return false
        }
        if (prepared.images.size < imagePickCount && !prepared.imageOverflowed && !prepared.imageStorageUnavailable) {
            appState.present(prepared.visualFailureToast, copyable = true)
        }
        if (prepared.imageOverflowed || prepared.documents.albumOverflowed) {
            appState.present(R.string.media_album_too_large)
        } else if (prepared.imageStorageUnavailable) {
            appState.present(R.string.share_import_storage)
        } else {
            prepared.documentFailureMessageRes?.let(appState::present)
        }
        return !prepared.isEmpty
    }
}

@Composable
internal fun rememberConversationMediaSender(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    context: Context,
    onRevealSent: () -> Unit,
): ConversationMediaSender {
    val currentOnRevealSent = rememberUpdatedState(onRevealSent)
    return remember(appState, controller, context) {
        ConversationMediaSender(
            appState = appState,
            controller = controller,
            context = context,
            onRevealSent = { currentOnRevealSent.value() },
        )
    }
}
