package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
    private var stagedReplyDraft: MediaReplyDraft? = null,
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
    private var stagedReplyCanRollback: Boolean = stagedReplyDraft != null
    var draftHandling: RetainedDraftHandling = RetainedDraftHandling.LEGACY
    var detachedAlbum: DetachedAlbumDestination? = null

    /** A staged composer send must check for a newer agent model choice before publishing, including on Retry. */
    var checksAgentModelBeforePublish: Boolean = false

    /** True once native MDK admission was dispatched for this send, independent of the optimistic phase map. */
    var admissionDispatched: Boolean = false

    /** Whether this send still relies on native stored draft rows because it has not copied them locally yet. */
    val needsStoredDraftFiles: Boolean
        get() = isDraftStored && !ownsDraftCopies && !ended && localAcceptance == null && !acceptedPending

    /** Whether this reply still depends on a native draft revision or uncopied stored draft files. */
    val hasActiveReplyDraft: Boolean
        get() =
            replyTarget != null &&
                (replyRevision != null || stagedReplyDraft?.revision != null || needsStoredDraftFiles)

    /** Factory creating the native transfer control for file-backed uploads; overridable in JVM tests. */
    var newTransferControl: () -> MediaFileTransferControlFfi = ::MediaFileTransferControlFfi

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

    /** Original collection text for a live handover. [caption] can include contact details specific to this file. */
    var collectionCaption: String? = null

    // Private copies of this send's stored draft files, by draft id, taken once an upload from the draft failed.
    private var draftCopies: Map<String, StagedUploadSource> = emptyMap()
    private var stagedSourcesReleased = false

    /** Captured before upload work and retained through accepted-send projection handoff. */
    var bodyPublicationToken: AttachmentBodyFence.Token? = null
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
        detachedAlbum?.stopChecking()
        uploadedReferenceRelease = null
        stagedReplyDraft = null
        stagedReplyCanRollback = false
    }

    /**
     * Forgets the uploaded references when MDK refused them for a stale epoch (mdk#2891), so a retry uploads again,
     * and gives back their staging, which no message can admit now.
     */
    fun forgetUploadAfter(failure: Throwable) {
        if (isStaleMediaReferenceEpoch(failure)) {
            releaseUnadmittedUpload()
            uploadedReferences = null
            // A definite refusal ends the attempt. Check the chat again before Retry transfers any bytes.
            if (detachedAlbum != null && failure.suppressed.isEmpty()) admissionDispatched = false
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
     * Disables rollback after uncertain MDK admission while keeping the staged reply identity so a confirmed or
     * recovered late acceptance can still remove matching sent rows after a concurrent draft edit.
     */
    fun retainStagedReplyForAcceptanceOnly() {
        stagedReplyCanRollback = false
    }

    /** Takes the staged reply once for pre-acceptance rollback, clearing it only when rollback is permitted. */
    fun takeStagedReplyForRollback(): MediaReplyDraft? =
        if (!stagedReplyCanRollback) {
            null
        } else {
            stagedReplyDraft.also {
                stagedReplyDraft = null
                stagedReplyCanRollback = false
            }
        }

    /** The staged reply a durable cleanup record is built from before admission, while this send still owns it. */
    val stagedReplyForCleanupRecord: MediaReplyDraft?
        get() = stagedReplyDraft

    /** Binds the journal record that lets a restart finish this staged reply's cleanup after MDK accepts it. */
    fun bindStagedReplyCleanupRecord(recordId: String) {
        stagedReplyDraft = stagedReplyDraft?.copy(cleanupRecordId = recordId)
    }

    /** Takes the staged reply draft once for post-acceptance cleanup after MDK confirms ownership. */
    fun takeStagedReplyForAcceptance(): MediaReplyDraft? =
        stagedReplyDraft.also {
            stagedReplyDraft = null
            stagedReplyCanRollback = false
        }

    /** Clears ownership before invoking cleanup, making removal and delayed acceptance releases idempotent.
     * Private staged files of file-backed attachments end here too, through [closeStaged] so callers on
     * the main thread can delete them elsewhere; a native snapshot still reading one keeps it until its
     * own lease closes. An upload no message admitted gives back its MDK staging.
     * Staged reply draft identity stays intact until rollback or acceptance consumes it (Cancel during
     * upload removes this upload before rollback runs).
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
