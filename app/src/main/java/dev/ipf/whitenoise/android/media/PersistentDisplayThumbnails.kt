@file:Suppress("TooManyFunctions") // One encrypted derivative store and its lifecycle/codec operations.

package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.tagWithNote
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded encrypted derivatives of verified static pixels, never a source of original attachment availability.
 * Slots are account/chat/message/attachment/size scoped through [DisplayThumbnailSource.attachmentKey]. Their
 * authenticated headers also bind the source revision and ciphertext hash. Reusing a slot for a changed source
 * cannot return its previous pixels. Only this cache's own encoder supplies bytes to its in-process decoder.
 */
internal class PersistentDisplayThumbnails(
    private val disk: DiskByteCache,
    private val decodePixels: (ByteArray, Int, Int) -> Bitmap? = ::decodePersistentDisplayThumbnail,
) {
    private val removalsCompleted = MutableStateFlow(0L)

    /** Changes after each removal has finished on disk. */
    val removals: StateFlow<Long> = removalsCompleted

    // Revision cells are weak so removed sources cannot accumulate as permanent generation tombstones.
    private val fence = WeakSourceRevisionFence<DisplayThumbnailSource>()
    private val shown = WeakSourceRevisionFence<DisplayThumbnailSource>()
    private val requestLock = Any()
    private val publicationLock = Any()

    // Overlapping removals retain the admission fence until their final owner finishes.
    private val removingKeys = mutableMapOf<String, Int>()
    private val removingTags = mutableMapOf<String, Int>()
    private val removingMessages = mutableMapOf<String, Int>()
    private val removingSources = mutableSetOf<(DisplayThumbnailSource) -> Boolean>()
    private val queuedMessagePrefixes = mutableSetOf<String>()

    // Logical slot -> authenticated source. Payloads are decrypted to fill it only once per process; writes add to it
    // and lookups drop slots the disk no longer holds, which covers removal, LRU eviction and discard.
    private val sourceIndex = mutableMapOf<String, DisplayThumbnailSource>()
    private val indexScanLock = Any()
    private var indexed = false
    private val messageSweepRunning = AtomicBoolean()

    /** Elapsed-realtime instant of the last complete native reconciliation in this process, if any. */
    @Volatile
    var reconciledAtElapsedMillis: Long? = null

    /** Captures before an original read; weak revision cells disappear after their last request is released. */
    fun captureGeneration(
        source: DisplayThumbnailSource,
        bodyToken: AttachmentBodyFence.Token? =
            AttachmentBodyFence.capture(attachmentCacheAccount(source.attachmentKey)),
    ): DisplayThumbnailToken =
        synchronized(requestLock) {
            val revision = fence.revisionFor(source)
            DisplayThumbnailToken(
                source = source,
                lifetime = fence.currentGeneration(),
                revision = revision,
                capturedRevision = revision.get(),
                admitted =
                    bodyToken != null &&
                        fence.isGlobalActive() &&
                        source.attachmentKey !in removingKeys &&
                        removingMessages.keys.none { source.attachmentKey.startsWith(it, ignoreCase = true) } &&
                        source.ciphertextTag !in removingTags &&
                        removingSources.none { it(source) },
                bodyToken = bodyToken,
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
        combine(removalsCompleted, AttachmentBodyFence.reconciliationChanges) { _, _ -> }
            .first { captureGeneration(source).admitted }
    }

    /** Hydrates the lightweight disk index off main; source header indexing runs lazily on first reconciliation. */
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

    /** Reads every header once, discarding legacy or malformed derivatives; later writes keep the index current. */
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
            // A write that landed during the scan already recorded its newer source.
            synchronized(sourceIndex) { scanned.forEach(sourceIndex::putIfAbsent) }
            indexed = true
        }

    /** Records a deleted message for the next sweep; it costs no disk read, so it is safe under a commit lock. */
    fun queueMessageRemoval(attachmentKeyPrefix: String) {
        synchronized(queuedMessagePrefixes) { queuedMessagePrefixes += attachmentKeyPrefix }
    }

    /**
     * Removes every size/index of each queued message, fencing writers that have yet to publish a slot. A caller that
     * finds a sweep running returns at once: that sweep drains the queue, this caller's message included. Its pixels
     * and pending producers were already fenced when the message was queued. A batch that fails stays queued for the
     * next sweep, which the next delete or reconciliation pass starts.
     */
    fun removeQueuedMessages() {
        // One caller drains for everyone; the rest return at once instead of parking an IO thread on a lock while
        // the cache's one-time startup scan runs. Rechecking after release catches a message queued in between.
        while (messageSweepRunning.compareAndSet(false, true)) {
            try {
                while (true) {
                    // Take every queued prefix at once, so concurrent deletes share one sweep.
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

    /** Removes one taken batch; a failed batch, other callers' messages included, is queued again for a later sweep. */
    private fun removeMessageBatch(prefixes: Set<String>) {
        var removed = false
        try {
            invalidate(messagePrefixes = prefixes) {
                // Removes every stored size of each source under the prefixes; an index lookup, not a scan.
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

    /**
     * Width over height of the sharpest stored picture of [key]. Reads no disk, so a first frame can ask. Null until
     * the store was indexed, and for an entry written before shapes were kept.
     */
    fun shapeOf(key: String): Float? =
        thumbnailDecodeBuckets.reversed().firstNotNullOfOrNull { edge ->
            val note = disk.noteOf(slot(key, edge)).orEmpty()
            val width = note.substringBefore(SHAPE).toFloatOrNull()
            val height = note.substringAfter(SHAPE).toFloatOrNull()
            if (width != null && height != null && height > 0) width / height else null
        }

    /**
     * Turns true once Clear cache, expiry or the deletion of its message has removed [source] from the store. That ends
     * a picture on screen too. Cleaning up an old file does not: what is on screen stays until it is left.
     */
    fun watchRemoval(source: DisplayThumbnailSource): () -> Boolean =
        synchronized(requestLock) {
            val revision = shown.revisionFor(source)
            val seen = revision.get()
            return { revision.get() != seen }
        }

    /** Includes the encrypted envelopes in Manage Storage's temporary-copy accounting. */
    fun residentBytes(): Long = disk.residentBytes()

    /** Reads only a matching source and sufficient decode ceiling; corruption is an ordinary cache miss. */
    @Suppress("ReturnCount") // Fail closed at each provenance or invalidation boundary.
    fun read(
        source: DisplayThumbnailSource,
        requestedEdge: Int,
        token: DisplayThumbnailToken,
    ): MediaThumbnail? {
        if (token.source != source || !isCurrent(token) || source.ciphertextTag.isBlank()) return null
        // When the caller passes 0 (pre-warm before layout), prefer the sharpest stored derivative so the
        // first bubble frame does not trigger an immediate second disk read for a larger bucket.
        val buckets =
            if (requestedEdge == 0) {
                thumbnailDecodeBuckets.reversed()
            } else {
                thumbnailDecodeBuckets.filter { it >= requestedEdge }
            }
        for (edge in buckets) {
            val entry = decodeBucketIfValid(source, edge) ?: continue
            if (isCurrent(token)) return entry
            entry.bitmap.recycle()
            return null
        }
        return null
    }

    /** Allocates pixels only after authenticating source identity and the requested decode ceiling. */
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
                val bitmap = decodeOrDiscard(key, bytes, parsed)
                if (parsed != null && bitmap != null) MediaThumbnail(bitmap, parsed.edge, parsed.durationMs) else null
            }
        }
    }

    /**
     * Reads the sharpest stored derivative for [attachmentKey] before a timeline record supplies its reference.
     * The authenticated envelope header binds provenance and dimensions; callers must still verify MDK retention
     * and [isCurrent] before publishing into memory.
     */
    fun readStoredByAttachmentKey(attachmentKey: String): StoredDisplayThumbnail? {
        if (attachmentKey.isBlank()) return null
        // Sharpest edge first; a miss moves on to the next edge, while a hit or a stale read ends the search.
        val outcome =
            thumbnailDecodeBuckets
                .reversed()
                .asSequence()
                .map { edge -> readStoredAtEdge(attachmentKey, edge) }
                .firstOrNull { it !is StoredEdgeRead.Miss }
        return (outcome as? StoredEdgeRead.Hit)?.stored
    }

    /** Reads one edge's slot for [attachmentKey]: a miss to keep searching, a stale slot to stop, or a hit. */
    @Suppress("ReturnCount") // Fail closed at each provenance or invalidation boundary.
    private fun readStoredAtEdge(
        attachmentKey: String,
        edge: Int,
    ): StoredEdgeRead {
        val account = attachmentCacheAccount(attachmentKey)
        val bodyToken = AttachmentBodyFence.capture(account) ?: return StoredEdgeRead.Stale
        val key = slot(attachmentKey, edge)
        val bytes = disk.get(key) ?: return StoredEdgeRead.Miss
        val header = parseHeader(bytes)
        if (header == null) {
            synchronized(publicationLock) { disk.discardIfMatches(key, bytes) }
            return StoredEdgeRead.Miss
        }
        if (header.source.attachmentKey != attachmentKey || header.edge != edge) return StoredEdgeRead.Miss
        val token = captureGeneration(header.source, bodyToken)
        // The account capture predates the read, so remove-and-repopulate cannot revive these old bytes.
        if (!isCurrent(token) || !disk.containsAfterHydration(key)) return StoredEdgeRead.Stale
        val bitmap = decodeOrDiscard(key, bytes, header) ?: return StoredEdgeRead.Miss
        if (isCurrent(token)) {
            val thumbnail = MediaThumbnail(bitmap, header.edge, header.durationMs)
            return StoredEdgeRead.Hit(StoredDisplayThumbnail(header.source, thumbnail, token))
        }
        bitmap.recycle()
        return StoredEdgeRead.Stale
    }

    /** Keeps authenticated bytes for a later read when allocation fails. */
    private fun decodeOrDiscard(
        key: String,
        bytes: ByteArray,
        header: Header?,
    ): Bitmap? {
        val bitmap =
            header?.let {
                runCatching { decodePixels(bytes, it.offset, it.length) }
                    .onFailure { if (it is OutOfMemoryError) return null }
                    .getOrNull()
            }
        if (bitmap == null) synchronized(publicationLock) { disk.discardIfMatches(key, bytes) }
        return bitmap
    }

    /**
     * Encodes off main before taking the publication lock. The caller limits outstanding encodes to one, without
     * queuing retained bitmaps. Invalidation and publication share the lock, so even an absent slot cannot be
     * resurrected by a decode that started before removal. Displayed/shared bitmaps are never recycled here.
     */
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
        val bodyToken = token.bodyToken ?: return
        synchronized(publicationLock) {
            if (isCurrent(token) && canPublish()) {
                val key = slot(source.attachmentKey, entry.maxEdgePx)
                val label = tagWithNote(source.ciphertextTag, "${bitmap.width}$SHAPE${bitmap.height}")
                disk.put(key, bytes, disk.capturePublicationToken(), label, bodyToken)
                // Index the resolved source carried by the header, including after process restart.
                synchronized(sourceIndex) { sourceIndex[key] = source.copy(sourceMessageIdHex = sourceMessageIdHex) }
                if (!isCurrent(token) || !canPublish()) {
                    synchronized(sourceIndex) { sourceIndex.remove(key) }
                    disk.remove(key)
                }
            }
        }
    }

    /** Retires every size, including slots hydrated after a process restart and not currently in memory. */
    fun remove(
        attachmentKey: String,
        retireShown: Boolean = false,
    ) = invalidate(attachmentKey = attachmentKey, shownPredicate = { retireShown }) {
        thumbnailDecodeBuckets.forEach { disk.remove(slot(attachmentKey, it)) }
    }

    /** Checks all persisted sizes and epochs, retaining failed deletion targets for the next journal replay. */
    fun checkedRemoveSources(
        predicate: (DisplayThumbnailSource) -> Boolean,
        retireShown: (DisplayThumbnailSource) -> Boolean = { true },
    ): Boolean =
        invalidate(sourcePredicate = predicate, shownPredicate = retireShown) {
            disk.checkedForEachStoredEntry { stored, bytes ->
                val parsed = parseHeader(bytes)
                if (parsed != null && !predicate(parsed.source)) return@checkedForEachStoredEntry true
                val removed = disk.checkedRemoveStoredEntry(stored)
                if (removed && parsed != null) {
                    val indexKey = slot(parsed.source.attachmentKey, parsed.edge)
                    synchronized(sourceIndex) { sourceIndex.remove(indexKey) }
                }
                removed
            }
        }

    /** Uses the persisted ciphertext tags to retire derivatives of unloaded expired messages. */
    fun removeByCiphertextTags(tags: Set<String>) {
        if (tags.isNotEmpty()) invalidate(tags = tags) { disk.removeByCiphertextTags(tags) }
    }

    /** Account teardown and Clear Cache retire both persisted data and all pending producers. */
    fun clear(onFailure: (Throwable) -> Unit = {}) =
        invalidate {
            disk.clear(onFailure)
            synchronized(sourceIndex) { sourceIndex.clear() }
        }

    /** Keeps matching readers and encoders out while [block] empties memory and the store. */
    suspend fun <T> whileClosed(
        keys: Set<String>? = null,
        block: suspend () -> T,
    ): T {
        synchronized(requestLock) {
            if (keys == null) {
                fence.beginGlobalInvalidation()
            } else {
                keys.forEach(removingKeys::incrementFence)
                fence.retireMatching { it.attachmentKey in keys }
            }
        }
        return try {
            block()
        } finally {
            synchronized(requestLock) {
                if (keys == null) {
                    fence.endGlobalInvalidation()
                } else {
                    fence.retireMatching { it.attachmentKey in keys }
                    keys.forEach(removingKeys::decrementFence)
                }
                removalsCompleted.value += 1L
            }
        }
    }

    /** Fences matching requests before disk work and again after it, including requests admitted during removal. */
    private fun <T> invalidate(
        attachmentKey: String? = null,
        tags: Set<String> = emptySet(),
        messagePrefixes: Set<String> = emptySet(),
        sourcePredicate: ((DisplayThumbnailSource) -> Boolean)? = null,
        shownPredicate: (DisplayThumbnailSource) -> Boolean = { true },
        block: () -> T,
    ): T {
        val global = attachmentKey == null && tags.isEmpty() && messagePrefixes.isEmpty() && sourcePredicate == null
        val matches: (DisplayThumbnailSource) -> Boolean = {
            sourcePredicate?.invoke(it) == true ||
                it.attachmentKey == attachmentKey ||
                it.ciphertextTag in tags ||
                messagePrefixes.any { prefix -> it.attachmentKey.startsWith(prefix, ignoreCase = true) }
        }
        synchronized(requestLock) {
            if (global) {
                fence.beginGlobalInvalidation()
            } else {
                sourcePredicate?.let(removingSources::add)
                attachmentKey?.let(removingKeys::incrementFence)
                messagePrefixes.forEach(removingMessages::incrementFence)
                tags.forEach(removingTags::incrementFence)
                fence.retireMatching(matches)
            }
        }
        return try {
            synchronized(publicationLock) { block() }
        } finally {
            synchronized(requestLock) {
                if (global) {
                    fence.endGlobalInvalidation()
                } else {
                    fence.retireMatching(matches)
                    sourcePredicate?.let(removingSources::remove)
                    attachmentKey?.let(removingKeys::decrementFence)
                    messagePrefixes.forEach(removingMessages::decrementFence)
                    tags.forEach(removingTags::decrementFence)
                }
                shown.retireMatching { (global || matches(it)) && shownPredicate(it) }
                removalsCompleted.value += 1L
            }
        }
    }

    /** A schema-specific slot keeps all physical size slots enumerable without a parallel persisted identity index. */
    private fun slot(
        key: String,
        edge: Int,
    ): String = "$key:display-thumbnail-v1:$edge"

    /**
     * Encodes only already-verified pixels; alpha is lossless and opaque display pixels use JPEG quality 85. A video
     * poster's length rides in the authenticated header, so a restarted tile can show it without copying the clip.
     */
    private fun encode(
        source: DisplayThumbnailSource,
        entry: MediaThumbnail,
        sourceMessageIdHex: String?,
    ): ByteArray? =
        DisplayBitmaps.withSoftwareCopy(entry.bitmap) { software ->
            val output = ByteArrayOutputStream()
            DataOutputStream(output).use { fields ->
                fields.writeInt(MAGIC_WITH_DURATION)
                fields.writeUTF(source.attachmentKey)
                fields.writeUTF(sourceMessageIdHex.orEmpty())
                fields.writeLong(source.sourceEpoch.toLong())
                fields.writeUTF(source.ciphertextTag)
                fields.writeInt(entry.maxEdgePx)
                fields.writeInt(software.width)
                fields.writeInt(software.height)
                fields.writeLong(entry.durationMs.coerceAtLeast(0L))
                fields.flush()
                val format = displayThumbnailEncodingFormat(software)
                if (!software.compress(format, QUALITY, output)) return@withSoftwareCopy null
            }
            output.toByteArray().takeIf { it.size <= MAX_ENTRY_BYTES }
        }

    /** Authenticated provenance, verified codec dimensions and video length of a derivative, plus its pixel span. */
    private data class Header(
        val source: DisplayThumbnailSource,
        val edge: Int,
        val offset: Int,
        val length: Int,
        val durationMs: Long,
    )

    /** Returns the parsed [Header], or null for any malformed, legacy or truncated bytes. */
    private fun parseHeader(bytes: ByteArray): Header? = runCatching { header(bytes) }.getOrNull()

    /** Parses authenticated provenance and verified codec dimensions without allocating pixel storage. */
    @Suppress("ReturnCount")
    private fun header(bytes: ByteArray): Header? {
        val input = ByteArrayInputStream(bytes)
        return DataInputStream(input).use { fields ->
            val magic = fields.readInt()
            if (magic != MAGIC && magic != MAGIC_WITH_DURATION) return null
            val key = fields.readUTF()
            val sourceId = fields.readUTF().ifEmpty { null }
            val source = DisplayThumbnailSource(key, fields.readLong().toULong(), fields.readUTF(), sourceId)
            val edge = fields.readInt()
            val width = fields.readInt()
            val height = fields.readInt()
            // Entries written before video posters were kept carry no length, which reads as unknown.
            val durationMs = if (magic == MAGIC_WITH_DURATION) fields.readLong() else 0L
            val boundsValid = edge in thumbnailDecodeBuckets && width in 1..edge && height in 1..edge
            if (!boundsValid || durationMs < 0L) return null
            val offset = bytes.size - input.available()
            val length = input.available()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
            if (bounds.outWidth != width || bounds.outHeight != height) return null
            Header(source, edge, offset, length, durationMs)
        }
    }

    companion object {
        /** Disk budget for all stored thumbnail envelopes. */
        const val MAX_BYTES = 32L * 1024 * 1024

        /** Largest encoded derivative that may be stored. */
        const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
        private const val MAGIC = 0x574e5402
        private const val MAGIC_WITH_DURATION = 0x574e5403
        private const val QUALITY = 85
        private const val SHAPE = 'x'
    }
}

/**
 * Decodes only this cache's own encrypted derivative payload directly into [Bitmap.Config.HARDWARE] when enabled,
 * falling back to immutable software `ARGB_8888` when hardware bitmaps are disabled or hardware decode fails.
 */
internal fun decodePersistentDisplayThumbnail(
    bytes: ByteArray,
    offset: Int,
    length: Int,
): Bitmap? {
    var hardwareAllocationFailure: OutOfMemoryError? = null
    if (DisplayBitmaps.hardwareEnabled()) {
        val hardwareOpts =
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.HARDWARE
                inMutable = false
            }
        val hardware =
            runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, hardwareOpts) }
                .onFailure { if (it is OutOfMemoryError) hardwareAllocationFailure = it }
                .getOrNull()
        if (hardware != null) return hardware
    }
    val softwareOpts =
        BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
    val software =
        runCatching { BitmapFactory.decodeByteArray(bytes, offset, length, softwareOpts) }
            .onFailure { if (it is OutOfMemoryError) throw it }
            .getOrNull()
    if (software == null) hardwareAllocationFailure?.let { throw it }
    return software
}
