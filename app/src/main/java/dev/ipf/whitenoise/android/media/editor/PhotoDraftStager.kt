@file:Suppress("ReturnCount") // Guard returns keep staging and recovery failure states explicit.

package dev.ipf.whitenoise.android.media.editor

import android.content.ContentResolver
import android.net.Uri
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.OutgoingMediaNames
import dev.ipf.whitenoise.android.state.DraftStoredFile
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

internal data class DraftBackedPhoto(
    val attachment: MessageDraftAttachmentFfi,
    val attachmentDigest: String,
    val sourceLeaseId: String,
    val sourceInfo: PhotoEditorSourceInfo,
    val recipe: PhotoEditRecipe,
    val quality: MediaQuality,
    val restoredFromNative: Boolean = false,
) {
    fun pendingAttachment(): PendingAttachment =
        PendingAttachment(
            plaintextBytes = attachment.plaintext,
            nativeDraftAttachmentId = attachment.id,
            mediaType = attachment.mediaType,
            fileName = attachment.fileName,
            dim = attachment.dim,
            thumbhash = attachment.thumbhash,
        )
}

internal data class DraftPreparedPhoto(
    val attachment: MessageDraftAttachmentFfi,
    val attachmentDigest: String,
    // Transient shelf ownership; fresh preparation must survive cleanup of an older native draft.
    val restoredFromNative: Boolean = false,
    // The plaintext size of a file-backed attachment, whose draft entry carries no bytes; 0 while unknown.
    val storedBytes: Long = 0L,
) {
    /** The attachment a send carries: its inline bytes, or a reference to the file the draft stores. */
    fun pendingAttachment(): PendingAttachment =
        PendingAttachment(
            plaintextBytes = attachment.plaintext,
            nativeDraftAttachmentId = attachment.id,
            mediaType = attachment.mediaType,
            fileName = attachment.fileName,
            dim = attachment.dim,
            thumbhash = attachment.thumbhash,
            draftFile =
                DraftStoredFile(attachment.id, storedBytes).takeIf {
                    !attachment.hasInlineBody() && storedBytes > 0L
                },
        )
}

internal sealed interface PhotoDraftStageResult {
    data class Success(
        val photo: DraftBackedPhoto,
    ) : PhotoDraftStageResult

    data class NotEditable(
        val reason: PhotoEditorSourceFailure,
    ) : PhotoDraftStageResult

    /** MDK bytes remain sendable, but the retained source/session cannot reopen. */
    data class PreparedOnly(
        val photo: DraftPreparedPhoto,
    ) : PhotoDraftStageResult

    data object SourceUnavailable : PhotoDraftStageResult

    /** The provider stalled past its read deadline before supplying source bytes. */
    data object SourceTimedOut : PhotoDraftStageResult

    data object DraftUnavailable : PhotoDraftStageResult
}

/**
 * Materializes a transient URI into an encrypted source and an MDK draft attachment. [outgoingDomain] names the
 * worker domain of one pick, its draft's shared outgoing worker, and a stager given none decodes single-use.
 * When [commitMutex] is supplied, only fast native-draft lookups and commits hold it; provider reads stay outside.
 */
@Suppress("LongParameterList") // The stores it commits through, its renderer, its pick routing and its dispatcher.
internal class PhotoDraftStager(
    private val contentResolver: ContentResolver,
    private val sources: EditorSourceStore,
    private val sessions: EditorSessionStore,
    private val renderer: PhotoEditorRenderer,
    private val drafts: MessageDraftRepository,
    private val outgoingDomain: (pick: String) -> dev.ipf.whitenoise.android.media.MediaTrustDomain = {
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val alternateAttachmentId: (String, String, String, Uri) -> String? = { _, _, _, _ -> null },
    private val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    private val providerFirstByteTimeoutMs: Long = providerReadTimeoutMs,
    private val commitMutex: Mutex? = null,
) {
    private val readLimits = ProviderReadLimits(providerReadTimeoutMs, providerFirstByteTimeoutMs)

    /**
     * Stages the photo at [uri] into [attachmentSlotId]'s draft entry, recovering an entry the draft already holds.
     * A new pick stores its source once and is prepared from the bytes just stored, never from a decrypted reread.
     * Provider reads run outside [commitMutex] behind a stall watchdog; native draft lookup, commit, and
     * [onLockedResult] run atomically under [commitMutex] when provided.
     */
    @Suppress("LongParameterList") // URI, slot, draft identity, quality, legacy index, and optional lock hooks.
    suspend fun stage(
        uri: Uri,
        attachmentSlotId: String,
        accountRef: String,
        groupIdHex: String,
        quality: MediaQuality,
        legacyOccurrenceIndex: Int? = null,
        canCommit: () -> Boolean = { true },
        onLockedResult: (suspend (PhotoDraftStageResult) -> Unit)? = null,
        beforeCommit: suspend () -> Unit = {},
        readGate: PhotoSourceReadGate? = null,
    ): PhotoDraftStageResult {
        val attachmentId = stagedPhotoAttachmentId(accountRef, groupIdHex, attachmentSlotId)
        val candidateIds =
            buildSet {
                add(attachmentId)
                add(attachmentSlotId)
                alternateAttachmentId(accountRef, groupIdHex, attachmentSlotId, uri)?.let(::add)
            }
        // The slot is the pick. Its draft's worker is fixed before the first suspension, so work that resumes after
        // the composer changed still decodes in the pick's own draft.
        val domain = outgoingDomain(attachmentSlotId)
        commitMutex
            .findExistingLocked(canCommit, onLockedResult) {
                findExisting(attachmentId, accountRef, groupIdHex, domain, candidateIds)
            }?.let { return it }

        val owned = AtomicReference<String?>(null)
        var handedOff = false
        try {
            val read = acquirePermittedUriSource(contentResolver, sources, uri, readLimits, owned, readGate)
            val staged =
                when (read) {
                    ProviderReadResult.TimedOut,
                    ProviderReadResult.Saturated,
                    -> return PhotoDraftStageResult.SourceTimedOut
                    is ProviderReadResult.Completed -> read.value ?: return PhotoDraftStageResult.SourceUnavailable
                }
            beforeCommit()
            return commitMutex.withOptionalLock {
                if (!canCommit()) return@withOptionalLock PhotoDraftStageResult.SourceUnavailable
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    val restored =
                        legacyOccurrenceIndex?.let {
                            findLegacyExisting(staged.lease.id, it, accountRef, groupIdHex, domain)
                        }
                    // The restored draft keeps its own lease; this pick's reference is released below.
                    val outcome =
                        if (restored != null) {
                            PhotoDraftStageResult.Success(restored)
                        } else {
                            handedOff = true
                            stageLease(
                                leaseId = staged.lease.id,
                                sourceBytes = staged.sourceBytes,
                                attachmentId = attachmentId,
                                accountRef = accountRef,
                                groupIdHex = groupIdHex,
                                quality = quality,
                                domain = domain,
                            )
                        }
                    onLockedResult?.invoke(outcome)
                    outcome
                }
            }
        } finally {
            withContext(NonCancellable + ioDispatcher) { finishOwned(owned, handedOff) }
        }
    }

    /**
     * Byte entry point used by already-materialized sources and deterministic tests. Its decodes run in the outgoing
     * worker of [pick]'s draft, fixed before the first suspension, the pick being the attachment itself unless the
     * caller names its composer slot.
     */
    @Suppress("LongParameterList") // The draft identity, its source, its quality and the pick that keys its worker.
    suspend fun stageBytes(
        sourceBytes: ByteArray,
        attachmentId: String,
        accountRef: String,
        groupIdHex: String,
        quality: MediaQuality,
        pick: String = attachmentId,
    ): PhotoDraftStageResult {
        val domain = outgoingDomain(pick)
        findExisting(attachmentId, accountRef, groupIdHex, domain)?.let { return it }
        val owned = AtomicReference<String?>(null)
        var handedOff = false
        try {
            val staged =
                acquireSource(owned) { sources.stageBytes(sourceBytes, pinInFlight = true) }
                    ?: return PhotoDraftStageResult.SourceUnavailable
            handedOff = true
            return stageLease(
                leaseId = staged.lease.id,
                sourceBytes = staged.sourceBytes,
                attachmentId = attachmentId,
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                quality = quality,
                domain = domain,
            )
        } finally {
            withContext(NonCancellable + ioDispatcher) { finishOwned(owned, handedOff) }
        }
    }

    /**
     * Stages a source on the IO dispatcher and records its lease in [owned] before the dispatcher hands back. A
     * cancellation that lands after the store took its reference still leaves the lease where the caller's cleanup
     * finds it, so an abandoned pick never keeps its source.
     */
    private suspend fun acquireSource(
        owned: AtomicReference<String?>,
        stage: () -> EditorSourceStageResult,
    ): EditorSourceStageResult.Success? =
        runCatchingException {
            withContext(ioDispatcher) {
                (stage() as? EditorSourceStageResult.Success)?.also { owned.set(it.lease.id) }
            }
        }.getOrNull()

    /**
     * Releases the in-flight pin on [owned], and releases its lease too when it was never handed to [stageLease].
     */
    private fun finishOwned(
        owned: AtomicReference<String?>,
        handedOff: Boolean,
    ) {
        val leaseId = owned.getAndSet(null) ?: return
        if (!handedOff) runCatching { sources.release(leaseId) }
        runCatching { sources.unpinInFlight(leaseId) }
    }

    /**
     * One transaction owns inspection, Original fallback, MDK commit and lease cleanup, decoding in [domain]. It
     * prepares [sourceBytes], the plaintext [leaseId] just stored, so a pick never decrypts its own source again, and
     * renders them from the one inspection made here.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun stageLease(
        leaseId: String,
        sourceBytes: ByteArray,
        attachmentId: String,
        accountRef: String,
        groupIdHex: String,
        quality: MediaQuality,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    ): PhotoDraftStageResult {
        var committed = false
        try {
            val inspected = renderer.inspect(sourceBytes, domain)
            if (inspected is PhotoEditorInspectResult.Failure) {
                return PhotoDraftStageResult.NotEditable(inspected.reason)
            }
            val source = inspected as PhotoEditorInspectResult.Success
            val attachment =
                originalAttachment(sourceBytes, attachmentId, quality, domain)
                    ?: run {
                        val rendered = renderer.render(sourceBytes, PhotoEditRecipe.Original, quality, domain, source)
                        if (rendered !is PhotoEditorRenderResult.Success) {
                            return PhotoDraftStageResult.SourceUnavailable
                        }
                        MessageDraftAttachmentFfi(
                            id = attachmentId,
                            fileName = OutgoingMediaNames.randomFileName(rendered.image.fileExtension),
                            mediaType = rendered.image.mediaType,
                            plaintext = rendered.image.bytes,
                            dim = "${rendered.image.width}x${rendered.image.height}",
                            thumbhash = rendered.image.thumbhash,
                            durationSeconds = null,
                            waveformSamples = emptyList(),
                        )
                    }
            val digest = attachment.editorDigest()
            val pending =
                EditorAttachmentSession(
                    accountRef = accountRef,
                    groupIdHex = groupIdHex,
                    attachmentId = attachment.id,
                    attachmentDigest = digest,
                    sourceLeaseId = leaseId,
                    qualityPreference = quality.preferenceValue,
                    recipe = PhotoEditRecipe.Original,
                    phase = EditorSessionPhase.Pending,
                    updatedAtMs = 0L,
                )
            currentCoroutineContext().ensureActive()
            return commitStagedAttachment(
                drafts,
                accountRef,
                groupIdHex,
                attachment,
                pending,
                onSuccess = {
                    committed = true
                    PhotoDraftStageResult.Success(
                        DraftBackedPhoto(
                            attachment = attachment,
                            attachmentDigest = digest,
                            sourceLeaseId = leaseId,
                            sourceInfo = source.source,
                            recipe = PhotoEditRecipe.Original,
                            quality = quality,
                        ),
                    )
                },
                onRecoverDuplicate = { reread -> recover(reread, accountRef, groupIdHex, domain) },
            )
        } finally {
            // Cancellation and every pre-commit failure must relinquish the
            // new reference. Once MDK + the session record commit, the draft
            // owns that reference until removal or successful supersession.
            if (!committed) {
                withContext(NonCancellable + ioDispatcher) { runCatching { sources.release(leaseId) } }
            }
        }
    }

    /** The Original-quality attachment for the user's own pick, inspected in its draft's outgoing [domain]. */
    private fun originalAttachment(
        sourceBytes: ByteArray,
        attachmentId: String,
        quality: MediaQuality,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    ): MessageDraftAttachmentFfi? {
        if (!quality.preservesOriginalImageBytes) return null
        val original =
            MediaPipeline.prepareOriginalImageForUpload(sourceBytes, null, domain)
                as? MediaPipeline.OriginalImageReadResult.Success
                ?: return null
        return MessageDraftAttachmentFfi(
            id = attachmentId,
            fileName = original.image.fileName,
            mediaType = original.image.mediaType,
            plaintext = original.image.bytes,
            dim = original.image.dim,
            thumbhash = original.image.thumbhash,
            durationSeconds = null,
            waveformSamples = emptyList(),
        )
    }

    suspend fun remove(
        accountRef: String,
        groupIdHex: String,
        photo: DraftBackedPhoto,
    ) {
        removeAttachment(accountRef, groupIdHex, photo.attachment.id, photo.attachmentDigest, photo.sourceLeaseId)
    }

    /** Removes the exact native attachment and reconciles its editor lease against remaining sessions after commit. */
    @Suppress("LongParameterList") // Draft identity, expected digest, fallback lease, and optional test hook.
    suspend fun removeAttachment(
        accountRef: String,
        groupIdHex: String,
        attachmentId: String,
        expectedDigest: String? = null,
        fallbackLeaseId: String? = null,
        afterRemove: suspend () -> Unit = {},
    ): MessageDraftMutationResult {
        val result = drafts.removeAttachment(accountRef, groupIdHex, attachmentId, expectedDigest)
        if (result is MessageDraftMutationResult.Success) {
            afterRemove()
            val lease = result.previousEditorSession?.sourceLeaseId ?: fallbackLeaseId
            if (lease != null) {
                withContext(NonCancellable + ioDispatcher) {
                    runCatching { sources.releaseForRemovedSession(lease, sessions) }
                }
            }
        }
        return result
    }

    /** Reopens [attachment]'s committed editor session, inspecting its source in its pick's draft's [domain]. */
    private suspend fun recover(
        attachment: MessageDraftAttachmentFfi,
        accountRef: String,
        groupIdHex: String,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    ): DraftBackedPhoto? {
        val digest = attachment.editorDigest()
        val session =
            runCatching { sessions.committed(accountRef, groupIdHex, attachment.id, digest) }
                .getOrNull()
                ?: return null
        val sourceBytes =
            runCatchingException {
                withContext(ioDispatcher) { sources.bytes(session.sourceLeaseId) }
            }.getOrNull() ?: return null
        val inspected = renderer.inspect(sourceBytes, domain) as? PhotoEditorInspectResult.Success ?: return null
        return DraftBackedPhoto(
            attachment = attachment,
            attachmentDigest = digest,
            sourceLeaseId = session.sourceLeaseId,
            sourceInfo = inspected.source,
            recipe = session.recipe,
            quality = MediaQuality.fromPreference(session.qualityPreference),
            restoredFromNative = true,
        )
    }

    /**
     * The draft's existing attachment matching [candidateIds], recovered in [domain], or null when absent. Reads
     * only the candidates' bodies, so a pick never rereads the photos already in the draft.
     */
    private suspend fun findExisting(
        attachmentId: String,
        accountRef: String,
        groupIdHex: String,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
        candidateIds: Set<String> = setOf(attachmentId),
    ): PhotoDraftStageResult? {
        val currentResult = drafts.draftWithBodiesOf(accountRef, groupIdHex, candidateIds)
        if (currentResult.isFailure) return PhotoDraftStageResult.DraftUnavailable
        val existing =
            currentResult
                .getOrNull()
                ?.mediaAttachments
                ?.firstOrNull { it.id in candidateIds }
                ?: return null
        val recovered = recover(existing, accountRef, groupIdHex, domain)
        return recovered?.let { PhotoDraftStageResult.Success(it) }
            ?: PhotoDraftStageResult.PreparedOnly(
                DraftPreparedPhoto(
                    attachment = existing,
                    attachmentDigest = existing.editorDigest(),
                    restoredFromNative = true,
                ),
            )
    }

    /**
     * Old saved-state payloads retained only URI order, so their random slot ID
     * cannot be reconstructed. Match the materialized source lease back to the
     * persisted attachment/session at the same duplicate occurrence instead of
     * appending a second draft attachment. The match is inspected in [domain].
     */
    private suspend fun findLegacyExisting(
        sourceLeaseId: String,
        occurrenceIndex: Int,
        accountRef: String,
        groupIdHex: String,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    ): DraftBackedPhoto? {
        if (occurrenceIndex < 0) return null
        val attachments =
            drafts
                .draft(accountRef, groupIdHex)
                .getOrNull()
                ?.mediaAttachments
                .orEmpty()
        var matchingOccurrence = 0
        attachments.forEach { attachment ->
            val digest = attachment.editorDigest()
            val session = sessions.committed(accountRef, groupIdHex, attachment.id, digest)
            if (session?.sourceLeaseId == sourceLeaseId) {
                if (matchingOccurrence == occurrenceIndex) {
                    return recover(attachment, accountRef, groupIdHex, domain)
                }
                matchingOccurrence++
            }
        }
        return null
    }
}

private const val STAGED_ATTACHMENT_PREFIX = "photo-"
private const val STAGED_ATTACHMENT_DIGEST_BYTES = 16
private val STAGED_PHOTO_ATTACHMENT_ID = Regex("^photo-[0-9a-f]{32}$")

/** Stable native draft ID for one photo slot; already-hashed restored/imported IDs return unchanged. */
internal fun stagedPhotoAttachmentId(
    accountRef: String,
    groupIdHex: String,
    attachmentSlotId: String,
): String {
    if (STAGED_PHOTO_ATTACHMENT_ID.matches(attachmentSlotId)) return attachmentSlotId
    val digest = MessageDigest.getInstance("SHA-256")
    listOf(accountRef, groupIdHex, attachmentSlotId).forEach { value ->
        digest.update(value.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
    }
    return STAGED_ATTACHMENT_PREFIX +
        digest
            .digest()
            .take(STAGED_ATTACHMENT_DIGEST_BYTES)
            .joinToString("") { "%02x".format(it) }
}
