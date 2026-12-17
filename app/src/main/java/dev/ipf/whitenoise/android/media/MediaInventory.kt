package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import dev.ipf.whitenoise.android.ui.markdownDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownInlineDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownVisibleSiblings

/**
 * Pure, framework-free helper that classifies a conversation's local timeline
 * into the typed buckets the Shared Media surface renders: images, videos,
 * voice notes, files, and URLs.
 *
 * Everything is derived from data already on the message record — the `imeta`
 * MarmotKit-parsed attachment tags ([MediaReferenceSupport]) and the parsed markdown body
 * ([AppMessageRecordFfi.contentTokens]) — so there is no new FFI or transport.
 * The sweep is O(N) over the records and allocation-light; per-record parsing
 * is cached across rebuilds so a new message does not force old `imeta` tags
 * and markdown links to be re-walked every time.
 */
object MediaInventory {
    private const val RECORD_CACHE_MAX_ENTRIES = 512
    private const val RECORD_CACHE_LOAD_FACTOR = 0.75f

    enum class Kind { IMAGE, VIDEO, VOICE, FILE }

    /** Where a media entry came from: an encrypted attachment, or a bare link in the body. */
    sealed interface Source {
        data class Attachment(
            val reference: MediaAttachmentReferenceFfi,
        ) : Source

        data class LinkedUrl(
            val url: String,
        ) : Source
    }

    data class MediaEntry(
        val messageIdHex: String,
        val sender: String,
        val recordedAt: ULong,
        val kind: Kind,
        val source: Source,
    )

    data class UrlEntry(
        val messageIdHex: String,
        val sender: String,
        val recordedAt: ULong,
        val url: String,
    )

    private data class RecordCacheKey(
        val messageIdHex: String,
        val recordedAt: ULong,
        val receivedAt: ULong,
    )

    private data class RecordInventory(
        val media: List<MediaEntry>,
        val urls: List<UrlEntry>,
    )

    private val recordCache = lruCache<RecordInventory>()
    private val recordUrlCache = lruCache<List<UrlEntry>>()

    /** An access-ordered map that evicts its eldest entry past the record cache limit. */
    private fun <V> lruCache(): LinkedHashMap<RecordCacheKey, V> =
        object : LinkedHashMap<RecordCacheKey, V>(RECORD_CACHE_MAX_ENTRIES + 1, RECORD_CACHE_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RecordCacheKey, V>?): Boolean {
                val maxEntries = RECORD_CACHE_MAX_ENTRIES
                return size > maxEntries
            }
        }

    /** Drops the cached per-record inventories and URL lists. */
    fun clear() {
        synchronized(recordCache) { recordCache.clear() }
        synchronized(recordUrlCache) { recordUrlCache.clear() }
    }

    /**
     * Typed buckets in timeline order (oldest first, as supplied). Videos,
     * voice, and files only ever come from attachments; images additionally
     * include bare image-URL links in the body; urls excludes those image
     * links so the same URL is never counted twice.
     */
    data class Inventory(
        val images: List<MediaEntry> = emptyList(),
        val videos: List<MediaEntry> = emptyList(),
        val voice: List<MediaEntry> = emptyList(),
        val files: List<MediaEntry> = emptyList(),
        val urls: List<UrlEntry> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = images.isEmpty() && videos.isEmpty() && voice.isEmpty() && files.isEmpty() && urls.isEmpty()
    }

    // A body URL whose path ends in a known image extension is treated as an
    // image (and kept out of the URLs bucket). Matched against the URL path
    // only, so `https://x.com/page?file=cat.jpg` is a link, not an image.
    private val IMAGE_URL_EXTENSION =
        Regex("""\.(jpe?g|png|gif|webp|bmp|heic|heif|avif)$""", RegexOption.IGNORE_CASE)

    // True when the URL's path component (not its query/fragment) ends in a
    // known image extension. Unparseable or path-less URLs are not images.
    private fun isLoadableImageUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val path = uri.path
        return uri.scheme.equals("https", ignoreCase = true) &&
            !path.isNullOrEmpty() &&
            IMAGE_URL_EXTENSION.containsMatchIn(path)
    }

    /** Builds the media and URL inventory for [records], adding projected attachments by message ID. */
    fun build(
        records: List<AppMessageRecordFfi>,
        projectedMediaByMessageId: Map<String, List<MediaAttachmentReferenceFfi>> = emptyMap(),
    ): Inventory {
        val buckets = Kind.entries.associateWith { ArrayList<MediaEntry>() }
        val urls = ArrayList<UrlEntry>()
        for (record in records) {
            val recordInventory =
                projectedMediaByMessageId[record.messageIdHex]?.let { buildRecordInventory(record, it) }
                    ?: cachedRecordInventory(record)
            recordInventory.media.forEach { buckets.getValue(it.kind).add(it) }
            urls.addAll(recordInventory.urls)
        }
        return Inventory(
            images = buckets.getValue(Kind.IMAGE),
            videos = buckets.getValue(Kind.VIDEO),
            voice = buckets.getValue(Kind.VOICE),
            files = buckets.getValue(Kind.FILE),
            urls = urls,
        )
    }

    /** The URLs in [records], read through the per-record caches. */
    fun urls(records: List<AppMessageRecordFfi>): List<UrlEntry> = records.flatMap(::cachedRecordUrls)

    /** The inventory for [record], built and cached on a miss. */
    private fun cachedRecordInventory(record: AppMessageRecordFfi): RecordInventory {
        val key = RecordCacheKey(record.messageIdHex, record.recordedAt, record.receivedAt)
        synchronized(recordCache) { recordCache[key]?.let { return it } }
        val computed =
            buildRecordInventory(
                record,
                MediaReferenceSupport.parseAllImetaTags(record.tags, record.sourceEpoch ?: 0uL),
            )
        synchronized(recordCache) { recordCache[key] = computed }
        return computed
    }

    /** The URLs in [record], read from either cache or built and cached on a miss. */
    private fun cachedRecordUrls(record: AppMessageRecordFfi): List<UrlEntry> {
        val key = RecordCacheKey(record.messageIdHex, record.recordedAt, record.receivedAt)
        synchronized(recordCache) { recordCache[key]?.let { return it.urls } }
        synchronized(recordUrlCache) { recordUrlCache[key]?.let { return it } }
        val computed = buildRecordBodyInventory(record).urls
        synchronized(recordUrlCache) { recordUrlCache[key] = computed }
        return computed
    }

    /** Builds [record]'s body inventory and adds its [attachmentReferences]. */
    private fun buildRecordInventory(
        record: AppMessageRecordFfi,
        attachmentReferences: List<MediaAttachmentReferenceFfi>,
    ): RecordInventory {
        val body = buildRecordBodyInventory(record)
        val media =
            attachmentReferences.map { ref ->
                MediaEntry(record.messageIdHex, record.sender, record.recordedAt, classify(ref), Source.Attachment(ref))
            } + body.media
        return RecordInventory(media, body.urls)
    }

    /** Builds the inline images and URLs found in [record]'s content. */
    private fun buildRecordBodyInventory(record: AppMessageRecordFfi): RecordInventory {
        val media = ArrayList<MediaEntry>()
        val urls = ArrayList<UrlEntry>()
        for (url in collectHttpUrls(record.contentTokens)) {
            if (isLoadableImageUrl(url)) {
                media.add(
                    MediaEntry(
                        record.messageIdHex,
                        record.sender,
                        record.recordedAt,
                        Kind.IMAGE,
                        Source.LinkedUrl(url),
                    ),
                )
            } else {
                urls.add(UrlEntry(record.messageIdHex, record.sender, record.recordedAt, url))
            }
        }
        return RecordInventory(media, urls)
    }

    private fun classify(reference: MediaAttachmentReferenceFfi): Kind =
        when {
            MediaReferenceSupport.isImageMedia(reference) -> Kind.IMAGE
            MediaReferenceSupport.isVideoMedia(reference) -> Kind.VIDEO
            MediaReferenceSupport.isAudioMedia(reference) -> Kind.VOICE
            else -> Kind.FILE
        }

    // Walk the parsed markdown for absolute http(s) links (inline Link dests and
    // Autolinks), recursing nested blocks/inlines. Order is preserved so the
    // URLs tab reads chronologically. SSRF/private-host guards are applied later
    // at metadata-fetch time, not here — listing a URL is harmless.
    private fun collectHttpUrls(document: MarkdownDocumentFfi): List<String> {
        val out = ArrayList<String>()
        // Backstop below the depth caps: untrusted nesting must never crash the
        // process, even if a walker arm is later missed.
        try {
            markdownVisibleSiblings(document.blocks).forEach { collectFromBlock(it, out, depth = 0) }
        } catch (_: StackOverflowError) {
            // Keep whatever resolved before the overflow.
        }
        return out
    }

    /** Collects URLs from [block] into [out], stopping past the markdown depth limit. */
    private fun collectFromBlock(
        block: MarkdownBlockFfi,
        out: MutableList<String>,
        depth: Int,
    ) {
        if (markdownDepthExceeded(depth)) return
        when (block) {
            is MarkdownBlockFfi.Paragraph -> collectInlines(block.inlines, out, 0)
            is MarkdownBlockFfi.Heading -> collectInlines(block.inlines, out, 0)
            is MarkdownBlockFfi.BlockQuote ->
                markdownVisibleSiblings(block.blocks).forEach { collectFromBlock(it, out, depth + 1) }
            is MarkdownBlockFfi.ListBlock ->
                markdownVisibleSiblings(block.items).forEach { item ->
                    markdownVisibleSiblings(item.blocks).forEach { collectFromBlock(it, out, depth + 1) }
                }
            is MarkdownBlockFfi.Table -> {
                markdownVisibleSiblings(block.header).forEach { collectInlines(it.inlines, out, 0) }
                markdownVisibleSiblings(block.rows).forEach { row ->
                    markdownVisibleSiblings(row).forEach { collectInlines(it.inlines, out, 0) }
                }
            }
            else -> Unit
        }
    }

    /** Collects media from the visible siblings of [inlines]. */
    private fun collectInlines(
        inlines: List<MarkdownInlineFfi>,
        out: MutableList<String>,
        depth: Int,
    ) = markdownVisibleSiblings(inlines).forEach { collectFromInline(it, out, depth) }

    /** Collects URLs from [inline] into [out], stopping past the inline depth limit. */
    private fun collectFromInline(
        inline: MarkdownInlineFfi,
        out: MutableList<String>,
        depth: Int,
    ) {
        if (markdownInlineDepthExceeded(depth)) return
        when (inline) {
            // Only destinations MDK labels `Web` are listed as openable links.
            is MarkdownInlineFfi.Link -> {
                inline.webDestinationOrNull()?.let { addIfHttp(it, out) }
                collectInlines(inline.children, out, depth + 1)
            }
            is MarkdownInlineFfi.Autolink -> inline.webDestinationOrNull()?.let { addIfHttp(it, out) }
            is MarkdownInlineFfi.Emph -> collectInlines(inline.children, out, depth + 1)
            is MarkdownInlineFfi.Strong -> collectInlines(inline.children, out, depth + 1)
            is MarkdownInlineFfi.Strikethrough -> collectInlines(inline.children, out, depth + 1)
            else -> Unit
        }
    }

    private fun addIfHttp(
        candidate: String,
        out: MutableList<String>,
    ) {
        val trimmed = candidate.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            out.add(trimmed)
        }
    }
}
