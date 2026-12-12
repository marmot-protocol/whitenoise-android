@file:Suppress("TooManyFunctions") // One encrypted derivative store and its lifecycle/codec operations.

package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Source identity authenticated inside each derivative, independently of its recyclable storage slot. */
internal data class DisplayThumbnailSource(
    val attachmentKey: String,
    val sourceEpoch: ULong,
    val ciphertextTag: String,
    val sourceMessageIdHex: String? = null,
) {
    fun matchesIgnoringMessageId(other: DisplayThumbnailSource): Boolean {
        val normalized = copy(sourceMessageIdHex = other.sourceMessageIdHex)
        return normalized == other
    }
}

/** A source-scoped publication fence retained only while a reader or encoder owns it. */
internal class DisplayThumbnailToken internal constructor(
    internal val source: DisplayThumbnailSource,
    internal val lifetime: Long,
    private val revision: AtomicLong,
    private val capturedRevision: Long,
    internal val admitted: Boolean,
) {
    internal fun sourceCurrent(): Boolean = revision.get() == capturedRevision
}

/**
 * Bounded encrypted derivatives of verified static pixels, never a source of original attachment
 * availability. Authenticated headers bind source revision and ciphertext hash.
 */
internal class PersistentDisplayThumbnails(
    private val disk: DiskByteCache,
    private val decodePixels: (ByteArray, Int, Int) -> Bitmap? = { bytes, offset, length ->
        BitmapFactory.decodeByteArray(bytes, offset, length)
    },
) {
    private val removalsCompleted = MutableStateFlow(0L)
    private val fence = WeakSourceRevisionFence<DisplayThumbnailSource>()
    private val requestLock = Any()
    private val publicationLock = Any()
    private val removingKeys = mutableMapOf<String, Int>()
    private val removingTags = mutableMapOf<String, Int>()
    private val removingMessages = mutableMapOf<String, Int>()
    private val queuedMessagePrefixes = mutableSetOf<String>()

    private val sourceIndex = mutableMapOf<String, DisplayThumbnailSource>()
    private val indexScanLock = Any()
    private var indexed = false
    private val messageSweepRunning = AtomicBoolean()

    @Volatile
    var reconciledAtElapsedMillis: Long? = null

    /** Captures before an original read; weak revision cells disappear after their last request is released. */
    fun captureGeneration(source: DisplayThumbnailSource): DisplayThumbnailToken =
        synchronized(requestLock) {
            val revision = fence.revisionFor(source)
            DisplayThumbnailToken(
                source = source,
                lifetime = fence.currentGeneration(),
                revision = revision,
                capturedRevision = revision.get(),
                admitted =
                    fence.isGlobalActive() &&
                        source.attachmentKey !in removingKeys &&
                        removingMessages.keys.none { source.attachmentKey.startsWith(it, ignoreCase = true) } &&
                        source.ciphertextTag !in removingTags,
            )
        }

    /** Retires a source's pending work, or the whole session when [attachmentKey] is absent. */
    fun retirePending(attachmentKey: String? = null) {
        synchronized(requestLock) {
            if (attachmentKey == null) {
                fence.incrementGeneration()
            } else {
                fence.retireMatching { it.attachmentKey == attachmentKey }
            }
        }
    }

    /** Retires every pending producer before a deleted message's asynchronous disk cleanup is dispatched. */
    fun retireMessagePending(attachmentKeyPrefix: String) {
        synchronized(requestLock) {
            fence.retireMatching { it.attachmentKey.startsWith(attachmentKeyPrefix, ignoreCase = true) }
        }
    }

    /** Matching removals and session teardown fence a reader or encoder; unrelated removals preserve it. */
    fun isCurrent(token: DisplayThumbnailToken): Boolean =
        token.admitted && fence.isGlobalActive() && token.lifetime == fence.currentGeneration() && token.sourceCurrent()

    /** Suspends a retired loader until matching cleanup permits a new request, without polling native state. */
    suspend fun awaitRemovals(source: DisplayThumbnailSource) {
        removalsCompleted.first { captureGeneration(source).admitted }
    }

    fun prepare() {
        disk.prepare()
    }

    /** Enumerates the authenticated sources still on disk; only the first call in a process decrypts payloads. */
    fun storedSources(): Set<DisplayThumbnailSource> {
        indexStoredSources()
        val snapshot = synchronized(sourceIndex) { sourceIndex.toMap() }
        val gone = snapshot.keys.filterNot(disk::containsAfterHydration)
        synchronized(sourceIndex) { gone.filterNot(disk::contains).forEach(sourceIndex::remove) }
        return (snapshot - gone.toSet()).values.toSet()
    }

    private fun indexStoredSources() =
        synchronized(indexScanLock) {
            if (indexed) return@synchronized
            val scanned = mutableMapOf<String, DisplayThumbnailSource>()
            disk.forEachStoredEntry { stored, bytes ->
                val parsed = parseHeader(bytes)
                if (parsed == null) {
                    disk.discardStoredEntryIfMatches(stored, bytes)
                } else {
                    scanned[slot(parsed.source.attachmentKey, parsed.edge)] = parsed.source
                }
            }
            synchronized(sourceIndex) { scanned.forEach(sourceIndex::putIfAbsent) }
            indexed = true
        }

    fun queueMessageRemoval(attachmentKeyPrefix: String) {
        synchronized(queuedMessagePrefixes) { queuedMessagePrefixes += attachmentKeyPrefix }
    }

    /** Removes every size/index of each queued message, fencing concurrent writers. */
    fun removeQueuedMessages() {
        while (messageSweepRunning.compareAndSet(false, true)) {
            try {
                while (true) {
                    val prefixes =
                        synchronized(queuedMessagePrefixes) {
                            queuedMessagePrefixes.toSet().also { queuedMessagePrefixes.clear() }
                        }
                    if (prefixes.isEmpty()) break
                    removeMessageBatch(prefixes)
                }
            } finally {
                messageSweepRunning.set(false)
            }
            if (synchronized(queuedMessagePrefixes) { queuedMessagePrefixes.isEmpty() }) return
        }
    }

    private fun removeMessageBatch(prefixes: Set<String>) {
        var removed = false
        try {
            invalidate(messagePrefixes = prefixes) {
                storedSources()
                    .filter { source -> prefixes.any { source.attachmentKey.startsWith(it, ignoreCase = true) } }
                    .forEach { source ->
                        thumbnailDecodeBuckets.forEach { disk.remove(slot(source.attachmentKey, it)) }
                    }
            }
            removed = true
        } finally {
            if (!removed) synchronized(queuedMessagePrefixes) { queuedMessagePrefixes += prefixes }
        }
    }

    /** Authenticates source and bounds without allocating another decoded bitmap. */
    fun hasMatching(
        source: DisplayThumbnailSource,
        requestedEdge: Int,
        token: DisplayThumbnailToken,
    ): Boolean {
        if (token.source != source || !isCurrent(token)) return false
        return thumbnailDecodeBuckets.filter { it >= requestedEdge }.any { edge ->
            val key = slot(source.attachmentKey, edge)
            val indexed = synchronized(sourceIndex) { sourceIndex[key]?.matchesIgnoringMessageId(source) == true }
            if (indexed && disk.containsAfterHydration(key)) {
                isCurrent(token)
            } else {
                val parsed = disk.get(key)?.let(::parseHeader)
                parsed != null &&
                    parsed.source.matchesIgnoringMessageId(source) &&
                    parsed.edge == edge &&
                    isCurrent(token)
            }
        }
    }

    fun residentBytes(): Long = disk.residentBytes()

    /** Reads only a matching source and sufficient decode ceiling; corruption is an ordinary cache miss. */
    @Suppress("ReturnCount")
    fun read(
        source: DisplayThumbnailSource,
        requestedEdge: Int,
        token: DisplayThumbnailToken,
    ): MediaThumbnail? {
        if (token.source != source || !isCurrent(token) || source.ciphertextTag.isBlank()) return null
        for (edge in thumbnailDecodeBuckets.filter { it >= requestedEdge }) {
            val entry = decodeBucketIfValid(source, edge) ?: continue
            if (isCurrent(token)) return entry
            entry.bitmap.recycle()
            return null
        }
        return null
    }

    private fun decodeBucketIfValid(
        source: DisplayThumbnailSource,
        edge: Int,
    ): MediaThumbnail? {
        val key = slot(source.attachmentKey, edge)
        val bytes = disk.get(key) ?: return null
        val parsed = parseHeader(bytes)
        val headerMismatch = parsed != null && (!parsed.source.matchesIgnoringMessageId(source) || parsed.edge != edge)
        return when {
            headerMismatch -> null
            else -> {
                val bitmap = parsed?.let { runCatching { decodePixels(bytes, it.offset, it.length) }.getOrNull() }
                if (parsed != null && bitmap != null) {
                    MediaThumbnail(bitmap, parsed.edge)
                } else {
                    synchronized(publicationLock) { disk.discardIfMatches(key, bytes) }
                    null
                }
            }
        }
    }

    /** Encodes off main before taking the publication lock, fencing publication against concurrent removal. */
    @Suppress("ReturnCount", "LongParameterList")
    fun write(
        source: DisplayThumbnailSource,
        entry: MediaThumbnail,
        token: DisplayThumbnailToken,
        sourceMessageIdHex: String? = source.sourceMessageIdHex,
        canPublish: () -> Boolean = { true },
    ) {
        if (token.source != source || !isCurrent(token) || source.ciphertextTag.isBlank()) return
        val bitmap = entry.bitmap
        val validBounds =
            entry.maxEdgePx in thumbnailDecodeBuckets &&
                bitmap.width in 1..entry.maxEdgePx &&
                bitmap.height in 1..entry.maxEdgePx
        if (!validBounds) return
        val bytes = encode(source, entry, sourceMessageIdHex) ?: return
        synchronized(publicationLock) {
            if (isCurrent(token) && canPublish()) {
                val key = slot(source.attachmentKey, entry.maxEdgePx)
                disk.put(key, bytes, disk.capturePublicationToken(), source.ciphertextTag)
                synchronized(sourceIndex) { sourceIndex[key] = source.copy(sourceMessageIdHex = sourceMessageIdHex) }
                if (!isCurrent(token) || !canPublish()) disk.remove(key)
            }
        }
    }

    fun remove(attachmentKey: String) =
        invalidate(attachmentKey = attachmentKey) {
            thumbnailDecodeBuckets.forEach { disk.remove(slot(attachmentKey, it)) }
        }

    fun removeByCiphertextTags(tags: Set<String>) {
        if (tags.isNotEmpty()) invalidate(tags = tags) { disk.removeByCiphertextTags(tags) }
    }

    fun clear(onFailure: (Throwable) -> Unit = {}) =
        invalidate {
            disk.clear(onFailure)
            synchronized(sourceIndex) { sourceIndex.clear() }
        }

    /** Fences matching requests before disk work and again after it, including requests admitted during removal. */
    private fun invalidate(
        attachmentKey: String? = null,
        tags: Set<String> = emptySet(),
        messagePrefixes: Set<String> = emptySet(),
        block: () -> Unit,
    ) {
        val global = attachmentKey == null && tags.isEmpty() && messagePrefixes.isEmpty()
        val matches: (DisplayThumbnailSource) -> Boolean = {
            it.attachmentKey == attachmentKey ||
                it.ciphertextTag in tags ||
                messagePrefixes.any { prefix -> it.attachmentKey.startsWith(prefix, ignoreCase = true) }
        }
        synchronized(requestLock) {
            if (global) {
                fence.beginGlobalInvalidation()
            } else {
                attachmentKey?.let(removingKeys::incrementFence)
                messagePrefixes.forEach(removingMessages::incrementFence)
                tags.forEach(removingTags::incrementFence)
                fence.retireMatching(matches)
            }
        }
        try {
            synchronized(publicationLock) { block() }
        } finally {
            synchronized(requestLock) {
                if (global) {
                    fence.endGlobalInvalidation()
                } else {
                    fence.retireMatching(matches)
                    attachmentKey?.let(removingKeys::decrementFence)
                    messagePrefixes.forEach(removingMessages::decrementFence)
                    tags.forEach(removingTags::decrementFence)
                }
                removalsCompleted.value += 1L
            }
        }
    }

    private fun slot(
        key: String,
        edge: Int,
    ): String = "$key:display-thumbnail-v1:$edge"

    /** Encodes only already-verified pixels; alpha is lossless and opaque display pixels use JPEG quality 85. */
    private fun encode(
        source: DisplayThumbnailSource,
        entry: MediaThumbnail,
        sourceMessageIdHex: String?,
    ): ByteArray? {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { fields ->
            fields.writeInt(MAGIC)
            fields.writeUTF(source.attachmentKey)
            fields.writeUTF(sourceMessageIdHex.orEmpty())
            fields.writeLong(source.sourceEpoch.toLong())
            fields.writeUTF(source.ciphertextTag)
            fields.writeInt(entry.maxEdgePx)
            fields.writeInt(entry.bitmap.width)
            fields.writeInt(entry.bitmap.height)
            fields.flush()
            val format = displayThumbnailEncodingFormat(entry.bitmap)
            if (!entry.bitmap.compress(format, QUALITY, output)) return null
        }
        return output.toByteArray().takeIf { it.size <= MAX_ENTRY_BYTES }
    }

    private data class Header(
        val source: DisplayThumbnailSource,
        val edge: Int,
        val offset: Int,
        val length: Int,
    )

    private fun parseHeader(bytes: ByteArray): Header? = runCatching { header(bytes) }.getOrNull()

    @Suppress("ReturnCount")
    private fun header(bytes: ByteArray): Header? {
        val input = ByteArrayInputStream(bytes)
        return DataInputStream(input).use { fields ->
            if (fields.readInt() != MAGIC) return null
            val key = fields.readUTF()
            val sourceId = fields.readUTF().ifEmpty { null }
            val source = DisplayThumbnailSource(key, fields.readLong().toULong(), fields.readUTF(), sourceId)
            val edge = fields.readInt()
            val width = fields.readInt()
            val height = fields.readInt()
            if (edge !in thumbnailDecodeBuckets || width !in 1..edge || height !in 1..edge) return null
            val offset = bytes.size - input.available()
            val length = input.available()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
            if (bounds.outWidth != width || bounds.outHeight != height) return null
            Header(source, edge, offset, length)
        }
    }

    companion object {
        const val MAX_BYTES = 32L * 1024 * 1024
        const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
        private const val MAGIC = 0x574e5402
        private const val QUALITY = 85
    }
}

/** Inspects alpha off main row-by-row so opaque ARGB_8888 worker bitmaps still encode as JPEG. */
@Suppress("ReturnCount")
internal fun displayThumbnailEncodingFormat(bitmap: Bitmap): Bitmap.CompressFormat {
    if (!bitmap.hasAlpha()) return Bitmap.CompressFormat.JPEG
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        if (row.any { it ushr DISPLAY_ALPHA_SHIFT != DISPLAY_OPAQUE_ALPHA }) return Bitmap.CompressFormat.WEBP_LOSSLESS
    }
    return Bitmap.CompressFormat.JPEG
}

private const val DISPLAY_ALPHA_SHIFT = 24
private const val DISPLAY_OPAQUE_ALPHA = 255
