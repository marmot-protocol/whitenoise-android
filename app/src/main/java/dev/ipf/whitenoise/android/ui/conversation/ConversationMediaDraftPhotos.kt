@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Rect
import androidx.core.content.FileProvider
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.editor.DraftBackedPhoto
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditorCommitter
import dev.ipf.whitenoise.android.media.editor.PhotoEditorSourceFailure
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.PreparedPhotoPreview
import dev.ipf.whitenoise.android.ui.conversation.media.clearMediaTempFiles
import dev.ipf.whitenoise.android.ui.conversation.media.composerFileGeneration
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorStateHolder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

private val draftMediaCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal data class PhotoEditorMessages(
    val animationNotEditable: String,
    val sourceNotEditable: String,
    val sourceUnavailable: String,
    val saveFailed: String,
    val budgetExceeded: String = saveFailed,
)

internal data class ActivePhotoEditor(
    val slot: PendingMediaSlot,
    val photo: DraftBackedPhoto,
    val previewBitmap: Bitmap,
    val stateHolder: PhotoEditorStateHolder,
    val origin: Rect? = null,
)

/** The composer presentation file of one native draft attachment, named stably by its id, or null without one. */
internal fun draftPresentationFile(
    context: Context,
    attachment: MessageDraftAttachmentFfi,
    createDirectory: Boolean = true,
): File? =
    runCatching {
        val directory = File(context.cacheDir, "composer_paste/native_drafts")
        if (createDirectory) {
            composerFileGeneration.incrementAndGet()
            directory.mkdirs()
        }
        val safeExtension =
            attachment.fileName
                .substringAfterLast('.', "")
                .lowercase()
                .takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) }
                ?.let { ".$it" }
                .orEmpty()
        val stableName =
            UUID.nameUUIDFromBytes(attachment.id.toByteArray(StandardCharsets.UTF_8)).toString()
        File(directory, "$stableName$safeExtension")
    }.getOrNull()

/** The shelf URI of a presentation [file], shown under [attachment]'s file name. */
internal fun draftPresentationUri(
    context: Context,
    file: File,
    attachment: MessageDraftAttachmentFfi,
): Uri? =
    runCatching {
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
            MediaPipeline.safeDisplayName(attachment.fileName),
        )
    }.getOrNull()

/**
 * What a send carries for each prepared key: inline bytes, or a reference to the file the draft stores. A stored
 * entry whose size is not known yet is left out, so its send reads the shelf file instead.
 */
internal fun <K> Map<K, DraftPreparedPhoto>.sendableBodies(): Map<K, PendingAttachment> =
    filterValues { photo ->
        photo.attachment.hasInlineBody() || photo.storedBytes > 0L
    }.mapValues { (_, photo) -> photo.pendingAttachment() }

/** Previews from prepared bytes; a file-backed attachment has none and previews from its shelf file instead. */
internal fun preparedPhotoPreviews(
    backedPhotos: Map<String, DraftBackedPhoto>,
    preparedPhotos: Map<String, DraftPreparedPhoto>,
): Map<String, PreparedPhotoPreview> =
    backedPhotos.mapValues { (_, photo) ->
        PreparedPhotoPreview(
            revision = photo.attachmentDigest,
            bytes = photo.attachment.plaintext,
            mediaType = photo.attachment.mediaType,
        )
    } +
        preparedPhotos.filterValues { it.attachment.hasInlineBody() }.mapValues { (_, photo) ->
            PreparedPhotoPreview(
                revision = photo.attachmentDigest,
                bytes = photo.attachment.plaintext,
                mediaType = photo.attachment.mediaType,
            )
        }

/**
 * Deletes composer presentation copies off the main thread, also sweeping camera and paste files when [empty].
 * Cleanup stops once a later composer writes a file. A later cleanup, account wipe or cache clear can remove any
 * native draft presentation copies left behind.
 */
internal fun releaseDraftPresentationFiles(
    context: Context,
    empty: Boolean,
    scope: CoroutineScope = draftMediaCleanupScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    clearTempFiles: (Context, () -> Boolean) -> Unit = ::clearMediaTempFiles,
): Job {
    val appContext = context.applicationContext ?: context
    val departing = composerFileGeneration.get()
    val stillCurrent = { composerFileGeneration.get() == departing }
    return scope.launch(dispatcher) {
        if (empty) {
            clearTempFiles(appContext, stillCurrent)
        } else {
            runCatching {
                val drafts = File(appContext.cacheDir, "composer_paste/native_drafts")
                drafts.walkBottomUp().filter { stillCurrent() }.forEach(File::delete)
            }
        }
    }
}

/** Picks the shelf description that explains why a staged photo cannot be edited. */
internal fun nonEditablePhotoDescription(
    result: PhotoDraftStageResult.NotEditable,
    messages: PhotoEditorMessages,
): String =
    if (result.reason == PhotoEditorSourceFailure.Animated) {
        messages.animationNotEditable
    } else {
        messages.sourceNotEditable
    }

internal data class DraftPhotoEdit(
    val recipe: PhotoEditRecipe,
    val quality: MediaQuality,
)

/** Commits [edit] to the native draft, guarded by the backed photo's expected digest, rendering in [domain]. */
internal suspend fun PhotoEditorCommitter.commitPhoto(
    accountRef: String,
    groupIdHex: String,
    photo: DraftBackedPhoto,
    edit: DraftPhotoEdit,
    domain: MediaTrustDomain,
): PhotoEditorCommitResult =
    commit(
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        currentAttachment = photo.attachment,
        expectedDigest = photo.attachmentDigest,
        sourceLeaseId = photo.sourceLeaseId,
        recipe = edit.recipe,
        quality = edit.quality,
        domain = domain,
    )
