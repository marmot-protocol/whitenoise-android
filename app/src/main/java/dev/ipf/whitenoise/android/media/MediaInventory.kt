package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.inventoryWebLinks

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
        val verdict: MarkdownLinkVerdictFfi.External? = null,
        val hasTranscriptDestination: Boolean = true,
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

    /** Trims expendable inventory caches in response to platform memory pressure. */
    internal fun trimMemory(trim: PresentationMemoryTrim) {
        val target = if (trim == PresentationMemoryTrim.WARM) RECORD_CACHE_MAX_ENTRIES / 2 else 0
        trimCache(recordCache, target)
        trimCache(recordUrlCache, target)
    }

    /** Trims oldest entries from [cache] until at most [targetEntries] remain. */
    private fun <V> trimCache(
        cache: LinkedHashMap<RecordCacheKey, V>,
        targetEntries: Int,
    ) {
        synchronized(cache) {
            if (targetEntries <= 0) {
                cache.clear()
                return
            }
            val iterator = cache.entries.iterator()
            while (cache.size > targetEntries && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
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
        for (url in inventoryWebLinks(record.contentTokens)) {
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
}
