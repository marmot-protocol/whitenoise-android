package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftFileCopy
import dev.ipf.whitenoise.android.state.DraftStoredFile
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfMetadataChoices
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_DISK_RESERVE_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.StoredComposerPdf
import dev.ipf.whitenoise.android.ui.conversation.media.StoredPdfRead
import dev.ipf.whitenoise.android.ui.conversation.media.documentReaderDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.prepareStagingDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.scrubPdfMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import java.io.File
import java.nio.file.Files

/** Routes a blocked stored-PDF inspection through the conversation's existing attachment notice. */
internal fun ConversationMediaSender.createStoredPdfChoices(): ComposerPdfMetadataChoices =
    ComposerPdfMetadataChoices(storedPdfSource()) {
        appState.present(R.string.media_attachment_unavailable)
    }

/** Reads the selected native document for the shelf under the same account and chat as send preparation. */
private fun ConversationMediaSender.storedPdfSource(): StoredComposerPdf =
    StoredComposerPdf { document, use ->
        val account = controller.boundAccountRef
        if (account == null) {
            StoredPdfRead.Unavailable
        } else {
            val group = controller.group.groupIdHex
            appState.marmotIo { withStoredComposerPdf(context.cacheDir, account, group, document, use) }
        }
    }

/** Lends the draft PDF's actual bytes, deleting the private copy on cancellation or after [use]. Call off Main. */
internal suspend fun MarmotInterface.withStoredComposerPdf(
    cacheDir: File,
    account: String,
    group: String,
    document: DraftPreparedPhoto,
    use: suspend (File) -> Unit,
): StoredPdfRead {
    if (document.storedBytes <= 0L) return StoredPdfRead.Unavailable
    val stored = DraftStoredFile(document.attachment.id, document.storedBytes)
    val draft = DraftFileCopy(this, account, group, stored)
    return when (draft.pdfHeader()) {
        true -> copyStoredComposerPdf(cacheDir, draft, document.storedBytes, use)
        false -> StoredPdfRead.NotPdf
        null -> StoredPdfRead.Unavailable
    }
}

/** Gives the metadata reader one private snapshot within the native file size and existing disk reserve. */
private suspend fun copyStoredComposerPdf(
    cacheDir: File,
    draft: DraftFileCopy,
    storedBytes: Long,
    use: suspend (File) -> Unit,
): StoredPdfRead {
    val directory = documentReaderDirectory(cacheDir)
    val enoughSpace = usableSpaceFor(directory) - FILE_BACKED_DISK_RESERVE_BYTES >= storedBytes
    if (!enoughSpace || !prepareStagingDirectory(directory)) {
        return StoredPdfRead.Unavailable
    }
    val file = Files.createTempFile(directory.toPath(), "draft-pdf-", ".pdf").toFile()
    return try {
        if (draft.into(file)) {
            use(file)
            StoredPdfRead.Read
        } else {
            StoredPdfRead.Unavailable
        }
    } finally {
        file.delete()
    }
}

/** Stored PDFs need the same privacy policy before they can take the direct native draft upload path. */
@Suppress("LongParameterList", "ReturnCount") // In-memory attachments and unbound conversations need no copy.
internal suspend fun WhiteNoiseAppState.prepareStoredPdfForSend(
    controller: ConversationController,
    attachment: PendingAttachment,
    allowFileBacked: Boolean,
    keepMetadata: Boolean,
    budget: () -> FileBackedPickBudget?,
): DocumentReadOutcome? {
    val stored = attachment.draftFile ?: return null
    val account = controller.boundAccountRef ?: return null
    return marmotIo {
        val draft = DraftFileCopy(this, account, controller.group.groupIdHex, stored)
        if (!draft.isPdf()) return@marmotIo null
        if (!allowFileBacked) {
            return@marmotIo DocumentReadOutcome(emptyList(), setOf(DocumentReadFailure.TOO_LARGE), false, 0L)
        }
        val pick =
            budget()?.stageStored(stored.byteCount, draft::into) { source ->
                if (!keepMetadata) source.scrubPdfMetadata()
                true
            }
        val staged =
            pick?.source?.let { attachment.copy(sourceFile = it, draftFile = null, nativeDraftFileBody = stored) }
        DocumentReadOutcome(
            listOfNotNull(staged),
            if (staged == null) setOf(pick?.failure.toDocumentReadFailure()) else emptySet(),
            false,
            0L,
        )
    }
}
