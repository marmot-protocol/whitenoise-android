package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.readmitRemovedLibraryDocument
import dev.ipf.whitenoise.android.state.retryRemovedLibraryDownload
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentOpener
import dev.ipf.whitenoise.android.ui.conversation.media.captureAttachmentRemovalFence
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentFile
import java.io.File

/** The sender's local retry bytes for this row, or null when the native source owns its bytes. */
internal fun SharedMediaRow.retainedLibraryFileBytes(controller: ConversationController): ByteArray? =
    if (mine) {
        controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.inMemoryBytes
    } else {
        null
    }

/** One Shared media tap either downloads the source or opens the already downloaded file. */
internal suspend fun handleLibraryFileTap(
    context: Context,
    controller: ConversationController,
    row: SharedMediaRow,
    openAttachment: AttachmentOpener,
    fetchFile: suspend () -> File,
) {
    val downloaded =
        row.retainedLibraryFileBytes(controller) != null ||
            controller.hasCachedAttachmentAfterHydration(row.messageIdHex, row.attachmentIndex)
    if (downloaded) {
        openLibraryFileRow(controller.appState, row, fetchFile, openAttachment)
    } else {
        downloadLibraryFile(context, controller, row.messageIdHex, row.attachmentIndex, row.reference)
    }
}

/** Downloads a missing source without opening it. A later tap opens the cached file. */
internal suspend fun downloadLibraryFile(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
) {
    val appState = controller.appState
    val removalFence = captureAttachmentRemovalFence(messageIdHex, reference.ciphertextSha256)
    val ticket = appState.attachmentUserActions.ticket()
    runCatchingCancellable {
        retryRemovedLibraryDownload(
            fetch = {
                // A viewer copy alone cannot satisfy a download. It needs the current native verdict.
                materializeDocumentFile(
                    context,
                    controller,
                    messageIdHex,
                    attachmentIndex,
                    reference,
                    retained = null,
                    requireVerification = true,
                )
            },
            readmit = {
                removalFence.isCurrent() &&
                    controller.readmitRemovedLibraryDocument(messageIdHex, attachmentIndex, ticket) &&
                    removalFence.isCurrent()
            },
        )
    }.onFailure { error ->
        if (controller.ownsRetainedForegroundPresentation && removalFence.isCurrent()) {
            appState.presentFailure(R.string.media_couldnt_load, "MEDIA_LIBRARY_FILE_DOWNLOAD", error)
        }
    }
}
