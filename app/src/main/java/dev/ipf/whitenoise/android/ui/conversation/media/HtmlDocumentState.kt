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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * One opened HTML file: its source text, the page shown for it and the pictures on websites the user may ask for.
 * Only a website in [allowed] is ever asked for a picture, and nothing is published or requested once [isCurrent] is
 * false.
 */
internal class HtmlDocumentState(
    private val account: String,
    private val file: String,
    private val labels: HtmlPictureLabels,
    private val isCurrent: () -> Boolean,
    private val sourcePicture: (Long) -> String,
    private val allowed: AllowedPictureWebsites = AllowedPictureWebsites.ofThisProcess,
    private val fetch: HtmlPictureFetch = { fetchHtmlPicture(it) },
    private val nanoTime: () -> Long = System::nanoTime,
) {
    var source by mutableStateOf<String?>(null)
        private set
    var page by mutableStateOf<LocalHtmlDocument?>(null)
        private set

    /**
     * The [page] as the file opened, before any picture was downloaded for it, and without the buttons for that. The
     * same as [page] when it has none. Null when it could not be made, or when it lacks a picture of the file that the
     * next opening may show.
     */
    var openingPage: LocalHtmlDocument? = null
        private set
    var error by mutableStateOf<HtmlReaderError?>(null)
        private set

    /** Linked pictures the page shows as buttons and that a download can still bring. */
    var waiting by mutableStateOf<List<LinkedHtmlPicture>>(emptyList())
        private set
    var downloading by mutableStateOf(false)
        private set

    /** The websites of waiting pictures that the user has not allowed yet. */
    val websitesToAllow get() = waiting.map { it.website }.distinct().filterNot { allowed.allows(account, it) }

    /** True when a download can start without another question. */
    val canDownload get() = waiting.any { allowed.allows(account, it.website) }

    private var rebuilt: LocalHtmlDocument? = null
    private var pictures = emptyMap<String, ReencodedPicture>()
    private var incomplete = false

    // What downloads have cost this page so far, also those that failed or were cancelled.
    private var linkedBytes = 0
    private val linkedSpent get() = linkedBytes >= HTML_LINKED_MAX_BYTES
    private val attempts = mutableMapOf<String, Int>()

    /** Forgets the file, so that it can be opened again. */
    fun reset() {
        source = null
        page = null
        openingPage = null
        error = null
        waiting = emptyList()
        rebuilt = null
        pictures = emptyMap()
        incomplete = false
        linkedBytes = 0
        attempts.clear()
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
                    LocalHtmlPolicy.sanitize(text, lifted.origin, lifted.pictures.size).also {
                        // A page made by its scripts alone would open as an empty screen.
                        require(!it.omitted || !it.blank) { "HTML shows nothing" }
                    }
                }
            show(document, decodeEmbedded(document, lifted, bytes), document.linked)
        }.onFailure { fail(HtmlReaderError.Unavailable) }
    }

    /** Allows the websites of all waiting pictures, for this file and later ones of the same account. */
    fun allowWebsites() = allowed.allow(account, websitesToAllow)

    /**
     * Downloads the waiting pictures of allowed websites one after another, for [DOWNLOAD_SECONDS] in all, and then
     * shows together what arrived. The rest keeps waiting for another download. A cancelled download shows nothing.
     * Pictures that were tried most often go last, and so do those of a website that just failed to send one, so that
     * dead or slow addresses cannot keep the others from loading. Once the page has nothing left to spend, no later
     * download can bring the rest.
     */
    suspend fun download() {
        val document = rebuilt ?: return
        if (downloading || !canDownload) return
        downloading = true
        try {
            val batch = fetchAll(waiting.filter { allowed.allows(account, it.website) })
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return
            runCatchingCancellable {
                val settled = batch.shown.keys + batch.unusable
                show(document, pictures + batch.shown, waiting.filterNot { linkedSpent || it.name in settled })
            }.onFailure { fail(HtmlReaderError.Unavailable) }
        } finally {
            downloading = false
        }
    }

    /** One download of pictures in the order of [queue], and what became of them. */
    private class Batch(
        private val queue: MutableList<LinkedHtmlPicture>,
    ) {
        val shown = mutableMapOf<String, ReencodedPicture>()
        val unusable = mutableSetOf<String>()
        val failing = mutableSetOf<String>()

        /** Takes the next picture. Those of a [failing] website come after all others. */
        fun next(): LinkedHtmlPicture? {
            val picture = queue.firstOrNull { it.website !in failing } ?: queue.firstOrNull() ?: return null
            queue -= picture
            return picture
        }

        /** Keeps the [decoded] picture called [name], or notes that it is [spoilt] for good. */
        fun settle(
            name: String,
            decoded: ReencodedPicture?,
            spoilt: Boolean,
        ) {
            when {
                decoded != null -> shown[name] = decoded
                spoilt -> unusable += name
            }
        }
    }

    /** Pictures that are neither shown nor unusable afterwards can be asked for again. */
    private suspend fun fetchAll(wanted: List<LinkedHtmlPicture>): Batch {
        val batch = Batch(wanted.sortedBy { attempts[it.name] ?: 0 }.toMutableList())
        val document = checkNotNull(rebuilt)
        // Every allowed website of the page, also when its own pictures are done, because a picture may move there.
        val websites = document.linked.map { it.website }.filterTo(mutableSetOf()) { allowed.allows(account, it) }
        val decoder = decoder(document, pictures)
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(DOWNLOAD_SECONDS)
        val millisLeft = { TimeUnit.NANOSECONDS.toMillis(deadline - nanoTime()) }
        val ranOut = { decoder.outOfTime || millisLeft() <= 0 }
        while (!linkedSpent && !ranOut() && isCurrent()) {
            val picture = batch.next() ?: break
            attempts.merge(picture.name, 1, Int::plus)
            val limit = minOf(HTML_PICTURE_MAX_BYTES, HTML_LINKED_MAX_BYTES - linkedBytes)
            val request = HtmlPictureRequest(picture.url, limit, websites)
            val encoded = withTimeoutOrNull(millisLeft()) { fetchCounted(request) }
            currentCoroutineContext().ensureActive()
            val wantedStill = encoded?.takeIf { isCurrent() }
            if (encoded == null && !request.tooLarge) batch.failing += picture.website
            val decoded = wantedStill?.let { decoder.decode(it, MediaTrustDomain.Unique, millisLeft()) }
            batch.settle(picture.name, decoded, request.tooLarge || (encoded != null && !ranOut()))
        }
        return batch
    }

    /** Runs [request] and charges what it transferred. Running out of memory fails the picture, not the reader. */
    private suspend fun fetchCounted(request: HtmlPictureRequest): ByteArray? =
        try {
            runCatchingCancellable { fetch(request) }.getOrNull()
        } finally {
            linkedBytes += request.transferred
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
            var missedRead = false
            try {
                for (name in document.embedded) {
                    ensureActive()
                    if (decoder.outOfTime) {
                        missedRead = true
                        break
                    }
                    val encoded = bytes.payload(lifted.pictures[name.toInt()]) { missedRead = true }
                    encoded?.let { decoder.decode(it, domain) }?.let { shown[name] = it }
                }
                incomplete = missedRead || decoder.missed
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
    ) = HtmlPictureDecoder(
        count = document.embedded.size + document.linked.size,
        used = shown.values.sumOf { it.bytes.size },
        nanoTime = nanoTime,
    )

    /**
     * Rebuilds the page with [shown] pictures, unless the file is no longer the current one. A page of nothing but
     * pictures that cannot be shown ends in the error state, not as an empty screen.
     */
    private suspend fun show(
        document: LocalHtmlDocument,
        shown: Map<String, ReencodedPicture>,
        stillWaiting: List<LinkedHtmlPicture>,
    ) {
        val names = stillWaiting.mapTo(mutableSetOf()) { it.name }
        val ready = withContext(Dispatchers.Default) { document.withPictures(shown, names, attempts.keys, labels) }
        val emptied = withContext(Dispatchers.Default) { ready.blank && !document.blank }
        val asOpened = rebuilt == null && !incomplete
        val opening = if (asOpened) withContext(Dispatchers.Default) { ready.asOpened(names) } else openingPage
        if (!isCurrent()) return
        rebuilt = document
        pictures = shown
        waiting = stillWaiting
        openingPage = opening
        page = ready
        if (emptied) fail(HtmlReaderError.Unavailable)
    }

    /** This page without its buttons for the pictures that are [waiting]. */
    private fun LocalHtmlDocument.asOpened(waiting: Set<String>): LocalHtmlDocument? {
        if (waiting.isEmpty()) return this
        return runCatching { withoutButtons() }.getOrNull()
    }

    private companion object {
        const val DOWNLOAD_SECONDS = 60L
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
