package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Saves every accepted attachment under its protocol index; one failure does not stop the rest. Retiring the
 * conversation's account cancels the batch, removing an entry still being written and keeping completed saves.
 * Switching to another account does not stop it.
 */
internal suspend fun saveMessageMediaAttachments(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachments: List<IndexedAttachment>,
    mine: Boolean,
    documentSaveFallback: DocumentSaveFallback? = null,
): MessageAttachmentSaveSummary =
    trackAttachmentSave(
        account = controller.conversationAccountRef,
        attachments = attachments.mapTo(mutableSetOf()) { controller.savedAttachmentKey(messageIdHex, it.index) },
    ) {
        var savedCount = 0
        var firstFailure: Throwable? = null
        val saveContext =
            MessageAttachmentSaveContext(
                androidContext = context,
                controller = controller,
                messageIdHex = messageIdHex,
                mine = mine,
                documentSaveFallback = documentSaveFallback,
                requireOwner = controller.attachmentExportOwnerCheck(),
            )
        attachments.forEach { (attachmentIndex, reference) ->
            val result =
                runCatching<Boolean> {
                    saveMessageMediaAttachment(saveContext, attachmentIndex, reference)
                }.mapCatching { saved ->
                    check(saved) { "MediaStore save returned false" }
                    true
                }.onFailure {
                    it.rethrowParentCancellation()
                }
            val saved = result.getOrDefault(false)
            if (saved) savedCount += 1
            if (!saved) firstFailure = preferSubstantiveSaveFailure(firstFailure, result.exceptionOrNull())
        }
        MessageAttachmentSaveSummary(
            savedCount = savedCount,
            totalCount = attachments.size,
            firstFailure = firstFailure,
        )
    }

internal fun Throwable.rethrowParentCancellation() {
    when (this) {
        is DocumentDestinationCancelledException -> Unit
        is kotlinx.coroutines.CancellationException -> throw this
    }
}

private data class MessageAttachmentSaveContext(
    val androidContext: Context,
    val controller: ConversationController,
    val messageIdHex: String,
    val mine: Boolean,
    val documentSaveFallback: DocumentSaveFallback?,
    val requireOwner: () -> Unit,
)

private suspend fun saveMessageMediaAttachment(
    context: MessageAttachmentSaveContext,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): Boolean {
    context.requireOwner()
    val resolvedReference =
        if (context.mine) {
            reference
        } else {
            context.controller.authoritativeAttachmentReference(
                context.messageIdHex,
                attachmentIndex,
                reference,
            )
        }
    return when {
        MediaReferenceSupport.isVideoMedia(resolvedReference) ->
            saveMessageVideoAttachment(context, attachmentIndex, resolvedReference)
        MediaReferenceSupport.isImageMedia(resolvedReference) ->
            saveMessageImageAttachment(context, attachmentIndex, resolvedReference)
        else -> saveMessageDocumentAttachment(context, attachmentIndex, resolvedReference)
    }
}

/** Saves one video to the gallery from a materialized file, never a whole-array read. */
private suspend fun saveMessageVideoAttachment(
    context: MessageAttachmentSaveContext,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): Boolean {
    val saved =
        withMaterializedVideoFile(
            context = context.androidContext,
            controller = context.controller,
            messageIdHex = context.messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = context.mine,
        ) { video ->
            withContext(Dispatchers.IO) {
                saveVideoToGallery(
                    context = context.androidContext,
                    source = video.file,
                    fileName = video.fileName,
                    mediaType = video.mediaType,
                    beforePublish = video.publishGate(context.requireOwner),
                )
            }
        }
    return saved
}

/**
 * Saves one image's whole verified file to the gallery, streamed from its source so an image of any size is never
 * read into one array. A pending own send still uses its retained in-memory bytes.
 */
private suspend fun saveMessageImageAttachment(
    context: MessageAttachmentSaveContext,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): Boolean =
    attachmentSource(
        controller = context.controller,
        messageIdHex = context.messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        mine = context.mine,
    ).use { source ->
        withContext(Dispatchers.IO) {
            saveAttachmentToMediaStore(
                context = context.androidContext,
                source = source,
                fileName = reference.fileName,
                mediaType = reference.mediaType,
                beforePublish = context.requireOwner,
            )
        }
    }

/**
 * Saves one document to Downloads from a materialized file, preferring the sender's in-memory retry bytes
 * and otherwise streaming the native source, so a document larger than the preview budget still saves.
 */
private suspend fun saveMessageDocumentAttachment(
    context: MessageAttachmentSaveContext,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): Boolean {
    val retained =
        if (context.mine) {
            context.controller
                .pendingAttachmentsList(context.messageIdHex)
                .getOrNull(attachmentIndex)
                ?.inMemoryBytes
        } else {
            null
        }
    val file =
        materializeDocumentFile(
            context = context.androidContext,
            controller = context.controller,
            messageIdHex = context.messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            retained = retained,
            requireVerification = false,
        )
    return saveDocumentWithFallback(
        context = context.androidContext,
        source = file,
        fileName = reference.fileName,
        mediaType = reference.mediaType,
        fallback = context.documentSaveFallback,
        beforePublish = context.requireOwner,
    )
}
