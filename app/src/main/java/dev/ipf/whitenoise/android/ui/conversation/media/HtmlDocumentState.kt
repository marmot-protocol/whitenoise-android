package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * One opened HTML file: its source text, the page shown for it and the pictures on websites the user may ask for.
 * Nothing is requested before [download], and nothing is published or requested once [isCurrent] is false.
 */
internal class HtmlDocumentState(
    private val account: String,
    private val file: String,
    private val labels: HtmlPictureLabels,
    private val isCurrent: () -> Boolean,
    private val sourcePicture: (Long) -> String,
    private val fetch: HtmlPictureFetch = { url, maxBytes, websites -> fetchHtmlPicture(url, maxBytes, websites) },
) {
    var source by mutableStateOf<String?>(null)
        private set
    var page by mutableStateOf<LocalHtmlDocument?>(null)
        private set
    var error by mutableStateOf<HtmlReaderError?>(null)
        private set

    /** Linked pictures the page shows as boxes and that a download can still bring. */
    var waiting by mutableStateOf<List<LinkedHtmlPicture>>(emptyList())
        private set
    var downloading by mutableStateOf(false)
        private set

    /** True when the last download left a picture that another one may bring. */
    var downloadFailed by mutableStateOf(false)
        private set

    private var rebuilt: LocalHtmlDocument? = null
    private var pictures = emptyMap<String, ReencodedPicture>()
    private var linkedBytes = 0
    private var failed = emptySet<String>()

    /** Forgets the file, so that it can be opened again. */
    fun reset() {
        source = null
        page = null
        error = null
        waiting = emptyList()
        downloadFailed = false
        rebuilt = null
        pictures = emptyMap()
        linkedBytes = 0
        failed = emptySet()
    }

    /** Ends in the reader's error state. The source stays readable when it was already found. */
    fun fail(reason: HtmlReaderError) {
        if (isCurrent()) error = reason
    }

    /** Shows [bytes], which are only read before this returns. A picture that cannot be shown never stops the page. */
    suspend fun open(bytes: HtmlReaderBytes) {
        val context = currentCoroutineContext()
        val lifted = withContext(Dispatchers.IO) { bytes.liftPictures { context.ensureActive() } }
        val text =
            withContext(Dispatchers.Default) {
                (decodeTextAttachment(lifted.text) as? TextAttachmentDecodeResult.Success)?.text
            }
        if (text == null) return fail(HtmlReaderError.Unavailable)
        val readable = withContext(Dispatchers.Default) { lifted.sourceText(text, sourcePicture) }
        if (!isCurrent()) return
        // Source stays readable even when the sender markup exceeds the sanitizer's structure limits.
        source = readable
        runCatchingCancellable {
            val document =
                withContext(Dispatchers.Default) {
                    LocalHtmlPolicy.sanitize(text, lifted.origin, lifted.pictures.size)
                }
            show(document, decodeEmbedded(document, lifted, bytes), document.linked)
        }.onFailure { fail(HtmlReaderError.Unavailable) }
    }

    /**
     * Downloads the waiting pictures one after another and then shows them together. A cancelled download changes
     * nothing. Pictures that failed last time go last, so that a dead address cannot keep the others from loading.
     */
    suspend fun download() {
        val document = rebuilt ?: return
        if (downloading || waiting.isEmpty()) return
        downloading = true
        try {
            val batch = fetchAll(waiting)
            currentCoroutineContext().ensureActive()
            if (batch == null || !isCurrent()) return
            runCatchingCancellable {
                val settled = batch.shown.keys + batch.unusable
                show(document, pictures + batch.shown, waiting.filterNot { it.name in settled })
            }.onFailure { fail(HtmlReaderError.Unavailable) }
            linkedBytes += batch.bytes
            failed = batch.failed
            downloadFailed = waiting.isNotEmpty()
        } finally {
            downloading = false
        }
    }

    private class Batch {
        val shown = mutableMapOf<String, ReencodedPicture>()
        val unusable = mutableSetOf<String>()
        val failed = mutableSetOf<String>()
        var bytes = 0
    }

    /** Null when the page stopped being current. */
    @Suppress("ReturnCount") // A page that stopped being current ends its download at either check.
    private suspend fun fetchAll(wanted: List<LinkedHtmlPicture>): Batch? {
        val batch = Batch()
        val websites = wanted.mapTo(mutableSetOf()) { it.website }
        val decoder = decoder(checkNotNull(rebuilt), pictures)
        // A failed request may have transferred all it was allowed to, so it spends that much of this download.
        var left = HTML_LINKED_MAX_BYTES - linkedBytes
        for (picture in wanted.sortedBy { it.name in failed }) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return null
            val limit = minOf(HTML_PICTURE_MAX_BYTES, left)
            if (limit == 0) {
                // Asking again only helps when it was a failure, and not the page's limit, that ended this download.
                if (batch.failed.isEmpty()) batch.unusable += picture.name
                continue
            }
            val encoded = fetch(picture.url, limit, websites)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return null
            left -= encoded?.size ?: limit
            batch.bytes += encoded?.size ?: 0
            val decoded = encoded?.let { decoder.decode(it, MediaTrustDomain.Unique) }
            when {
                encoded == null -> batch.failed += picture.name
                decoded == null -> batch.unusable += picture.name
                else -> batch.shown[picture.name] = decoded
            }
        }
        return batch
    }

    /** Decodes the pictures the file holds one after another, in a trust domain that ends with this call. */
    private suspend fun decodeEmbedded(
        document: LocalHtmlDocument,
        lifted: LiftedHtml,
        bytes: HtmlReaderBytes,
    ): Map<String, ReencodedPicture> {
        if (document.embedded.isEmpty()) return emptyMap()
        val domain = MediaTrustDomain.DocumentSession(account, file, UUID.randomUUID().toString())
        val decoder = decoder(document, emptyMap())
        return withContext(Dispatchers.IO) {
            val shown = mutableMapOf<String, ReencodedPicture>()
            try {
                for (name in document.embedded) {
                    ensureActive()
                    val encoded = bytes.payload(lifted.pictures[name.toInt()])
                    encoded?.let { decoder.decode(it, domain) }?.let { shown[name] = it }
                }
            } finally {
                runCatching { IsolatedMediaDecoder.retireDomain(domain) }
            }
            shown
        }
    }

    /** A decoder with what is left of the page's limits after the pictures already [shown]. */
    private fun decoder(
        document: LocalHtmlDocument,
        shown: Map<String, ReencodedPicture>,
    ) = HtmlPictureDecoder(document.embedded.size + document.linked.size, shown.values.sumOf { it.bytes.size })

    /** Rebuilds the page with [shown] pictures and boxes for the rest, unless the file is no longer the current one. */
    private suspend fun show(
        document: LocalHtmlDocument,
        shown: Map<String, ReencodedPicture>,
        stillWaiting: List<LinkedHtmlPicture>,
    ) {
        val names = stillWaiting.mapTo(mutableSetOf()) { it.name }
        val ready = withContext(Dispatchers.Default) { document.withPictures(shown, names, labels) }
        if (!isCurrent()) return
        rebuilt = document
        pictures = shown
        waiting = stillWaiting
        page = ready
    }
}

/** [text] with a short note, made by [note] from a picture's size, where the file holds a picture. */
internal fun LiftedHtml.sourceText(
    text: String,
    note: (Long) -> String,
): String {
    if (pictures.isEmpty()) return text
    return Regex(Regex.escape(origin) + "/([0-9]+)").replace(text) { address ->
        val picture = address.groupValues[1].toIntOrNull()?.let(pictures::getOrNull)
        picture?.let { note(it.size) } ?: address.value
    }
}
