package dev.ipf.whitenoise.android.media

import android.util.Log
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.state.StalenessGuard
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Bounded on-disk AES-256-GCM byte cache behind the in-memory L1 cache. Entries live under
 * `sha256(key).enc` with authenticated metadata (optional ciphertext tag) and LRU eviction.
 *
 * Lock order: `hydrationLock` and `directoryMutationLock` before `publicationLock`, then `this`
 * (pure-memory index monitor; never holds disk I/O) and `fileNameMemo`.
 */
internal class DiskByteCache(
    private val cacheDir: File,
    private val maxBytes: Long,
    private val keyProvider: DiskByteCacheKeyProvider,
    maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    private val renameFile: (File, File) -> Boolean = { source, target -> source.renameTo(target) },
    private val syncCacheDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    },
    private val afterTempFileCreated: () -> Unit = {},
    private val afterFileNameHashed: () -> Unit = {},
    private val afterEncryptedWrite: () -> Unit = {},
    private val afterPutEpochCaptured: () -> Unit = {},
    private val beforeStaleFilesDeleted: () -> Unit = {},
    private val beforeOrphanTmpSweep: () -> Unit = {},
    private val afterOrphanTmpSweep: () -> Unit = {},
    private val beforeHydrationDestructiveDelete: () -> Unit = {},
    private val onMutation: () -> Unit = {},
    private val availablePlaintextAllocationBytes: () -> Long = ::defaultAvailablePlaintextAllocationBytes,
    private val plaintextAllocator: (Int) -> ByteArray = { ByteArray(it) },
    private val maxInMemoryEntryBytes: Long = LEGACY_SINGLE_PAYLOAD_MAX_BYTES.toLong(),
    private val afterLeasePlaintextWritten: () -> Unit = {},
    private val durableSync: Boolean = true,
) {
    internal fun siblingCacheRoot(): File = cacheDir.parentFile ?: cacheDir

    private val index = LinkedHashMap<String, Entry>(8, 0.75f, true)
    private val unresolvedEnvelopes = mutableSetOf<String>()
    private var residentBytes: Long = 0L
    private var hydrated = false
    private var legacyPlaintextWiped = false
    private val hydrationLock = Any()
    private val directoryMutationLock = ReentrantReadWriteLock(true)
    private val publicationLock = Any()
    private val cacheLifetime = StalenessGuard()
    private val expirySweeps = StalenessGuard()
    private val entryByteLimit = minOf(maxBytes, maxEntryBytes).coerceAtLeast(1L)
    private val fileNameMemo = LinkedHashMap<String, String>(16, 0.75f, true)
    private val fileNameMemoLifetime = StalenessGuard()

    /** Performs deferred disk initialization. Call from an I/O dispatcher. */
    fun prepare() = ensureHydrated()

    private fun ensureHydrated() {
        if (synchronized(this) { hydrated && legacyPlaintextWiped }) return
        val installedEntries =
            synchronized(hydrationLock) {
                cacheDir.mkdirs()
                val legacyCleanupComplete = wipeLegacyPlaintext()
                val generationAtStart =
                    synchronized(this) {
                        if (legacyCleanupComplete) legacyPlaintextWiped = true
                        if (hydrated) null else cacheLifetime.capture()
                    } ?: return
                val snapshot = buildHydratedIndex(generationAtStart)
                synchronized(this) install@{
                    if (hydrated || !cacheLifetime.isCurrent(generationAtStart)) return@install false
                    index.clear()
                    index.putAll(snapshot.index)
                    unresolvedEnvelopes.clear()
                    unresolvedEnvelopes.addAll(snapshot.unresolvedEnvelopes)
                    residentBytes = snapshot.residentBytes
                    hydrated = true
                    index.isNotEmpty()
                }
            }
        if (installedEntries) onMutation()
    }

    /** Main-thread-safe presence probe backed only by the in-memory index monitor. */
    fun contains(key: String): Boolean {
        val hashed = fileNameFor(key)
        return synchronized(this) { hydrated && index.containsKey(hashed) }
    }

    /** Definitive off-main probe waiting for hydration and any in-flight publication. */
    fun containsAfterHydration(key: String): Boolean {
        ensureHydrated()
        return synchronized(publicationLock) { contains(key) }
    }

    /** Plaintext size recorded for [key] without decrypting, or null on miss. */
    fun plaintextSizeOf(key: String): Long? {
        ensureHydrated()
        val hashed = fileNameFor(key)
        return synchronized(this) { index[hashed]?.plaintextSize }
    }

    /** Returns an authenticated entry when its bounded allocation fits current heap headroom. */
    fun get(key: String): ByteArray? = getInternal(key, smallOnly = false)

    /** Returns only entries safe for L1 promotion and within [maxBytes], without decrypting larger ones. */
    fun getIfSmall(
        key: String,
        maxBytes: Long = Long.MAX_VALUE,
    ): ByteArray? = getInternal(key, smallOnly = true, maxBytes = maxBytes)

    private fun getInternal(
        key: String,
        smallOnly: Boolean,
        maxBytes: Long = Long.MAX_VALUE,
    ): ByteArray? {
        val hashed = fileNameFor(key)
        ensureHydrated()
        val (entry, generation) = synchronized(this) { (index[hashed] ?: return null) to cacheLifetime.capture() }
        val maxPlaintextBytes = if (smallOnly) minOf(maxInMemoryEntryBytes, maxBytes) else null
        return if (maxPlaintextBytes != null && entry.plaintextSize > maxPlaintextBytes) {
            null
        } else {
            executeEncryptedRead(hashed, entry, generation) {
                val bytes = readEncrypted(entry, hashed, maxPlaintextBytes) ?: return@executeEncryptedRead null
                if (maxPlaintextBytes != null && bytes.size.toLong() > maxPlaintextBytes) {
                    return@executeEncryptedRead null
                }
                if (!isEntryCurrent(hashed, entry, generation)) return@executeEncryptedRead null
                touchEntryIfStale(entry)
                bytes
            }
        }
    }

    /** Visits bounded authenticated payloads without touching LRU recency. */
    fun forEachStoredEntry(visit: (String, ByteArray) -> Unit) {
        ensureHydrated()
        val (entries, generation) = synchronized(this) { index.toList() to cacheLifetime.capture() }
        entries.forEach { (slot, entry) ->
            val bytes = runCatching { readEncrypted(entry, slot) }.getOrNull() ?: return@forEach
            if (cacheLifetime.isCurrent(generation)) visit(slot, bytes)
        }
    }

    fun discardIfMatches(
        key: String,
        expected: ByteArray,
    ) = discardStoredEntryIfMatches(fileNameFor(key), expected)

    /** Fences maintenance rejection against an entry replaced since its authenticated snapshot was read. */
    fun discardStoredEntryIfMatches(
        slot: String,
        expected: ByteArray,
    ) {
        val entry = synchronized(this) { index[slot] } ?: return
        val bytes = runCatching { readEncrypted(entry, slot) }.getOrNull()
        if (bytes == null || !bytes.contentEquals(expected)) return
        val stale =
            synchronized(publicationLock) {
                synchronized(this) {
                    if (detachEntryLocked(slot, entry)) listOf(slot to filesFor(entry)) else emptyList()
                }
            }
        if (stale.isNotEmpty()) {
            deleteStaleEntries(stale)
            onMutation()
        }
    }

    /** Authenticates a cache entry into an owner-private temporary file. */
    @Suppress("ReturnCount")
    fun materialize(
        key: String,
        cancellationCheck: () -> Unit = {},
    ): DiskByteCacheLease? {
        val hashed = fileNameFor(key)
        ensureHydrated()
        val (entry, generation) = synchronized(this) { (index[hashed] ?: return null) to cacheLifetime.capture() }
        val tmp = uniqueDiskCacheTempFile(cacheDir, hashed, "lease", TMP_SUFFIX)
        var leased = false
        try {
            return executeEncryptedRead(hashed, entry, generation) {
                cancellationCheck()
                @Suppress("MissingUseCall") // Closed by use below after releasing directoryMutationLock.
                val output =
                    directoryMutationLock.read {
                        if (!isEntryCurrent(hashed, entry, generation)) return@executeEncryptedRead null
                        cacheDir.mkdirs()
                        openPrivateCacheLease(tmp)
                    }
                if (!output.use { readEncryptedTo(entry, hashed, it, cancellationCheck) }) {
                    return@executeEncryptedRead null
                }
                afterLeasePlaintextWritten()
                cancellationCheck()
                if (!isEntryCurrent(hashed, entry, generation)) return@executeEncryptedRead null
                touchEntryIfStale(entry)
                leased = true
                @Suppress("MissingUseCall") // Caller owns closing the returned lease.
                DiskByteCacheLease(tmp)
            }
        } finally {
            if (!leased) runCatching { tmp.delete() }
        }
    }

    private inline fun <T> executeEncryptedRead(
        hashed: String,
        entry: Entry,
        generation: Long,
        block: () -> T?,
    ): T? =
        try {
            block()
        } catch (error: IOException) {
            if (error.isAuthenticationFailure() || error.isMalformedEnvelope()) {
                evictPoisonedEntry(hashed, entry, generation)
            } else if (!entry.file.isFile) {
                synchronized(this) { detachEntryLocked(hashed, entry) }
            }
            null
        } catch (error: GeneralSecurityException) {
            if (error.isAuthenticationFailure()) evictPoisonedEntry(hashed, entry, generation)
            null
        } catch (_: ProviderException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }

    private fun isEntryCurrent(
        hashed: String,
        entry: Entry,
        generation: Long,
    ): Boolean = synchronized(this) { cacheLifetime.isCurrent(generation) && index[hashed] === entry }

    /** Removes [entry] from the index only when it is still the active entry for [hashed]. Caller holds `this`. */
    private fun detachEntryLocked(
        hashed: String,
        entry: Entry,
    ): Boolean {
        if (index[hashed] !== entry) return false
        index.remove(hashed)
        residentBytes -= entry.size
        return true
    }

    /** Captures the wipe and expiry generations that a deferred publication must match. */
    @Synchronized
    fun capturePublicationToken(): DiskByteCachePublicationToken =
        DiskByteCachePublicationToken(
            generation = cacheLifetime.capture(),
            expirySweepEpoch = expirySweeps.capture(),
        )

    private fun publicationTokenIsCurrent(token: DiskByteCachePublicationToken): Boolean =
        cacheLifetime.isCurrent(token.generation) && expirySweeps.isCurrent(token.expirySweepEpoch)

    /** Encrypts and atomically publishes bounded plaintext under a captured invalidation token. */
    fun put(
        key: String,
        bytes: ByteArray,
        token: DiskByteCachePublicationToken,
        ciphertextTag: String? = null,
    ) {
        if (bytes.isEmpty() || bytes.size.toLong() > entryByteLimit) return
        if (synchronized(this) { !publicationTokenIsCurrent(token) }) return
        afterPutEpochCaptured()
        ensureHydrated()
        val hashed = fileNameFor(key)
        val file = File(cacheDir, hashed)
        val putContext = preparePutContext(hashed, token) ?: return
        afterTempFileCreated()
        val written = writePutEnvelope(putContext, hashed, bytes, ciphertextTag) ?: return
        afterEncryptedWrite()
        if (written.bytes <= 0L || written.bytes > Int.MAX_VALUE) {
            abortPut(putContext.tmp)
            return
        }
        val evicted = commitPut(hashed, file, bytes.size.toLong(), token, ciphertextTag, putContext, written) ?: return
        deleteStaleEntries(evicted)
        onMutation()
    }

    private fun preparePutContext(
        hashed: String,
        token: DiskByteCachePublicationToken,
    ): PutContext? =
        withFilePublication {
            val (existingSnapshot, unresolvedAtStart) =
                synchronized(this) {
                    if (!publicationTokenIsCurrent(token)) return@withFilePublication null
                    index[hashed] to unresolvedEnvelopes.contains(hashed)
                }
            cacheDir.mkdirs()
            val tmp = uniqueDiskCacheTempFile(cacheDir, hashed.removeSuffix(SUFFIX), "enc", TMP_SUFFIX)
            val output =
                try {
                    FileOutputStream(tmp)
                } catch (_: IOException) {
                    return@withFilePublication null
                }
            PutContext(tmp, output, existingSnapshot, unresolvedAtStart)
        }

    private fun writePutEnvelope(
        putContext: PutContext,
        hashed: String,
        bytes: ByteArray,
        ciphertextTag: String?,
    ): WrittenEnvelope? =
        runCatchingEnvelopeFaults {
            putContext.output.use { writeEncrypted(it, hashed, bytes, ciphertextTag) }
        } ?: run {
            abortPut(putContext.tmp)
            null
        }

    @Suppress("LongParameterList", "ReturnCount")
    private fun commitPut(
        hashed: String,
        file: File,
        plaintextSize: Long,
        token: DiskByteCachePublicationToken,
        ciphertextTag: String?,
        putContext: PutContext,
        written: WrittenEnvelope,
    ): List<Pair<String, List<File>>>? =
        withFilePublication {
            val canPublish =
                synchronized(this) {
                    publicationTokenIsCurrent(token) &&
                        index[hashed] === putContext.existingSnapshot &&
                        unresolvedEnvelopes.contains(hashed) == putContext.unresolvedAtStart
                }
            if (!canPublish || !renameFile(putContext.tmp, file)) {
                abortPut(putContext.tmp)
                return@withFilePublication null
            }
            putContext.existingSnapshot?.let { existing -> synchronized(this) { detachEntryLocked(hashed, existing) } }
            if (durableSync) runCatching { syncCacheDirectory(cacheDir) }
            synchronized(this) {
                unresolvedEnvelopes.remove(hashed)
                val size = written.bytes.toInt()
                index[hashed] = Entry(file, size, plaintextSize, ciphertextTag, written.envelopeId)
                residentBytes += size
                evictedEntryFiles()
            }
        }

    fun put(
        key: String,
        bytes: ByteArray,
    ) = put(key, bytes, capturePublicationToken())

    fun remove(key: String) = removeStoredEntry(fileNameFor(key))

    private fun removeStoredEntry(hashed: String) {
        ensureHydrated()
        val stale =
            synchronized(publicationLock) {
                synchronized(this) {
                    val entry = index.remove(hashed)
                    when {
                        entry != null -> {
                            residentBytes -= entry.size
                            listOf(hashed to filesFor(entry))
                        }
                        unresolvedEnvelopes.remove(hashed) -> listOf(hashed to filesForUnresolved(hashed))
                        else -> return
                    }
                }
            }
        deleteStaleEntries(stale)
        onMutation()
    }

    /** Evicts every entry whose persisted ciphertext tag is in [ciphertextTags] and fails closed on unresolved ones. */
    fun removeByCiphertextTags(ciphertextTags: Set<String>): Int {
        if (ciphertextTags.isEmpty()) return 0
        ensureHydrated()
        val stale = mutableListOf<Pair<String, List<File>>>()
        val removed = synchronized(publicationLock) { removeTaggedAndUnresolvedLocked(ciphertextTags, stale) }
        deleteStaleEntries(stale)
        if (removed > 0) onMutation()
        return removed
    }

    private fun removeTaggedAndUnresolvedLocked(
        ciphertextTags: Set<String>,
        stale: MutableList<Pair<String, List<File>>>,
    ): Int =
        synchronized(this) {
            expirySweeps.advance()
            var removed = 0
            val iterator = index.entries.iterator()
            while (iterator.hasNext()) {
                val (hashed, entry) = iterator.next()
                if (entry.tag != null && entry.tag in ciphertextTags) {
                    stale += hashed to filesFor(entry)
                    residentBytes -= entry.size
                    iterator.remove()
                    removed++
                }
            }
            val unresolvedIterator = unresolvedEnvelopes.iterator()
            while (unresolvedIterator.hasNext()) {
                val hashed = unresolvedIterator.next()
                unresolvedIterator.remove()
                stale += hashed to filesForUnresolved(hashed)
                removed++
            }
            removed
        }

    private fun deleteStaleEntries(stale: List<Pair<String, List<File>>>) {
        stale.forEach { (hashed, files) ->
            if (synchronized(this) { index.containsKey(hashed) }) return@forEach
            beforeStaleFilesDeleted()
            synchronized(publicationLock) {
                if (synchronized(this) { !index.containsKey(hashed) }) {
                    files.forEach { runCatching { it.delete() } }
                }
            }
        }
    }

    private fun filesFor(entry: Entry): List<File> = listOf(entry.file, legacyTagFileFor(entry.file, SUFFIX))

    private fun filesForUnresolved(hashed: String): List<File> {
        val file = File(cacheDir, hashed)
        return listOf(file, legacyTagFileFor(file, SUFFIX))
    }

    private fun evictedEntryFiles(): List<Pair<String, List<File>>> {
        if (residentBytes <= maxBytes) return emptyList()
        val evicted = mutableListOf<Pair<String, List<File>>>()
        val it = index.entries.iterator()
        while (it.hasNext() && residentBytes > maxBytes) {
            val (hashed, entry) = it.next()
            residentBytes -= entry.size
            it.remove()
            evicted += hashed to filesFor(entry)
        }
        return evicted
    }

    /** Wipes every cache surface and invalidates reads, writes, sweeps, and filename memoization. */
    fun clear(onFailure: (Throwable) -> Unit = {}) {
        directoryMutationLock.write {
            val files =
                synchronized(publicationLock) {
                    synchronized(this) {
                        cacheLifetime.advance()
                        synchronized(fileNameMemo) {
                            fileNameMemoLifetime.advance()
                            fileNameMemo.clear()
                        }
                        val indexed = index.values.flatMap(::filesFor).toSet()
                        index.clear()
                        unresolvedEnvelopes.clear()
                        residentBytes = 0L
                        hydrated = true
                        indexed
                    }
                }
            val suffixes = listOf(SUFFIX, LEGACY_SUFFIX, TMP_SUFFIX, DISK_CACHE_LEGACY_TAG_SUFFIX)
            wipeDiskCacheDirectory(cacheDir, files, suffixes, onFailure)
        }
        onMutation()
    }

    private inline fun <T> withFilePublication(block: () -> T): T =
        directoryMutationLock.read {
            synchronized(publicationLock, block)
        }

    fun size(): Int {
        ensureHydrated()
        return synchronized(this) { index.size }
    }

    fun residentBytes(): Long {
        ensureHydrated()
        return synchronized(this) { residentBytes }
    }

    private fun abortPut(tmp: File) {
        runCatching { tmp.delete() }
    }

    private fun wipeLegacyPlaintext(): Boolean {
        val files = cacheDir.listFiles()
        if (files == null) {
            val directoryAbsent = !cacheDir.exists()
            if (!directoryAbsent) Log.w(TAG, "failed to scan for legacy plaintext")
            return directoryAbsent
        }
        var complete = true
        for (file in files) {
            if (!file.isFile || !file.name.endsWith(LEGACY_SUFFIX)) continue
            val deleted = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
            if (!deleted) {
                complete = false
                Log.w(TAG, "failed to delete legacy plaintext")
                continue
            }
            val encryptedPeer = File(file.parentFile, file.name.removeSuffix(LEGACY_SUFFIX) + SUFFIX)
            if (!encryptedPeer.isFile) runCatching { legacyTagFileFor(file, LEGACY_SUFFIX).delete() }
        }
        return complete
    }

    private fun deleteHydrationArtifactsIfGenerationMatches(
        generationAtStart: Long,
        files: List<File>,
        pauseBeforeDelete: () -> Unit = {},
    ) {
        pauseBeforeDelete()
        synchronized(publicationLock) {
            if (!synchronized(this) { cacheLifetime.isCurrent(generationAtStart) }) return
            files.forEach { file ->
                runCatching { file.delete() }.onFailure { Log.w(TAG, "failed to delete hydration artifact") }
            }
        }
    }

    /** Reconstructs authenticated index metadata without exposing plaintext during startup. */
    private fun buildHydratedIndex(generationAtStart: Long): HydratedIndex {
        val hydratedIndex = LinkedHashMap<String, Entry>(8, 0.75f, true)
        val unresolvedDuringHydration = mutableSetOf<String>()
        var hydratedBytes = 0L
        val allFiles =
            cacheDir.listFiles()?.filter { it.isFile }
                ?: return HydratedIndex(hydratedIndex, hydratedBytes, unresolvedDuringHydration)

        fun dropHydrationFiles(
            files: List<File>,
            pause: () -> Unit = beforeHydrationDestructiveDelete,
        ) = deleteHydrationArtifactsIfGenerationMatches(generationAtStart, files, pause)

        beforeOrphanTmpSweep()
        cacheDir
            .listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(TMP_SUFFIX) }
            ?.forEach { dropHydrationFiles(listOf(it), pause = {}) }
        afterOrphanTmpSweep()

        for (file in allFiles.filter { it.name.endsWith(SUFFIX) }.sortedBy { it.lastModified() }) {
            val size = file.length()
            when (val envelopeRead = readAuthenticatedEnvelopeHeader(file)) {
                is HeaderRead.Valid -> {
                    val metadata = envelopeRead.metadata
                    val envelope = metadata.envelope
                    val plaintextSize =
                        envelope.plaintextBytes ?: (size - envelope.headerBytes - ENVELOPE_CRYPTO_OVERHEAD_BYTES)
                    if (isInvalidEnvelopeSize(envelope, size, plaintextSize)) {
                        dropHydrationFiles(listOf(file, legacyTagFileFor(file, SUFFIX)))
                        continue
                    }
                    hydratedIndex[file.name] =
                        Entry(file, size.toInt(), plaintextSize, envelope.ciphertextTag, metadata.envelopeId())
                    hydratedBytes += size
                }
                HeaderRead.Corrupt -> dropHydrationFiles(listOf(file, legacyTagFileFor(file, SUFFIX)))
                HeaderRead.Transient -> unresolvedDuringHydration.add(file.name)
            }
        }
        val iterator = hydratedIndex.entries.iterator()
        while (iterator.hasNext() && hydratedBytes > maxBytes) {
            val (_, entry) = iterator.next()
            dropHydrationFiles(listOf(entry.file, legacyTagFileFor(entry.file, SUFFIX)))
            hydratedBytes -= entry.size
            iterator.remove()
        }
        allFiles.filter { it.name.endsWith(DISK_CACHE_LEGACY_TAG_SUFFIX) }.forEach { dropHydrationFiles(listOf(it)) }
        return HydratedIndex(hydratedIndex, hydratedBytes, unresolvedDuringHydration)
    }

    private fun expectedEnvelopeBytes(
        envelope: EnvelopeHeader,
        plaintextBytes: Long,
    ): Long =
        if (envelope.version == CHUNKED_ENVELOPE_VERSION) {
            val chunkCount = (plaintextBytes + ENCRYPTION_CHUNK_BYTES - 1L) / ENCRYPTION_CHUNK_BYTES
            envelope.headerBytes + METADATA_AUTH_BYTES + plaintextBytes + chunkCount * PAYLOAD_CRYPTO_OVERHEAD_BYTES
        } else {
            envelope.headerBytes + ENVELOPE_CRYPTO_OVERHEAD_BYTES + plaintextBytes
        }

    private fun isInvalidEnvelopeSize(
        envelope: EnvelopeHeader,
        fileBytes: Long,
        plaintextBytes: Long,
    ): Boolean =
        fileBytes > Int.MAX_VALUE ||
            plaintextBytes !in 1L..entryByteLimit ||
            fileBytes != expectedEnvelopeBytes(envelope, plaintextBytes)

    private data class EnvelopeHeader(
        val ciphertextTag: String?,
        val bytes: ByteArray,
        val version: Byte,
        val plaintextBytes: Long?,
    ) {
        val headerBytes: Int
            get() = bytes.size
    }

    private fun envelopeHeaderBytes(
        ciphertextTag: String?,
        plaintextBytes: Int,
    ): ByteArray {
        val tagBytes = ciphertextTag?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
        require(tagBytes.size <= MAX_TAG_BYTES) { "ciphertext tag exceeds $MAX_TAG_BYTES bytes" }
        val chunked = plaintextBytes > LEGACY_SINGLE_PAYLOAD_MAX_BYTES
        val version = if (chunked) CHUNKED_ENVELOPE_VERSION else LEGACY_ENVELOPE_VERSION
        val plaintextLengthBytes = if (chunked) Long.SIZE_BYTES else 0
        val header = ByteArray(FIXED_ENVELOPE_HEADER_BYTES + plaintextLengthBytes + tagBytes.size)
        System.arraycopy(ENVELOPE_MAGIC, 0, header, 0, ENVELOPE_MAGIC.size)
        header[ENVELOPE_MAGIC.size] = version
        header[ENVELOPE_MAGIC.size + 1] = tagBytes.size.toByte()
        if (chunked) {
            ByteBuffer.wrap(header, FIXED_ENVELOPE_HEADER_BYTES, Long.SIZE_BYTES).putLong(plaintextBytes.toLong())
        }
        if (tagBytes.isNotEmpty()) {
            System.arraycopy(tagBytes, 0, header, FIXED_ENVELOPE_HEADER_BYTES + plaintextLengthBytes, tagBytes.size)
        }
        return header
    }

    private sealed interface HeaderRead {
        class Valid(
            val metadata: AuthenticatedMetadata,
        ) : HeaderRead

        data object Corrupt : HeaderRead

        data object Transient : HeaderRead
    }

    private fun readAuthenticatedEnvelopeHeader(file: File): HeaderRead {
        if (file.length() < MIN_ENVELOPE_BYTES) return HeaderRead.Corrupt
        return try {
            FileInputStream(file).use { HeaderRead.Valid(readAndAuthenticateMetadata(it, file.name)) }
        } catch (error: IOException) {
            if (error.isAuthenticationFailure() || error.isMalformedEnvelope()) {
                HeaderRead.Corrupt
            } else {
                HeaderRead.Transient
            }
        } catch (error: GeneralSecurityException) {
            if (error.isAuthenticationFailure()) HeaderRead.Corrupt else HeaderRead.Transient
        } catch (_: ProviderException) {
            HeaderRead.Transient
        }
    }

    @Throws(IOException::class)
    private fun readEnvelopeHeader(input: InputStream): EnvelopeHeader {
        val fixedHeader = input.readExactly(FIXED_ENVELOPE_HEADER_BYTES)
        val version = fixedHeader[ENVELOPE_MAGIC.size]
        val magicOk = fixedHeader.copyOfRange(0, ENVELOPE_MAGIC.size).contentEquals(ENVELOPE_MAGIC)
        requireCacheEnvelope(magicOk, "invalid cache envelope magic")
        val versionOk = version == LEGACY_ENVELOPE_VERSION || version == CHUNKED_ENVELOPE_VERSION
        requireCacheEnvelope(versionOk, "unsupported cache envelope version")
        val tagLength = fixedHeader[ENVELOPE_MAGIC.size + 1].toInt() and 0xFF
        val plaintextLengthBytes =
            if (version == CHUNKED_ENVELOPE_VERSION) input.readExactly(Long.SIZE_BYTES) else byteArrayOf()
        val plaintextBytes = plaintextLengthBytes.takeIf { it.isNotEmpty() }?.let { ByteBuffer.wrap(it).long }
        requireCacheEnvelope(plaintextBytes == null || plaintextBytes in 1L..entryByteLimit, "payload exceeds limit")
        val tagBytes = if (tagLength == 0) byteArrayOf() else input.readExactly(tagLength)
        return EnvelopeHeader(
            ciphertextTag = tagBytes.toString(Charsets.UTF_8).takeIf { it.isNotBlank() },
            bytes = fixedHeader + plaintextLengthBytes + tagBytes,
            version = version,
            plaintextBytes = plaintextBytes,
        )
    }

    @Throws(GeneralSecurityException::class, IOException::class)
    private fun readAndAuthenticateMetadata(
        input: InputStream,
        fileName: String,
    ): AuthenticatedMetadata {
        val envelope = readEnvelopeHeader(input)
        val metadataIv = input.readExactly(AES_GCM_IV_BYTES)
        val metadataAuthTag = input.readExactly(AES_GCM_TAG_BYTES)
        val metadataAad = buildMetadataAad(fileName, envelope.bytes)
        newAesGcmDecryptCipher(keyProvider.getOrCreate(), metadataIv, metadataAad).doFinal(metadataAuthTag)
        return AuthenticatedMetadata(envelope, metadataIv, metadataAuthTag)
    }

    private fun buildMetadataAad(
        fileName: String,
        header: ByteArray,
    ): ByteArray = METADATA_AAD_DOMAIN + fileName.toByteArray(Charsets.UTF_8) + header

    private fun buildPayloadAad(
        fileName: String,
        header: ByteArray,
        metadataIv: ByteArray,
        metadataAuthTag: ByteArray,
    ): ByteArray = PAYLOAD_AAD_DOMAIN + fileName.toByteArray(Charsets.UTF_8) + header + metadataIv + metadataAuthTag

    @Throws(GeneralSecurityException::class, IOException::class)
    private fun writeEncrypted(
        output: FileOutputStream,
        fileName: String,
        plaintext: ByteArray,
        ciphertextTag: String?,
    ): WrittenEnvelope {
        val header = envelopeHeaderBytes(ciphertextTag, plaintext.size)
        val metadataAad = buildMetadataAad(fileName, header)
        val metadataCipher = newAesGcmEncryptCipher(keyProvider.getOrCreate(), metadataAad)
        val metadataIv = metadataCipher.iv
        val metadataAuthTag = metadataCipher.doFinal()
        if (metadataAuthTag.size != AES_GCM_TAG_BYTES) {
            throw GeneralSecurityException("AES-GCM provider returned a ${metadataAuthTag.size}-byte metadata tag")
        }
        output.write(header)
        output.write(metadataIv)
        output.write(metadataAuthTag)
        val payloadAad = buildPayloadAad(fileName, header, metadataIv, metadataAuthTag)
        val payloadBytes =
            if (header[ENVELOPE_MAGIC.size] == CHUNKED_ENVELOPE_VERSION) {
                writeChunkedPayload(output, plaintext, payloadAad)
            } else {
                writeEncryptedSegment(output, plaintext, 0, plaintext.size, payloadAad)
            }
        if (durableSync) output.fd.sync()
        return WrittenEnvelope(
            bytes = header.size.toLong() + metadataIv.size + metadataAuthTag.size + payloadBytes,
            envelopeId = metadataIv + metadataAuthTag,
        )
    }

    private fun writeChunkedPayload(
        output: FileOutputStream,
        plaintext: ByteArray,
        payloadAad: ByteArray,
    ): Long {
        var offset = 0
        var chunkIndex = 0
        var written = 0L
        while (offset < plaintext.size) {
            val chunkBytes = minOf(ENCRYPTION_CHUNK_BYTES, plaintext.size - offset)
            val aad = buildCacheChunkAad(payloadAad, chunkIndex, chunkBytes)
            written += writeEncryptedSegment(output, plaintext, offset, chunkBytes, aad)
            offset += chunkBytes
            chunkIndex += 1
        }
        return written
    }

    private fun writeEncryptedSegment(
        output: FileOutputStream,
        plaintext: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray,
    ): Long {
        val cipher = newAesGcmEncryptCipher(keyProvider.getOrCreate(), aad)
        val ciphertext = cipher.doFinal(plaintext, offset, length)
        output.write(cipher.iv)
        output.write(ciphertext)
        return cipher.iv.size.toLong() + ciphertext.size
    }

    @Throws(GeneralSecurityException::class, IOException::class)
    private inline fun <T> openAuthenticatedEnvelope(
        entry: Entry,
        fileName: String,
        block: (FileInputStream, AuthenticatedMetadata, ByteArray) -> T?,
    ): T? =
        FileInputStream(entry.file).use { input ->
            val authenticated = readAndAuthenticateMetadata(input, fileName)
            if (!authenticated.matches(entry.envelopeId)) return@use null
            val payloadAad =
                buildPayloadAad(
                    fileName,
                    authenticated.envelope.bytes,
                    authenticated.metadataIv,
                    authenticated.metadataAuthTag,
                )
            block(input, authenticated, payloadAad)
        }

    @Throws(GeneralSecurityException::class, IOException::class)
    private fun readEncrypted(
        entry: Entry,
        fileName: String,
        maxPlaintextBytes: Long? = null,
    ): ByteArray? =
        openAuthenticatedEnvelope(entry, fileName) { input, authenticated, payloadAad ->
            val bytes =
                when (authenticated.envelope.version) {
                    CHUNKED_ENVELOPE_VERSION -> {
                        val plaintextBytes = authenticated.envelope.plaintextBytes!!
                        if (maxPlaintextBytes != null && plaintextBytes > maxPlaintextBytes) {
                            return@openAuthenticatedEnvelope null
                        }
                        ensurePlaintextAllocationFits(plaintextBytes)
                        val plaintext = plaintextAllocator(plaintextBytes.toInt())
                        streamChunkedPayload(input, plaintextBytes, payloadAad) { decrypted, offset, chunkBytes ->
                            System.arraycopy(decrypted, 0, plaintext, offset, chunkBytes)
                        }
                        validatePlaintext(plaintext)
                        plaintext
                    }
                    else ->
                        decryptLegacyPayload(
                            input = input,
                            fileBytes = input.channel.size(),
                            headerBytes = authenticated.envelope.headerBytes,
                            payloadAad = payloadAad,
                            maxPlaintextBytes = maxPlaintextBytes,
                        )
                }
            bytes?.takeIf { maxPlaintextBytes == null || it.size.toLong() <= maxPlaintextBytes }
        }

    @Throws(GeneralSecurityException::class, IOException::class)
    private fun readEncryptedTo(
        entry: Entry,
        fileName: String,
        output: FileOutputStream,
        cancellationCheck: () -> Unit,
    ): Boolean =
        openAuthenticatedEnvelope(entry, fileName) { input, authenticated, payloadAad ->
            when (authenticated.envelope.version) {
                CHUNKED_ENVELOPE_VERSION ->
                    streamChunkedPayload(
                        input = input,
                        plaintextBytes = authenticated.envelope.plaintextBytes!!,
                        payloadAad = payloadAad,
                        cancellationCheck = cancellationCheck,
                    ) { decrypted, _, _ -> output.write(decrypted) }
                else -> {
                    val plaintext =
                        decryptLegacyPayload(
                            input = input,
                            fileBytes = input.channel.size(),
                            headerBytes = authenticated.envelope.headerBytes,
                            payloadAad = payloadAad,
                            cancellationCheck = cancellationCheck,
                        ) ?: return@openAuthenticatedEnvelope false
                    output.write(plaintext)
                }
            }
            true
        } ?: false

    @Suppress("LongParameterList")
    private fun decryptLegacyPayload(
        input: InputStream,
        fileBytes: Long,
        headerBytes: Int,
        payloadAad: ByteArray,
        maxPlaintextBytes: Long? = null,
        cancellationCheck: () -> Unit = {},
    ): ByteArray? {
        val ciphertextBytes = fileBytes - headerBytes - METADATA_AUTH_BYTES - AES_GCM_IV_BYTES
        requireCacheEnvelope(ciphertextBytes >= AES_GCM_TAG_BYTES, "truncated encrypted cache payload")
        val plaintextBytes = ciphertextBytes - AES_GCM_TAG_BYTES
        val maxLegacy = minOf(LEGACY_SINGLE_PAYLOAD_MAX_BYTES.toLong(), entryByteLimit)
        requireCacheEnvelope(plaintextBytes <= maxLegacy, "legacy encrypted cache payload exceeds safe limit")
        if (maxPlaintextBytes != null && plaintextBytes > maxPlaintextBytes) return null
        ensurePlaintextAllocationFits(Math.addExact(ciphertextBytes, plaintextBytes))
        val payloadIv = input.readExactly(AES_GCM_IV_BYTES)
        cancellationCheck()
        val ciphertext = input.readExactly(ciphertextBytes.toInt())
        requirePayloadExhausted(input)
        cancellationCheck()
        val plaintext = newAesGcmDecryptCipher(keyProvider.getOrCreate(), payloadIv, payloadAad).doFinal(ciphertext)
        validatePlaintext(plaintext)
        requireCacheEnvelope(plaintext.size.toLong() == plaintextBytes, "invalid decrypted cache payload length")
        return plaintext
    }

    private fun streamChunkedPayload(
        input: InputStream,
        plaintextBytes: Long,
        payloadAad: ByteArray,
        cancellationCheck: () -> Unit = {},
        onChunk: (decrypted: ByteArray, offset: Int, chunkBytes: Int) -> Unit,
    ) {
        var processed = 0L
        var chunkIndex = 0
        while (processed < plaintextBytes) {
            cancellationCheck()
            val chunkBytes = minOf(ENCRYPTION_CHUNK_BYTES.toLong(), plaintextBytes - processed).toInt()
            val payloadIv = input.readExactly(AES_GCM_IV_BYTES)
            val ciphertext = input.readExactly(chunkBytes + AES_GCM_TAG_BYTES)
            val aad = buildCacheChunkAad(payloadAad, chunkIndex, chunkBytes)
            val decrypted = newAesGcmDecryptCipher(keyProvider.getOrCreate(), payloadIv, aad).doFinal(ciphertext)
            if (decrypted.size != chunkBytes) throw IOException("invalid decrypted cache chunk length")
            onChunk(decrypted, processed.toInt(), chunkBytes)
            processed += decrypted.size
            chunkIndex += 1
        }
        requirePayloadExhausted(input)
        if (processed != plaintextBytes) throw IOException("invalid decrypted cache payload length")
    }

    private fun requirePayloadExhausted(input: InputStream) {
        if (input.read() >= 0) throw IOException("encrypted cache payload exceeds entry limit")
    }

    private fun ensurePlaintextAllocationFits(plaintextBytes: Long) {
        val allocationLimit = minOf(entryByteLimit, Int.MAX_VALUE.toLong())
        if (plaintextBytes !in 1L..allocationLimit) throw IOException("decrypted cache payload exceeds entry limit")
        if (plaintextBytes > availablePlaintextAllocationBytes()) {
            throw IOException("decrypted cache payload exceeds memory budget")
        }
    }

    private fun validatePlaintext(plaintext: ByteArray) {
        if (plaintext.isEmpty()) throw IOException("empty decrypted cache payload")
        if (plaintext.size.toLong() > entryByteLimit) throw IOException("decrypted cache payload exceeds entry limit")
    }

    private fun evictPoisonedEntry(
        fileName: String,
        entry: Entry,
        generationAtLookup: Long,
    ) {
        synchronized(publicationLock) {
            if (!isEntryCurrent(fileName, entry, generationAtLookup)) return
            if (entry.file.exists() && !entry.file.delete()) return
            runCatching { legacyTagFileFor(entry.file, SUFFIX).delete() }
            synchronized(this) {
                if (cacheLifetime.isCurrent(generationAtLookup)) detachEntryLocked(fileName, entry)
            }
        }
    }

    internal fun memoizedFileNameKeyCount(): Int = synchronized(fileNameMemo) { fileNameMemo.size }

    private fun fileNameFor(key: String): String {
        val epochAtLookup =
            synchronized(fileNameMemo) {
                fileNameMemo[key]?.let { return it }
                fileNameMemoLifetime.capture()
            }
        val fileName = sha256(key.toByteArray(Charsets.UTF_8)).toHex() + SUFFIX
        afterFileNameHashed()
        synchronized(fileNameMemo) {
            if (fileNameMemoLifetime.isCurrent(epochAtLookup)) {
                fileNameMemo[key] = fileName
                if (fileNameMemo.size > FILE_NAME_MEMO_MAX_KEYS) {
                    val eldest = fileNameMemo.keys.iterator()
                    eldest.next()
                    eldest.remove()
                }
            }
        }
        return fileName
    }

    private fun touchEntryIfStale(entry: Entry) {
        touchFileIfStale(entry.file, entry.lastTouchedMs) { entry.lastTouchedMs = it }
    }

    private data class AuthenticatedMetadata(
        val envelope: EnvelopeHeader,
        val metadataIv: ByteArray,
        val metadataAuthTag: ByteArray,
    ) {
        fun envelopeId(): ByteArray = metadataIv + metadataAuthTag

        fun matches(expectedEnvelopeId: ByteArray): Boolean = envelopeId().contentEquals(expectedEnvelopeId)
    }

    private class WrittenEnvelope(
        val bytes: Long,
        val envelopeId: ByteArray,
    )

    private data class PutContext(
        val tmp: File,
        val output: FileOutputStream,
        val existingSnapshot: Entry?,
        val unresolvedAtStart: Boolean,
    )

    private class Entry(
        val file: File,
        val size: Int,
        val plaintextSize: Long,
        val tag: String?,
        val envelopeId: ByteArray,
        @Volatile var lastTouchedMs: Long = 0L,
    )

    private data class HydratedIndex(
        val index: LinkedHashMap<String, Entry>,
        val residentBytes: Long,
        val unresolvedEnvelopes: Set<String>,
    )

    private companion object {
        const val TAG = "DiskByteCache"
        const val SUFFIX = ".enc"
        const val LEGACY_SUFFIX = ".bin"
        const val TMP_SUFFIX = ".tmp"
        const val LEGACY_ENVELOPE_VERSION: Byte = 2
        const val CHUNKED_ENVELOPE_VERSION: Byte = 3
        const val MAX_TAG_BYTES = 255
        const val METADATA_AUTH_BYTES = AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES
        const val PAYLOAD_CRYPTO_OVERHEAD_BYTES = AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES
        const val ENVELOPE_CRYPTO_OVERHEAD_BYTES = METADATA_AUTH_BYTES + PAYLOAD_CRYPTO_OVERHEAD_BYTES
        const val FIXED_ENVELOPE_HEADER_BYTES = 6
        const val MIN_ENVELOPE_BYTES = FIXED_ENVELOPE_HEADER_BYTES + ENVELOPE_CRYPTO_OVERHEAD_BYTES + 1L
        const val ENCRYPTION_CHUNK_BYTES = 256 * 1024
        const val LEGACY_SINGLE_PAYLOAD_MAX_BYTES = 1024 * 1024
        const val DEFAULT_MAX_ENTRY_BYTES: Long = 16L * 1024L * 1024L
        const val FILE_NAME_MEMO_MAX_KEYS = 512
        val ENVELOPE_MAGIC = byteArrayOf('W'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte())
        val METADATA_AAD_DOMAIN = "WN-DC-META".toByteArray(Charsets.UTF_8)
        val PAYLOAD_AAD_DOMAIN = "WN-DC-PAY".toByteArray(Charsets.UTF_8)
    }
}
