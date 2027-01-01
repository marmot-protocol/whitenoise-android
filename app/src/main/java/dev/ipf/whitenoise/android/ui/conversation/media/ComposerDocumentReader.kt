@file:Suppress("MatchingDeclarationName") // The staged reader host keeps its small selection value beside it.

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.media.sandbox.PdfPagePolicy
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.draftPresentationFile
import dev.ipf.whitenoise.android.ui.conversation.draftPresentationUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** URI locates a staged occurrence; referential artifact identity prevents same-URI replacements reviving it. */
internal class ComposerDocumentSelection(
    val uri: Uri,
    val prepared: DraftPreparedPhoto,
) {
    fun isCurrent(
        uris: List<Uri>,
        documents: Map<Uri, DraftPreparedPhoto>,
        sending: Boolean,
    ): Boolean = !sending && uri in uris && documents[uri] === prepared
}

/** The largest draft kept only as a file that its reader opens, or null for a reader that needs inline bytes. */
private fun DocumentAttachmentKind?.fileLimit(): Long? =
    when (this) {
        DocumentAttachmentKind.Pdf -> PdfPagePolicy.MAX_INPUT.toLong()
        DocumentAttachmentKind.Html -> HTML_READER_MAX_BYTES.toLong()
        null -> null
    }

/** The shelf can open inline reader types and a materialized draft PDF or HTML file within its reader's limit. */
internal fun composerDocumentReaderTarget(
    context: Context,
    uri: Uri,
    prepared: DraftPreparedPhoto?,
): AttachmentReaderTarget? {
    val document = prepared ?: return null
    val attachment = document.attachment
    return attachmentReaderTarget(attachment.mediaType, attachment.fileName)?.takeIf { target ->
        val limit = target.documentKind.fileLimit()
        attachment.hasInlineBody() ||
            (
                limit != null &&
                    document.storedBytes in 1..limit &&
                    draftPresentationFile(context, attachment, createDirectory = false)
                        ?.let { draftPresentationUri(context, it, attachment) } == uri
            )
    }
}

/** Lends the exact restored presentation file to the renderer without buffering or making another disk copy. */
internal suspend fun withComposerPdfFile(
    context: Context,
    document: DraftPreparedPhoto,
    use: suspend (File) -> Unit,
) {
    val attachment = document.attachment
    if (attachment.hasInlineBody()) {
        withPrivatePdfFile(context.cacheDir, { AttachmentPlaintext.Bytes(attachment.plaintext) }, use)
    } else {
        withContext(Dispatchers.IO) {
            use(composerPresentationFile(context, document, DocumentAttachmentKind.Pdf))
        }
    }
}

/** Lends the draft's HTML to the reader, from its inline bytes or the exact restored presentation file. */
internal suspend fun withComposerHtmlBytes(
    context: Context,
    document: DraftPreparedPhoto,
    use: suspend (HtmlReaderBytes) -> Unit,
) {
    val attachment = document.attachment
    use(
        if (attachment.hasInlineBody()) {
            readForHtmlReader(AttachmentPlaintext.Bytes(attachment.plaintext))
        } else {
            withContext(Dispatchers.IO) {
                HtmlReaderBytes(composerPresentationFile(context, document, DocumentAttachmentKind.Html))
            }
        },
    )
}

/** The stored copy of a file that is not sent yet, checked against the size the draft recorded. */
private fun composerPresentationFile(
    context: Context,
    document: DraftPreparedPhoto,
    kind: DocumentAttachmentKind,
): File {
    require(document.storedBytes in 1..checkNotNull(kind.fileLimit()))
    val file = checkNotNull(draftPresentationFile(context, document.attachment, createDirectory = false))
    check(file.isFile && file.length() == document.storedBytes)
    return file
}

/** Opens a file that is not sent yet in the same reader as a received one, without sharing or saving. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerDocumentReader(
    selection: ComposerDocumentSelection,
    appState: WhiteNoiseAppState,
    account: String,
    sourceIsCurrent: () -> Boolean,
    onDismiss: () -> Unit,
) {
    val current = rememberUpdatedState(sourceIsCurrent)
    val actions =
        remember(selection) {
            TextAttachmentNativeActions(sourceIsCurrent = { current.value() }, shareSource = null, saveSource = null)
        }
    DisposableEffect(actions) { onDispose { actions.release() } }
    // Composition observes every state the owner check reads, so removal or a send claim closes the reader.
    if (!actions.isCurrent()) {
        LaunchedEffect(actions) {
            actions.release()
            onDismiss()
        }
        return
    }
    val attachment = selection.prepared.attachment
    val context = LocalContext.current
    val target = composerDocumentReaderTarget(context, selection.uri, selection.prepared) ?: return
    val loadBytes: suspend () -> ByteArray = {
        check(actions.isCurrent())
        val bytes = readForTextReader(AttachmentPlaintext.Bytes(attachment.plaintext))
        check(actions.isCurrent())
        bytes
    }
    if (target.documentKind != null) {
        DocumentAttachmentViewer(
            kind = target.documentKind,
            name = attachment.fileName,
            account = account,
            source = selection.uri.toString(),
            actions = actions,
            withHtmlBytes = { use ->
                withComposerHtmlBytes(context, selection.prepared) { if (actions.isCurrent()) use(it) }
            },
            retryLoad = { reload -> reload() },
            withPdfFile = { use ->
                check(actions.isCurrent())
                withComposerPdfFile(context, selection.prepared) { file ->
                    check(actions.isCurrent())
                    use(file)
                }
            },
            locked = { appState.appLock.screenVisible },
            onOpenExternal = null,
            onDismiss = onDismiss,
        )
    } else {
        TextAttachmentReaderDialog(
            actions = actions,
            candidate = checkNotNull(target.textCandidate),
            appState = appState,
            speechContext = null,
            loadBytes = loadBytes,
            retryLoad = { reload -> reload() },
            onOpenExternal = null,
            onDismiss = onDismiss,
        )
    }
}
