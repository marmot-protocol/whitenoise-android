package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.runCatchingException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface PhotoEditorCommitResult {
    /**
     * The edit replaced the draft's attachment with [attachment]. The saved draft is not carried: its other
     * attachments come back without their bodies, so the caller keeps its own copy of them.
     */
    data class Success(
        val attachment: MessageDraftAttachmentFfi,
        val outputPlan: PhotoEditorOutputPlan,
        val sessionRecoveryPending: Boolean,
    ) : PhotoEditorCommitResult

    data object SourceUnavailable : PhotoEditorCommitResult

    data class RenderFailed(
        val result: PhotoEditorRenderResult,
    ) : PhotoEditorCommitResult

    data object StaleAttachment : PhotoEditorCommitResult

    data object MissingAttachment : PhotoEditorCommitResult

    data object SessionPersistenceFailed : PhotoEditorCommitResult

    data class DraftFailure(
        val cause: Throwable,
    ) : PhotoEditorCommitResult
}

internal class PhotoEditorCommitter(
    private val sources: EditorSourceStore,
    private val renderer: PhotoEditorRenderer,
    private val drafts: MessageDraftRepository,
    private val sourceDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Keeps cancellation checks, native draft mutation, and lease handoff in one commit transaction. */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    suspend fun commit(
        accountRef: String,
        groupIdHex: String,
        currentAttachment: MessageDraftAttachmentFfi,
        expectedDigest: String,
        sourceLeaseId: String,
        recipe: PhotoEditRecipe,
        quality: MediaQuality,
        domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
            dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
    ): PhotoEditorCommitResult {
        val sourceBytes =
            runCatchingException {
                withContext(sourceDispatcher) { sources.bytes(sourceLeaseId) }
            }.getOrNull() ?: return PhotoEditorCommitResult.SourceUnavailable
        currentCoroutineContext().ensureActive()
        // The render runs in the pick's draft's shared outgoing worker, which only that draft's picks reach.
        val rendered = renderer.render(sourceBytes, recipe, quality, domain)
        if (rendered !is PhotoEditorRenderResult.Success) {
            return PhotoEditorCommitResult.RenderFailed(rendered)
        }
        currentCoroutineContext().ensureActive()
        val replacement =
            MessageDraftAttachmentFfi(
                id = currentAttachment.id,
                fileName = editedFileName(currentAttachment.fileName, rendered.image.fileExtension),
                mediaType = rendered.image.mediaType,
                plaintext = rendered.image.bytes,
                dim = "${rendered.image.width}x${rendered.image.height}",
                thumbhash = rendered.image.thumbhash,
                durationSeconds = null,
                waveformSamples = emptyList(),
            )
        val pendingSession =
            EditorAttachmentSession(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                attachmentId = replacement.id,
                attachmentDigest = replacement.editorDigest(),
                sourceLeaseId = sourceLeaseId,
                qualityPreference = quality.preferenceValue,
                recipe = recipe,
                phase = EditorSessionPhase.Pending,
                updatedAtMs = 0L,
            )
        currentCoroutineContext().ensureActive()
        return when (
            val result =
                drafts.replaceAttachment(
                    accountRef = accountRef,
                    groupIdHex = groupIdHex,
                    attachmentId = currentAttachment.id,
                    expectedDigest = expectedDigest,
                    replacement = replacement,
                    pendingSession = pendingSession,
                )
        ) {
            is MessageDraftMutationResult.Success -> {
                if (result.draft == null) return PhotoEditorCommitResult.MissingAttachment
                val previousLease = result.previousEditorSession?.sourceLeaseId
                if (!result.editorSessionRecoveryPending && previousLease != null && previousLease != sourceLeaseId) {
                    withContext(NonCancellable + sourceDispatcher) {
                        runCatching { drafts.releaseRemovedLease(sources, previousLease) }
                    }
                }
                PhotoEditorCommitResult.Success(
                    attachment = replacement,
                    outputPlan = rendered.plan,
                    sessionRecoveryPending = result.editorSessionRecoveryPending,
                )
            }
            MessageDraftMutationResult.StaleAttachment -> PhotoEditorCommitResult.StaleAttachment
            MessageDraftMutationResult.MissingAttachment -> PhotoEditorCommitResult.MissingAttachment
            MessageDraftMutationResult.SessionPersistenceFailed -> PhotoEditorCommitResult.SessionPersistenceFailed
            is MessageDraftMutationResult.Failure -> PhotoEditorCommitResult.DraftFailure(result.cause)
            MessageDraftMutationResult.DuplicateAttachment,
            MessageDraftMutationResult.InvalidEditorSession,
            ->
                PhotoEditorCommitResult.DraftFailure(
                    IllegalStateException("Editor produced an invalid attachment mutation"),
                )
        }
    }
}

private fun editedFileName(
    original: String,
    extension: String,
): String {
    val safe = MediaPipeline.safeDisplayName(original)
    val dot = safe.lastIndexOf('.')
    val stem = (if (dot > 0) safe.substring(0, dot) else safe).take(96).ifBlank { "image" }
    return "$stem-edited.$extension"
}
