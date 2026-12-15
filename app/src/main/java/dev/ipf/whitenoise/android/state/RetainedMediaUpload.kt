package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** The component that knows which native draft attachments, if any, the send owns. */
internal enum class RetainedDraftHandling {
    LEGACY,
    COMPOSER_SELECTION,
    COLLECTION_CHUNK,
}

/**
 * Compressed bytes + metadata retained for an in-flight/failed media send.
 * The whole album is one unit: all attachments succeed/fail together, retry
 * re-runs the whole upload, discard drops them all. `uploadedReferences`
 * caches the per-attachment Blossom result so a publish-only failure retries
 * the publish without re-uploading every blob, and a send that ends without MDK
 * admitting them gives back their MDK staging (#4900).
 */
@Suppress("TooManyFunctions") // The send's sole source owner: every swap or release of its files goes through here.
internal class RetainedMediaUpload(
    attachments: List<PendingAttachment>,
    val caption: String?,
    val replyTarget: String? = null,
    val replyRevision: MessageDraftRevisionFfi? = null,
    val replyVersion: Long = 0L,
) {
    /**
     * The send's items; in-memory ones move to private staged files when the retained-upload budget spills them.
     * Observable, so a bubble showing the send recomposes on that move and stops holding the in-memory bytes.
     */
    var attachments: List<PendingAttachment> by mutableStateOf(attachments)
        private set
    var uploadedReferences: List<MediaAttachmentReferenceFfi>? = null
        private set

    // Gives back the MDK staging of [uploadedReferences] until a message admits them. MDK otherwise keeps each one
    // staged for seven days, and 256 of them block every further upload of the account (#4900).
    private var uploadedReferenceRelease: ((List<MediaAttachmentReferenceFfi>) -> Unit)? = null

    // Whether [releaseSource] ended this send, so an upload that returns afterwards is never admitted.
    private var ended = false
    var draftHandling: RetainedDraftHandling = RetainedDraftHandling.LEGACY

    /** A staged composer send must check for a newer agent model choice before publishing, including on Retry. */
    var checksAgentModelBeforePublish: Boolean = false

    /** The choice that released this prompt. A later model cannot inherit this queued Send. */
    var releasedModelChoices: AgentModelPromptChoices? = null

    /** A composer selection or collection chunk carries its own caption and uses exact native IDs for cleanup. */
    val admitsPreparedMedia: Boolean
        get() = draftHandling != RetainedDraftHandling.LEGACY

    /**
     * Every media reply (voice notes, contact cards, and captured composer-shelf photo/file replies) admits directly
     * to [replyTarget] via `sendPreparedMediaReplyWithClientToken` under its client token (#4902). Voice and contact
     * replies pass `consumingDraft = null`; captured shelf replies pass [replyRevision] so MDK consumes that draft
     * only while it is still current and replies to [replyTarget], and leaves any newer draft untouched on Retry.
     */
    val admitsPreparedReply: Boolean
        get() = replyTarget != null

    /** Prepared sends and replies admit on their own terms, never by matching the selected draft. */
    val uploadsBeforeAdmission: Boolean
        get() = admitsPreparedMedia || replyTarget != null

    // No draft described this send's upload as it started, so admission leaves every draft alone (#4900).
    var admitsWithoutDraft: Boolean = false

    // The draft a send of stored draft files may consume on admission: the one it uploaded from, while that draft
    // said exactly what it sends.
    var draftUploadRevision: MessageDraftRevisionFfi? = null
    var draftSendClearToken: DraftSendClearToken? = null

    // Private copies of this send's stored draft files, by draft id, taken once an upload from the draft failed.
    private var draftCopies: Map<String, StagedUploadSource> = emptyMap()
    private var stagedSourcesReleased = false
    var localAcceptance: SendSummaryFfi? = null
    var recoveredWithoutUpload: Boolean = false
    var acceptedPending: Boolean = false
    var acceptedPendingMessageIdHex: String? = null
    private var sourceRelease: (() -> Unit)? = null
    private var transferCancel: (() -> Unit)? = null
    private var transferCancelRequested = false
    private val transferProgress = MutableStateFlow<FileUploadProgress?>(null)

    // MDK keeps one maximum across a send's items, so its counter describes a single file. An album or a send
    // held in memory shows none.
    private val singleFileBytes: Long?
        get() =
            attachments
                .singleOrNull()
                ?.takeIf { it.isFileBacked }
                ?.byteCount
                ?.takeIf { it > 0L }

    /** The running single-file transfer's progress, or null while none is known or after it failed. */
    val uploadProgress: StateFlow<FileUploadProgress?> = transferProgress.asStateFlow()

    /** Publishes MDK's transfer counter for this send, keeping the last value once every byte is sent. */
    fun reportTransferProgress(processed: Long) {
        val fileBytes = singleFileBytes ?: return
        val next = fileUploadProgress(processed, fileBytes) ?: return
        transferProgress.update { current ->
            if (current != null && current.fraction > next.fraction) current else next
        }
    }

    /** Forgets the progress of an attempt that ended without a send, so a failed bubble shows no stale bytes. */
    fun clearTransferProgress() {
        transferProgress.value = null
    }

    /**
     * Registers how to stop the file-backed transfer now running for this send; null once it has returned.
     * A Cancel recorded before the transfer registered stops it as it registers.
     */
    fun attachTransferCancel(cancel: (() -> Unit)?) {
        transferCancel = cancel
        if (cancel != null && transferCancelRequested) cancel()
    }

    /**
     * Records the user's Cancel for this send and stops a running file-backed transfer now, so its native work ends
     * instead of uploading bytes nobody will send. A transfer that has not started yet is stopped as it registers.
     */
    fun requestTransferCancel() {
        transferCancelRequested = true
        transferCancel?.invoke()
    }

    /**
     * Keeps [references], this send's upload, for a publish-only Retry, with [release], which gives back their MDK
     * staging if the send ends without a message admitting them. A send that already ended, such as one cancelled
     * while its upload ran, gives them back at once.
     */
    fun holdUploadedReferences(
        references: List<MediaAttachmentReferenceFfi>,
        release: (List<MediaAttachmentReferenceFfi>) -> Unit,
    ) {
        uploadedReferences = references
        uploadedReferenceRelease = release
        if (ended) releaseUnadmittedUpload()
    }

    /** MDK admitted this send, so its message owns the uploaded references' staging from now on. */
    fun markUploadAdmitted() {
        uploadedReferenceRelease = null
    }

    /**
     * Forgets the uploaded references when MDK refused them for a stale epoch (mdk#2891), so a retry uploads again,
     * and gives back their staging, which no message can admit now.
     */
    fun forgetUploadAfter(failure: Throwable) {
        if (isStaleMediaReferenceEpoch(failure)) {
            releaseUnadmittedUpload()
            uploadedReferences = null
        }
    }

    /** Gives back, once, the staging of an upload no message admitted, whether by a separate admission or with it. */
    private fun releaseUnadmittedUpload() {
        val release = uploadedReferenceRelease ?: return
        uploadedReferenceRelease = null
        val references = uploadedReferences
        if (references != null && localAcceptance == null && !acceptedPending) release(references)
    }

    /** Whether the user's Cancel is waiting to be settled, without consuming it. */
    val isTransferCancelRequested: Boolean
        get() = transferCancelRequested

    /** Whether this send owns a private copy of every stored draft file it carries, so retries need no draft. */
    val ownsDraftCopies: Boolean
        get() = isDraftStored && attachments.all { it.draftFile == null || it.draftFile.attachmentId in draftCopies }

    /**
     * Takes ownership of [copies], private copies of this send's stored draft files by draft id, released with the
     * send's other staged files. Copies arriving after those were released, or while it already owns some, are closed.
     */
    fun adoptDraftCopies(
        copies: Map<String, StagedUploadSource>,
        closeStaged: (StagedUploadSource) -> Unit = StagedUploadSource::closeQuietly,
    ) {
        if (stagedSourcesReleased || draftCopies.isNotEmpty()) {
            copies.values.forEach(closeStaged)
        } else {
            draftCopies = copies
        }
    }

    /** The send's attachments, each stored draft file replaced by the private copy this send owns of it. */
    fun ownedUploadAttachments(): List<PendingAttachment> =
        attachments.map { attachment ->
            val copy = attachment.draftFile?.let { draftCopies[it.attachmentId] }
            if (copy == null) attachment else attachment.copy(sourceFile = copy, draftFile = null)
        }

    /** Whether the user cancelled this send; reading it clears the request. */
    fun consumeTransferCancelRequest(): Boolean {
        val requested = transferCancelRequested
        transferCancelRequested = false
        return requested
    }

    /**
     * Hands every staged snapshot to [closeStaged]. Once the upload has produced its references, a
     * publish-only retry never reads them again, so they need not wait for the whole send to settle.
     */
    fun releaseStagedSources(closeStaged: (StagedUploadSource) -> Unit) {
        stagedSourcesReleased = true
        attachments.forEach { attachment -> attachment.sourceFile?.let(closeStaged) }
        val copies = draftCopies.values
        draftCopies = emptyMap()
        copies.forEach(closeStaged)
    }

    /**
     * Replaces [from], still this send's items, with [spilled]: the same items with their in-memory bytes moved
     * into private snapshots this send now owns and releases with its other staged files. Refused once those
     * were released or after the items changed; the caller then closes the snapshots it made.
     */
    fun adoptSpilledAttachments(
        from: List<PendingAttachment>,
        spilled: List<PendingAttachment>,
    ): Boolean {
        val adoptable = !stagedSourcesReleased && attachments === from && spilled.size == from.size
        if (adoptable) attachments = spilled
        return adoptable
    }

    /** Whether Android intake resources wait on this send's settlement, see [retainSource]. */
    val holdsSource: Boolean
        get() = sourceRelease != null

    /** Android intake resources share the queue's existing removal/discard/eviction lifetime. */
    fun retainSource(release: () -> Unit): Boolean {
        val available = sourceRelease == null
        if (available) sourceRelease = release
        return available
    }

    /**
     * Clears ownership before invoking cleanup, making removal and delayed acceptance releases idempotent.
     * Private staged files of file-backed attachments end here too, through [closeStaged] so callers on
     * the main thread can delete them elsewhere; a native snapshot still reading one keeps it until its
     * own lease closes. An upload no message admitted gives back its MDK staging.
     */
    fun releaseSource(closeStaged: (StagedUploadSource) -> Unit = StagedUploadSource::closeQuietly) {
        val release = sourceRelease
        sourceRelease = null
        ended = true
        try {
            release?.invoke()
        } finally {
            releaseUnadmittedUpload()
            releaseStagedSources(closeStaged)
        }
    }
}

/** How long admission waits for a queued keystroke save before it gives up proving the caption's draft. */
private const val CAPTION_SAVE_WAIT_MS = 1_000L

/**
 * The saved native draft this send's caption can be cleared from once MDK accepts [token], or null when that cannot
 * be proved: the send no longer owns the composer text, or the draft does not hold exactly its caption. Only sends
 * the cleanup journal follows capture one. Queued keystrokes are given a moment to be written first, so the save it
 * names is the one the caption was read from, and any save after it, whatever it writes, leaves the caption alone.
 */
internal suspend fun ConversationController.captureSentCaption(
    account: String,
    retained: RetainedMediaUpload,
    token: String,
): CollectionSentCaption? {
    val caption = retained.caption?.trim().orEmpty()
    if (caption.isEmpty() || !retained.journalsDraftCleanup || !ownsDraftCaption(retained)) return null
    val groupIdHex = group.groupIdHex
    // A save still queued behind a long draft mutation is not waited out under the commit lock: the caption then
    // goes unproved and stays in the draft, which loses nothing.
    withTimeoutOrNull(CAPTION_SAVE_WAIT_MS) { appState.composerDraftExpansionBridge.flushText(account, groupIdHex) }
    val draft = appState.marmotIo(MarmotTraceSection.MEDIA_SEND) { selectedDraftOrNull(account, groupIdHex)?.draft }
    return draft
        ?.takeIf { it.content.trim() == caption && ownsDraftCaption(retained) }
        ?.let { CollectionSentCaption(token, it.createdAtMs, it.updatedAtMs) }
}

/**
 * Binds [caption] to the collection chunk sent under [token] before MDK is asked to accept it, replacing what an
 * earlier attempt of the same chunk captured. The record of another chunk's caption is left alone.
 */
internal suspend fun ConversationController.recordCollectionCaption(
    token: String,
    caption: CollectionSentCaption?,
) {
    val registry = appState.attachmentCollections
    val operation =
        registry.operations.value.values
            .firstOrNull { candidate -> !candidate.cleanupOnly && candidate.chunks.any { it.clientToken == token } }
    val recorded = operation?.sentCaption
    val replaces = caption != null || recorded?.clientToken == token
    if (operation != null && replaces && recorded != caption) {
        registry.updateDurably(operation.id) { it.copy(sentCaption = caption) }
    }
}

/** Whether a restart can settle this send's leftovers in its native draft from a journal record. */
internal val RetainedMediaUpload.journalsDraftCleanup: Boolean
    get() = draftHandling == RetainedDraftHandling.COLLECTION_CHUNK || tracksDraftAcceptance

/** Collection chunks already carry ownership in the collection journal. */
internal val RetainedMediaUpload.tracksDraftAcceptance: Boolean
    get() =
        draftHandling != RetainedDraftHandling.COLLECTION_CHUNK &&
            (
                isDraftStored ||
                    (
                        draftHandling == RetainedDraftHandling.COMPOSER_SELECTION &&
                            attachments.any { it.nativeDraftAttachmentId != null || it.nativeDraftFileBody != null }
                    )
            )

/** The native draft attachments this send was built from: stored files and inline rows alike. */
internal val RetainedMediaUpload.draftAttachmentIds: List<String>
    get() = attachments.mapNotNull { it.draftFile?.attachmentId ?: it.nativeDraftAttachmentId }

/**
 * Native draft attachments a send of this chat still owns: uploading, waiting for admission, or failed with its Retry.
 * The draft holds them until MDK accepts the send, so a shelf restored meanwhile, by reopening the chat or by another
 * cleanup, must not offer them for a second send. A reply keeps its picks on the shelf until it is accepted, so its
 * attachments are not named. Read on Main, where the retained sends live.
 */
internal fun WhiteNoiseAppState.sendOwnedDraftIds(
    account: String,
    group: String,
): Set<String> {
    val uploads = retainedMediaUploads(account, group)
    return activeUploadKeys(account, group).flatMapTo(HashSet()) { key ->
        val owner = uploads.get(key)
        if (owner == null || owner.replyTarget != null) emptyList() else owner.draftAttachmentIds
    }
}

/** Whether an active or retrying retained media reply still depends on this chat's native draft revision. */
internal fun WhiteNoiseAppState.hasActiveRetainedReplyDraft(
    account: String,
    group: String,
): Boolean {
    val uploads = retainedMediaUploads(account, group)
    return activeUploadKeys(account, group).any { key ->
        uploads.get(key)?.replyRevision != null
    }
}
