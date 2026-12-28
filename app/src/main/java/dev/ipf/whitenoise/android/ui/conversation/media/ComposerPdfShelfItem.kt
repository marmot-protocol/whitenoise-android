@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.media.pdf.ArrayPdfBytes
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.looksLikePdf
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaTransport
import dev.ipf.whitenoise.android.media.sandbox.PdfPagePolicy
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

// The thumbnail is at most 56dp tall; this edge keeps it sharp at high densities without a large bitmap.
private const val FIRST_PAGE_EDGE = 256

/** A rendered first page and the document's page count. */
internal class ComposerPdfFirstPage(
    val pages: Int,
    val image: ImageBitmap?,
)

/**
 * Renders composer PDFs' first pages in the isolated document parser, one fresh worker per PDF, as the in-app
 * reader does. The worker process starts on first use and stops when the shelf leaves.
 */
internal class ComposerPdfPageRenderer(
    private val context: Context,
    private val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
) : AutoCloseable {
    private val transport by lazy {
        IsolatedMediaTransport(context, "composer_documents", spares = 0, liveLimit = 1)
    }
    private var started = false

    /** The first page of the prepared or provider-backed PDF, within the isolated reader's input limit. */
    suspend fun firstPage(
        source: Uri,
        document: DraftPreparedPhoto?,
        storedPdf: StoredComposerPdf,
    ): ComposerPdfFirstPage? =
        runCatchingCancellable {
            started = true
            val domain =
                MediaTrustDomain.DocumentSession(COMPOSER_PDF_ACCOUNT, source.toString(), UUID.randomUUID().toString())
            var result: ComposerPdfFirstPage? = null
            try {
                val render: suspend (File) -> Unit = { file ->
                    val page = withContext(Dispatchers.IO) { transport.pdf(file, domain, 0, FIRST_PAGE_EDGE, true) }
                    result = page?.let { ComposerPdfFirstPage(it.pages, it.bitmap?.asImageBitmap()) }
                }
                when {
                    document == null ->
                        withProviderPdfSnapshot(context, source, providerReadTimeoutMs) { file -> render(file) }
                    document.attachment.hasInlineBody() -> withComposerPdfFile(context, document, render)
                    document.storedBytes in 1..PdfPagePolicy.MAX_INPUT -> storedPdf.withFile(document, render)
                    else -> Unit
                }
            } finally {
                transport.retireDomain(domain)
            }
            result
        }.getOrNull()

    override fun close() {
        if (started) transport.close()
    }

    private companion object {
        // Composer previews belong to no account's attachment cache; each opening is its own trust domain.
        const val COMPOSER_PDF_ACCOUNT = "composer"
    }
}

@Composable
internal fun rememberComposerPdfPageRenderer(): ComposerPdfPageRenderer {
    val context = LocalContext.current.applicationContext
    val renderer = remember(context) { ComposerPdfPageRenderer(context) }
    DisposableEffect(renderer) { onDispose { renderer.close() } }
    return renderer
}

/**
 * The composer's PDF bookkeeping beside the shelf: forgets PDFs that left it, reads every staged one, asks before a
 * send that keeps metadata, and cancels a send still waiting when the shelf leaves, which keeps its attachments.
 */
@Composable
@Suppress("LongParameterList")
internal fun ComposerPdfShelfEffects(
    choices: ComposerPdfMetadataChoices,
    documentUris: List<Uri>,
    preparedDocuments: Map<Uri, DraftPreparedPhoto>,
    metadata: Map<Uri, LocalPreviewMetadata>,
    preparing: Boolean,
    failedDocumentUris: Set<Uri> = emptySet(),
) {
    LaunchedEffect(choices, documentUris) { choices.retainOnly(documentUris) }
    ReadComposerPdfMetadata(choices, documentUris, preparedDocuments, preparing, failedDocumentUris) { uri ->
        preparedDocuments[uri]?.attachment?.fileName ?: metadata[uri]?.displayName ?: uri.lastPathSegment
    }
    ComposerPdfMetadataDialog(choices)
    DisposableEffect(choices) { onDispose { choices.cancel(asRefusal = true) } }
}

/** Marks every new document as pending before starting background reads, including drafts still preparing. */
@Composable
@Suppress("LongParameterList")
private fun ReadComposerPdfMetadata(
    choices: ComposerPdfMetadataChoices,
    documentUris: List<Uri>,
    preparedDocuments: Map<Uri, DraftPreparedPhoto>,
    preparing: Boolean,
    failedDocumentUris: Set<Uri>,
    names: (Uri) -> String?,
) {
    val context = LocalContext.current
    val currentNames by rememberUpdatedState(names)
    val read = remember(choices) { mutableMapOf<Uri, Pair<String, Long>?>() }
    LaunchedEffect(choices, documentUris, preparedDocuments, preparing, failedDocumentUris, choices.inspectionRetry) {
        read.keys.retainAll(documentUris.toSet())
        val pending =
            documentUris.distinct().mapNotNull { uri ->
                val key = preparedDocuments[uri]?.pdfInspectionKey()
                (uri to key).takeIf { uri !in read || read[uri] != key }
            }
        pending.forEach { (uri, _) -> choices.reading(uri) }
        pending.forEach { (uri, key) ->
            val document = preparedDocuments[uri]
            if (document == null && preparing) return@forEach
            val name = currentNames(uri)
            val metadata =
                if (document == null && uri in failedDocumentUris) {
                    failedPreparationPdfMetadata(name)
                } else {
                    inspectComposerPdf(context, uri, name, document, choices.storedPdf)
                }
            if (metadata == null) read.remove(uri) else read[uri] = key
            choices.record(uri, ComposerPdfState(safeDocumentDisplayName(name), metadata, document))
        }
    }
}

/** Avoids re-opening a document whose background preparation already timed out, failing closed for `.pdf` names. */
private fun failedPreparationPdfMetadata(name: String?): PdfMetadataResult =
    if (documentAttachmentKind("", name.orEmpty()) == DocumentAttachmentKind.Pdf) {
        PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported)
    } else {
        PdfMetadataResult.NotPdf
    }

/** Inspects the prepared draft bytes or snapshots the picker for a document that still has no draft body. */
@Suppress("LongParameterList") // Context, URI, display name, prepared body, stored reader, and read timeout.
internal suspend fun inspectComposerPdf(
    context: Context,
    uri: Uri,
    name: String?,
    document: DraftPreparedPhoto? = null,
    storedPdf: StoredComposerPdf = StoredComposerPdf { _, _ -> StoredPdfRead.Unavailable },
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): PdfMetadataResult? =
    withContext(Dispatchers.IO) {
        val attachment = document?.attachment
        if (attachment?.hasInlineBody() == true) {
            return@withContext PdfMetadataScrubber.inspect(attachment.plaintext)
        }
        if (document != null) {
            var metadata: PdfMetadataResult? = null
            val read =
                runCatchingCancellable {
                    storedPdf.withFile(document) { metadata = PdfMetadataScrubber.inspect(it) }
                }
            return@withContext when (read.getOrNull()) {
                StoredPdfRead.NotPdf -> PdfMetadataResult.NotPdf
                StoredPdfRead.Read -> metadata
                StoredPdfRead.Unavailable, null -> null
            }
        }
        val mimeRead =
            runBoundedProviderRead(providerReadTimeoutMs, authority = uri.authority) {
                safeGetType(context.contentResolver, uri)
            }
        when (mimeRead) {
            ProviderReadResult.TimedOut,
            ProviderReadResult.Saturated,
            -> failedPreparationPdfMetadata(name)
            is ProviderReadResult.Completed -> {
                val named = documentAttachmentKind(mimeRead.value, name.orEmpty()) == DocumentAttachmentKind.Pdf
                runCatchingCancellable {
                    withProviderPdfSnapshot(context, uri, providerReadTimeoutMs) { PdfMetadataScrubber.inspect(it) }
                }.getOrElse {
                    if (named || it is PdfSnapshotUnavailable) {
                        PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported)
                    } else {
                        PdfMetadataResult.NotPdf
                    }
                } ?: PdfMetadataResult.NotPdf
            }
        }
    }

private class PdfSnapshotUnavailable : java.io.IOException()

private class PdfSnapshotTimedOut : java.io.IOException()

private sealed interface ProviderPdfSnapshot {
    data object NotPdf : ProviderPdfSnapshot

    data object Unavailable : ProviderPdfSnapshot

    class Ready(
        source: StagedUploadSource,
    ) : ProviderPdfSnapshot {
        val source: StagedUploadSource = source
    }
}

/** Sniffs the exact stream copied under a stall watchdog, and removes the temporary input after [use]. */
private suspend fun <T> withProviderPdfSnapshot(
    context: Context,
    uri: Uri,
    providerReadTimeoutMs: Long,
    use: suspend (File) -> T,
): T? {
    val snapshot =
        runBoundedProviderRead(
            timeoutMs = providerReadTimeoutMs,
            authority = uri.authority,
            onAbandoned = { late -> (late as? ProviderPdfSnapshot.Ready)?.source?.closeQuietly() },
        ) { handle -> readProviderPdfSnapshot(context, uri, handle) }
    val ready =
        when (snapshot) {
            ProviderReadResult.TimedOut,
            ProviderReadResult.Saturated,
            -> throw PdfSnapshotTimedOut()
            is ProviderReadResult.Completed ->
                when (val value = snapshot.value) {
                    ProviderPdfSnapshot.NotPdf -> return null
                    ProviderPdfSnapshot.Unavailable -> throw PdfSnapshotUnavailable()
                    is ProviderPdfSnapshot.Ready -> value.source
                }
        }
    return try {
        use(ready.file)
    } finally {
        dispatchProviderCleanup { ready.closeQuietly() }
    }
}

/** Copies a provider-backed PDF into a private temp file while tracking stall progress and cancellation. */
private fun readProviderPdfSnapshot(
    context: Context,
    uri: Uri,
    handle: ProviderReadHandle,
): ProviderPdfSnapshot {
    val input =
        context.contentResolver.openBoundedInputStream(uri, handle)?.buffered()
            ?: throw java.io.IOException()
    return input.use {
        it.mark(PDF_SNIFF_BYTES)
        val header = it.readPdfHeader()
        if (!looksLikePdf(ArrayPdfBytes(header))) {
            ProviderPdfSnapshot.NotPdf
        } else {
            it.reset()
            val directory = documentReaderDirectory(context.cacheDir)
            val check: () -> Unit = {
                handle.touchProgress()
                handle.checkActive()
            }
            when (val copy = readStagedDocument(directory, PdfPagePolicy.MAX_INPUT, check) { it }) {
                is StagedDocumentRead.Success -> ProviderPdfSnapshot.Ready(copy.source)
                else -> ProviderPdfSnapshot.Unavailable
            }
        }
    }
}

private const val PDF_SNIFF_BYTES = 1024

private fun InputStream.readPdfHeader(): ByteArray {
    val header = ByteArray(PDF_SNIFF_BYTES)
    var count = 0
    while (count < header.size) {
        val next = read()
        if (next < 0) break
        header[count++] = next.toByte()
    }
    return header.copyOf(count)
}

/**
 * One staged PDF on the shelf: its first page and what [choices] read about it. A PDF still being prepared shows its
 * name only.
 */
@Composable
@Suppress("LongParameterList")
internal fun ComposerPdfShelfItem(
    uri: Uri,
    label: String,
    document: DraftPreparedPhoto?,
    choices: ComposerPdfMetadataChoices,
    renderer: ComposerPdfPageRenderer,
    onPreview: (() -> Unit)?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    skipProviderRead: Boolean = false,
) {
    val state = choices.state(uri)
    var metadataOptions by remember(uri, document) { mutableStateOf(false) }
    val offersChoice = state?.metadata is PdfMetadataResult.Removable
    if (metadataOptions && offersChoice) {
        ComposerPdfMetadataOptions(
            label = label,
            keepsMetadata = choices.keepsOriginal(uri),
            onChange = {
                choices.toggleKeepMetadata(uri)
                metadataOptions = false
            },
            onDismiss = { metadataOptions = false },
        )
    }
    val firstPage by produceState<ComposerPdfFirstPage?>(null, uri, document, state, skipProviderRead) {
        value =
            if (document == null && skipProviderRead) {
                null
            } else {
                state?.metadata?.takeUnless { it == PdfMetadataResult.NotPdf }?.let {
                    renderer.firstPage(uri, document, choices.storedPdf)
                }
            }
    }
    ComposerPdfAttachmentCard(
        label = label,
        pages = firstPage?.pages,
        firstPage = firstPage?.image,
        privacy = composerPdfPrivacy(state?.metadata, choices.keepsOriginal(uri)),
        onPreview = onPreview,
        onRemove = onRemove,
        modifier = modifier,
        enabled = enabled,
        onMetadataOptions = if (offersChoice) ({ metadataOptions = true }) else null,
    )
}
