package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentDispatchGuard
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentOpener
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.acquireMediaFileForExternalOpen
import dev.ipf.whitenoise.android.ui.conversation.media.captureAttachmentRemovalFence
import dev.ipf.whitenoise.android.ui.conversation.media.launchAttachmentSave
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentFile
import dev.ipf.whitenoise.android.ui.conversation.media.presentMediaSaveOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.releaseHandoffIfUndispatched
import dev.ipf.whitenoise.android.ui.conversation.media.saveDocumentWithFallback
import java.io.File

/**
 * Saves a library file to Downloads, or through [fallback] when MediaStore is unavailable, and reports the outcome
 * through the app. [launchAttachmentSave] owns the save, so it finishes and reports after its row or the library is
 * gone. A destination picker needed only once the library has closed cannot open, which reports a failed save.
 */
internal fun saveLibraryFile(
    context: Context,
    controller: ConversationController,
    row: SharedMediaRow,
    fallback: DocumentSaveFallback,
) = controller.launchAttachmentSave(
    messageIdHex = row.messageIdHex,
    attachmentIndex = row.attachmentIndex,
    reference = row.reference,
    save = { beforePublish ->
        saveDocumentWithFallback(
            context = context,
            source = fetchLibraryFileForSave(context, controller, row),
            fileName = row.reference.fileName,
            mediaType = row.reference.mediaType,
            fallback = fallback,
            beforePublish = beforePublish,
        )
    },
    report = { outcome ->
        controller.appState.presentMediaSaveOutcome(
            outcome = outcome,
            successTitleRes = R.string.shared_media_saved,
            failureTitleRes = R.string.shared_media_save_failed,
            operationCode = "MEDIA_LIBRARY_FILE_SAVE",
        )
    },
)

/** Materializes the row's document for saving by streaming it, whatever its size. */
private suspend fun fetchLibraryFileForSave(
    context: Context,
    controller: ConversationController,
    row: SharedMediaRow,
): File =
    materializeDocumentFile(
        context = context,
        controller = controller,
        messageIdHex = row.messageIdHex,
        attachmentIndex = row.attachmentIndex,
        reference = row.reference,
        retained = row.retainedLibraryFileBytes(controller),
        requireVerification = false,
    )

/** Acquires a shared-media file for external open via MDK handoff lease (or legacy fallback for optimistic bytes). */
internal suspend fun fetchLibraryFileForOpen(
    context: Context,
    controller: ConversationController,
    row: SharedMediaRow,
): File =
    acquireMediaFileForExternalOpen(
        context = context,
        controller = controller,
        messageIdHex = row.messageIdHex,
        attachmentIndex = row.attachmentIndex,
        reference = row.reference,
        mine = row.mine,
    )

/** Opens a cached shared-media file with a message-removal fence captured before materialization. */
internal suspend fun openLibraryFileRow(
    appState: WhiteNoiseAppState,
    row: SharedMediaRow,
    fetchFile: suspend () -> File,
    openAttachment: AttachmentOpener,
) {
    val removalFence = captureAttachmentRemovalFence(row.messageIdHex, row.reference.ciphertextSha256)
    val file =
        runCatchingCancellable { fetchFile() }
            .onFailure { error ->
                appState.presentFailure(R.string.media_couldnt_open, "MEDIA_LIBRARY_FILE_OPEN", error)
            }.getOrNull()
    try {
        if (file != null && removalFence.isCurrent()) {
            val guard = AttachmentDispatchGuard(canDispatch = removalFence::isCurrent, removalFence = removalFence)
            runCatchingCancellable {
                openAttachment(file, row.reference.mediaType, row.reference.fileName, null, guard)
            }.onSuccess { outcome ->
                if (removalFence.isCurrent()) appState.presentLibraryFileOpenOutcome(outcome)
            }.onFailure { error ->
                appState.presentFailure(R.string.media_couldnt_open, "MEDIA_LIBRARY_FILE_OPEN", error)
            }
        }
    } finally {
        file.releaseHandoffIfUndispatched()
    }
}
