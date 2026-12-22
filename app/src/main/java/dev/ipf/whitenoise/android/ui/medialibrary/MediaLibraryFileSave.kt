package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentDispatchGuard
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentOpener
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentDestinationCancelledException
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.acquireMediaFileForExternalOpen
import dev.ipf.whitenoise.android.ui.conversation.media.attachmentExportOwnerCheck
import dev.ipf.whitenoise.android.ui.conversation.media.captureAttachmentRemovalFence
import dev.ipf.whitenoise.android.ui.conversation.media.presentMediaSaveOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.releaseHandoffIfUndispatched
import dev.ipf.whitenoise.android.ui.conversation.media.saveDocumentWithFallback
import dev.ipf.whitenoise.android.ui.conversation.media.trackAttachmentSave
import java.io.File

/**
 * Saves a library file to Downloads, or through [fallback] when MediaStore is unavailable, and reports the outcome.
 * The save is fenced to the conversation's account: retiring it while the file is written removes the unfinished
 * entry instead of publishing it, and Sign Out & Wipe waits for that before it reports.
 */
internal suspend fun saveLibraryFile(
    context: Context,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    row: SharedMediaRow,
    fallback: DocumentSaveFallback,
    fetchFile: suspend () -> File,
) {
    val requireOwner = controller.attachmentExportOwnerCheck()
    val outcome =
        try {
            runCatchingCancellable {
                val saved =
                    trackAttachmentSave(controller.conversationAccountRef) {
                        saveDocumentWithFallback(
                            context = context,
                            source = fetchFile(),
                            fileName = row.reference.fileName,
                            mediaType = row.reference.mediaType,
                            fallback = fallback,
                            beforePublish = requireOwner,
                        )
                    }
                check(saved) { "MediaStore save returned false" }
            }
        } catch (cancelled: DocumentDestinationCancelledException) {
            Result.failure(cancelled)
        }
    appState.presentMediaSaveOutcome(
        outcome = outcome,
        successTitleRes = R.string.shared_media_saved,
        failureTitleRes = R.string.shared_media_save_failed,
        operationCode = "MEDIA_LIBRARY_FILE_SAVE",
    )
}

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
