package dev.ipf.whitenoise.android.media.editor

import android.graphics.Bitmap
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.runCatchingException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Pixel acquisition planning; editor rendering owns its output/marks/encoding lifetime. */
internal object PhotoEditorDecoder {
    data class DecodeSpec(
        val region: dev.ipf.whitenoise.android.media.sandbox.MediaImageRegion?,
        val edge: Int,
        val capacity: Int,
        val dimensions: Pair<Int, Int>,
    )

    fun plan(
        source: PhotoEditorSourceInfo,
        geometry: PhotoEditGeometry,
    ): DecodeSpec? {
        val fullEdge = decodeLongEdge(source, geometry)
        val region =
            if (fullEdge > MediaDecodePolicy.MAX_EDGE) {
                geometry.encodedCropRegion()
            } else {
                null
            }
        val edge = if (region == null) fullEdge else max(geometry.outputSize.width, geometry.outputSize.height)
        val capacity =
            MediaDecodePolicy
                .outputCapacity(edge)
                ?.takeIf { region == null || MediaDecodePolicy.regionSampleSize(region, edge) != null }
                ?: return null
        return DecodeSpec(
            region,
            edge,
            capacity,
            MediaPipeline.targetDimensions(
                region?.width ?: source.orientedSize.width,
                region?.height ?: source.orientedSize.height,
                edge,
            ),
        )
    }

    fun decode(
        sourceBytes: ByteArray,
        spec: DecodeSpec,
    ): Bitmap? =
        if (spec.region != null) {
            dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                .region(sourceBytes, spec.region, spec.edge)
        } else {
            MediaPipeline.decodeSampledBitmap(sourceBytes, spec.edge, honorExifOrientation = true)
        }

    private fun decodeLongEdge(
        source: PhotoEditorSourceInfo,
        geometry: PhotoEditGeometry,
    ): Int {
        val cropWidth = source.orientedSize.width * geometry.recipe.crop.width
        val cropHeight = source.orientedSize.height * geometry.recipe.crop.height
        val naturalWidth = if (geometry.recipe.quarterTurnsClockwise % 2 == 0) cropWidth else cropHeight
        val naturalHeight = if (geometry.recipe.quarterTurnsClockwise % 2 == 0) cropHeight else cropWidth
        val scale =
            min(
                geometry.outputSize.width / naturalWidth.coerceAtLeast(1f),
                geometry.outputSize.height / naturalHeight.coerceAtLeast(1f),
            ).coerceAtMost(1f)
        return ceil(max(source.orientedSize.width, source.orientedSize.height) * scale)
            .toInt()
            .coerceAtLeast(max(geometry.outputSize.width, geometry.outputSize.height))
            .coerceAtMost(max(source.orientedSize.width, source.orientedSize.height))
    }
}

internal sealed interface PhotoEditorCommitResult {
    data class Success(
        val draft: MessageDraftFfi,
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
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    // The commit transaction keeps cancellation checks, MDK mutation, and lease handoff together.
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
                val draft = result.draft ?: return PhotoEditorCommitResult.MissingAttachment
                val previousLease = result.previousEditorSession?.sourceLeaseId
                if (!result.editorSessionRecoveryPending && previousLease != null && previousLease != sourceLeaseId) {
                    withContext(NonCancellable + sourceDispatcher) {
                        runCatching { sources.release(previousLease) }
                    }
                }
                PhotoEditorCommitResult.Success(
                    draft = draft,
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
