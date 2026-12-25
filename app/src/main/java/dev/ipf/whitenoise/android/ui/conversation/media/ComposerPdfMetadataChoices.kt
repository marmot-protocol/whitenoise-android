package dev.ipf.whitenoise.android.ui.conversation.media

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import java.io.File

/** Distinguishes a readable native PDF, confirmed other content and a failed read. */
internal enum class StoredPdfRead {
    Read,
    NotPdf,
    Unavailable,
}

/** Lends a private copy of a selected native PDF for one inspection or thumbnail operation. */
internal fun interface StoredComposerPdf {
    /** Runs [use] only when the native draft can still provide [document]'s PDF bytes. */
    suspend fun withFile(
        document: DraftPreparedPhoto,
        use: suspend (File) -> Unit,
    ): StoredPdfRead
}

/** What the composer learned about one staged document, with null [metadata] on a failed native read. */
internal data class ComposerPdfState(
    val name: String,
    val metadata: PdfMetadataResult?,
    val preparedDocument: DraftPreparedPhoto? = null,
)

/** A send waiting for the person to choose whether PDFs that keep their metadata go as they are. */
internal class ComposerPdfDecision(
    val names: List<String>,
    val reasons: Set<PdfMetadataRefusal>,
    internal val uris: List<Uri>,
    internal val sendUris: List<Uri>,
    internal val send: (Set<Uri>) -> Unit,
    internal val cancel: () -> Unit,
    internal val onRefused: () -> Unit = cancel,
)

/** A send waiting until every staged PDF has been read. */
private class ComposerPdfPendingSend(
    val uris: List<Uri>,
    val onCancel: () -> Unit,
    val onRefused: () -> Unit,
    val send: (Set<Uri>) -> Unit,
)

/**
 * The composer's staged PDFs whose metadata cannot be removed, and the person's choice to send them as they are
 * (#3377). The shelf reads each prepared PDF whether or not its card is on screen. Only the explicit per-file
 * toggle remains on the shelf. A confirmation for an uncleanable PDF is handed directly to one send.
 * [onInspectionUnavailable] reports that a send was blocked because a staged attachment could not be inspected.
 */
@Stable
internal class ComposerPdfMetadataChoices(
    internal val storedPdf: StoredComposerPdf = StoredComposerPdf { _, _ -> StoredPdfRead.Unavailable },
    private val onInspectionUnavailable: () -> Unit = {},
) {
    private val states = mutableStateMapOf<Uri, ComposerPdfState>()
    private val reading = mutableStateMapOf<Uri, Unit>()
    private var keepMetadata by mutableStateOf(emptySet<Uri>())
    private var pendingSend: ComposerPdfPendingSend? = null

    /** The send waiting for a choice, shown as a dialog until it is confirmed or cancelled. */
    var decision by mutableStateOf<ComposerPdfDecision?>(null)
        private set

    /** A send that encountered an unavailable inspection asks the shelf to refresh that result. */
    var inspectionRetry by mutableIntStateOf(0)
        private set

    fun state(uri: Uri): ComposerPdfState? = states[uri]

    /** Marks [uri] as being read, so a send waits for its result. */
    fun reading(uri: Uri) {
        keepMetadata -= uri
        reading[uri] = Unit
        if (decision?.sendUris?.contains(uri) == true) cancel(asRefusal = true)
    }

    fun record(
        uri: Uri,
        state: ComposerPdfState,
    ) {
        states[uri] = state
        stopReading(uri)
    }

    /** Marks [uri] as no longer being read, for a document that is not prepared yet, and resumes a waiting send. */
    fun stopReading(uri: Uri) {
        reading -= uri
        resumeWaitingSend()
    }

    private fun resumeWaitingSend() {
        val waiting = pendingSend
        if (waiting != null && waiting.uris.all { it in states && it !in reading }) {
            pendingSend = null
            confirmThen(waiting.uris, waiting.onCancel, waiting.onRefused, waiting.send)
        }
    }

    fun keepsOriginal(uri: Uri): Boolean = uri in keepMetadata

    fun toggleKeepMetadata(uri: Uri) {
        if (states[uri]?.metadata !is PdfMetadataResult.Removable || uri in reading) return
        keepMetadata = if (uri in keepMetadata) keepMetadata - uri else keepMetadata + uri
    }

    /** Forgets everything about PDFs that left the shelf. */
    fun retainOnly(uris: Collection<Uri>) {
        val staged = uris.toSet()
        states.keys.filter { it !in staged }.forEach(states::remove)
        reading.keys.filter { it !in staged }.forEach(reading::remove)
        if (!staged.containsAll(keepMetadata)) keepMetadata = keepMetadata intersect staged
        if (pendingSend?.uris?.any { it !in staged } == true || decision?.sendUris?.any { it !in staged } == true) {
            cancel(asRefusal = true)
        } else {
            resumeWaitingSend()
        }
    }

    /**
     * Runs [send] with the exact PDFs allowed to keep metadata. Refused PDFs require a fresh answer each time;
     * a send waits for all its documents to finish inspection before deciding. [onCancel] ends a send the person
     * chose not to make or that already has its own notice. [onRefused] ends one that never reached a question or
     * whose open question was dropped by a new inspection, shelf change or disposal.
     */
    fun confirmThen(
        uris: List<Uri>,
        onCancel: () -> Unit,
        onRefused: () -> Unit = onCancel,
        send: (Set<Uri>) -> Unit,
    ) {
        val selected = keepMetadata intersect uris.toSet()
        val refused = uris.distinct().filter { states[it]?.metadata is PdfMetadataResult.Refused }
        when {
            decision != null || pendingSend != null -> onRefused()
            uris.any { it !in states || it in reading } ->
                pendingSend = ComposerPdfPendingSend(uris, onCancel, onRefused, send)
            uris.any { states.getValue(it).metadata == null } -> {
                inspectionRetry++
                onCancel()
                onInspectionUnavailable()
            }
            refused.isEmpty() -> send(selected)
            else ->
                decision =
                    decisionFor(refused.mapNotNull(states::get), refused, uris, onCancel, onRefused) { approved ->
                        send(selected + approved)
                    }
        }
    }

    /** Delivers consent only to the waiting send, even if dispatch then refuses it. */
    fun confirm() {
        val waiting = decision ?: return
        decision = null
        waiting.send(waiting.uris.toSet())
    }

    /**
     * Ends any waiting send or open dialog. A user cancel stays quiet ([asRefusal] = false); a shelf change or
     * disposal reports the refusal ([asRefusal] = true).
     */
    fun cancel(asRefusal: Boolean = false) {
        val waiting = decision
        val queued = pendingSend
        decision = null
        pendingSend = null
        if (asRefusal) waiting?.onRefused?.invoke() else waiting?.cancel?.invoke()
        queued?.onRefused?.invoke()
    }
}

/** Rejects a Keep or Send as is decision if the shelf now holds a different prepared attachment at the URI. */
internal fun ComposerPdfMetadataChoices.consentMatchesPreparedDocuments(
    consent: Set<Uri>,
    prepared: Map<Uri, DraftPreparedPhoto>,
): Boolean =
    consent.all { uri ->
        val inspected = state(uri) ?: return@all false
        inspected.preparedDocument?.pdfInspectionKey() == prepared[uri]?.pdfInspectionKey()
    }

/** The exact draft attachment digest and stored size, including across equivalent shelf projections. */
internal fun DraftPreparedPhoto.pdfInspectionKey(): Pair<String, Long> = attachmentDigest to storedBytes

/** The question for [undecided] PDFs, whose read states are [pending]. */
private fun decisionFor(
    pending: List<ComposerPdfState>,
    undecided: List<Uri>,
    sendUris: List<Uri>,
    onCancel: () -> Unit,
    onRefused: () -> Unit,
    send: (Set<Uri>) -> Unit,
) = ComposerPdfDecision(
    names = pending.map { it.name },
    reasons = pending.mapNotNullTo(linkedSetOf()) { (it.metadata as? PdfMetadataResult.Refused)?.reason },
    uris = undecided,
    sendUris = sendUris,
    send = send,
    cancel = onCancel,
    onRefused = onRefused,
)
