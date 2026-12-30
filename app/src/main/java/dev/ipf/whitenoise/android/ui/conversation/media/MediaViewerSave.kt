package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MEDIA_VIEWER_SAVE = "MEDIA_VIEWER_SAVE"

/**
 * Saves the viewer's [page] to the gallery through [launchAttachmentSave], so closing the viewer does not stop it.
 * [showInViewer] shows the result in the open viewer and returns false once the viewer has closed, when the app shows
 * the same result instead.
 */
internal fun saveMediaViewerPage(
    context: Context,
    controller: ConversationController,
    page: MediaViewerPage,
    showInViewer: (ToastSnackbarVisuals) -> Boolean,
) = controller.launchAttachmentSave(
    messageIdHex = page.messageIdHex,
    attachmentIndex = page.attachmentIndex,
    reference = page.reference,
    save = { beforePublish -> saveMediaViewerPageToGallery(context, controller, page, beforePublish) },
    report = { outcome ->
        val visuals =
            mediaSaveSnackbarVisuals(
                context = context,
                outcome = outcome,
                successTitleRes = R.string.media_saved,
                failureTitleRes = R.string.media_save_failed,
                operationCode = MEDIA_VIEWER_SAVE,
            )
        if (!showInViewer(visuals)) {
            controller.appState.presentMediaSaveOutcome(
                outcome = outcome,
                successTitleRes = R.string.media_saved,
                failureTitleRes = R.string.media_save_failed,
                operationCode = MEDIA_VIEWER_SAVE,
            )
        }
    },
)

/** Writes [page]'s photo or video to MediaStore and returns whether it was published. */
private suspend fun saveMediaViewerPageToGallery(
    context: Context,
    controller: ConversationController,
    page: MediaViewerPage,
    beforePublish: () -> Unit,
): Boolean {
    val ref = page.reference
    if (MediaReferenceSupport.isVideoMedia(ref)) {
        return withMaterializedVideoFile(context, controller, page.messageIdHex, page.attachmentIndex, ref, page.mine) {
            withContext(Dispatchers.IO) {
                saveVideoToGallery(context, it.file, it.fileName, it.mediaType, it.publishGate(beforePublish))
            }
        }
    }
    // Explicit Save streams the verified image into MediaStore, without the preview budget or a whole-image array.
    return attachmentSource(controller, page.messageIdHex, page.attachmentIndex, ref, page.mine).use { source ->
        withContext(Dispatchers.IO) {
            saveImageToGallery(context, source, ref.fileName, ref.mediaType, beforePublish)
        }
    }
}
