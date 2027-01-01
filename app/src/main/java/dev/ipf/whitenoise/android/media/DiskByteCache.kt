package dev.ipf.whitenoise.android.media

import android.util.Log
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.AuthenticatedMetadata
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.CHUNKED_ENVELOPE_VERSION
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.DEFAULT_MAX_ENTRY_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.ENCRYPTION_CHUNK_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.ENVELOPE_CRYPTO_OVERHEAD_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.ENVELOPE_MAGIC
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.Entry
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.EnvelopeHeader
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.FILE_NAME_MEMO_MAX_KEYS
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.FIXED_ENVELOPE_HEADER_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.HeaderRead
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.HydratedIndex
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.LEGACY_ENVELOPE_VERSION
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.LEGACY_SINGLE_PAYLOAD_MAX_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.MAX_TAG_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.METADATA_AAD_DOMAIN
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.METADATA_AUTH_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.MIN_ENVELOPE_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.PAYLOAD_AAD_DOMAIN
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.PAYLOAD_CRYPTO_OVERHEAD_BYTES
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.PutContext
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.SUFFIX
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.TAG
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.TMP_SUFFIX
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.WrittenEnvelope
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.ensurePlaintextAllocationFits
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.requirePayloadExhausted
import dev.ipf.whitenoise.android.media.DiskByteCacheInternals.validatePlaintext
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
 * Bounded on-disk AES-256-GCM byte cache persisted across restarts as L2 behind [ByteSizeLruCache].
 * Entries live under [cacheDir] as `sha256(namespace + key).enc` with optional authenticated ciphertext tags.
 * Lock order: `hydrationLock` and `directoryMutationLock` before `publicationLock`, then `this` (memory-only)
 * and `fileNameMemo`. Eviction uses LRU access order hydrated from file `lastModified`.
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
    private val entryNamespace: String = "",
    private val deleteFile: (File) -> Boolean = File::delete,
    private val bodyFenceAccount: ((String) -> String)? = null,
) {
    /** Returns the private cache root shared by encrypted entries and ephemeral leases. */
    internal fun siblingCacheRoot(): File = cacheDir.parentFile ?: cacheDir

    private val index = LinkedHashMap<String, Entry>(8, 0.75f, true)

    // Hydration-time transient failures leave envelopes outside the index until restart.
    private val unresolvedEnvelopes = mutableSetOf<String>()
    private val activeTempFiles = HashMap<String, AttachmentBodyFence.Token?>()
    private val tempPolicy = DiskByteCacheTempPolicy.create(cacheDir, SUFFIX, TMP_SUFFIX, bodyFenceAccount, keyProvider)
    private var hydrationEnumerationFailed = false
    private var residentBytes: Long = 0L
    private var hydrated = false
    private var legacyPlaintextWiped = false
    private val hydrationLock = Any()
    private val directoryMutationLock = ReentrantReadWriteLock(true)
    private val publicationLock = Any()

    // Bumped on clear() so deferred puts cannot re-persist signed-out plaintext (#154).
    private val cacheLifetime = StalenessGuard()

    // Bumped on removeByCiphertextTags sweeps so in-flight puts cannot bypass expiry invalidation.
    private val expirySweeps = StalenessGuard()
    private val entryByteLimit = minOf(maxBytes, maxEntryBytes).coerceAtLeast(1L)

    // contains() runs inside composition for every media tile, so repeated lookups of the same key must not
    // re-allocate a digest and re-hash on the main thread during fast scrolls. Access-ordered and bounded. The
    // epoch (fileNameMemoLifetime, guarded by the memo's monitor) makes clear() authoritative: a lookup that was
    // hashing while clear() ran must not re-insert its key, or account/blob identifiers stay reachable after a wipe.
    private val fileNameMemo = LinkedHashMap<String, String>(16, 0.75f, true)
    private val fileNameMemoLifetime = StalenessGuard()

    // No directory I/O in the constructor. AppState calls prepare() on Dispatchers.IO at launch, and the first
    // cache operation remains a lazy fallback for tests or other callers. See #100.

    /** Performs deferred disk initialization. Call from an I/O dispatcher. */
    fun prepare() = ensureHydrated()

    /** Installs one authenticated cold-start index unless a concurrent clear supersedes it. */
    private fun ensureHydrated() {
        if (synchronized(this) { hydrated && legacyPlaintextWiped }) return
        val installedEntries =
            synchronized(hydrationLock) {
                cacheDir.mkdirs()
                val legacyCleanupComplete = wipeLegacyDiskCachePlaintext(cacheDir)
                val generationAtStart =
                    synchronized(this) {
                        if (legacyCleanupComplete) legacyPlaintextWiped = true
                        if (hydrated) null else cacheLifetime.capture()
                    } ?: return
                val snapshot = buildHydratedIndex(generationAtStart)
                val installed =
                    synchronized(this) install@{
                        if (hydrated || !cacheLifetime.isCurrent(generationAtStart)) return@install false
                        index.clear()
                        index.putAll(snapshot.index)
                        unresolvedEnvelopes.clear()
                        unresolvedEnvelopes.addAll(snapshot.unresolvedEnvelopes)
                        hydrationEnumerationFailed = snapshot.enumerationFailed
                        residentBytes = snapshot.residentBytes
                        hydrated = true
                        true
                    }
                if (installed && !snapshot.enumerationFailed) tempPolicy.retainLiveOwners(publicationLock, ::liveSlots)
                installed && snapshot.index.isNotEmpty()
            }
        if (installedEntries) onMutation()
    }

    /**
     * Non-blocking membership check against the hydrated index without stat-ing disk or promoting LRU (#100, #983).
     * Reports false before the first off-thread hydration so composition callers never perform directory I/O.
     */
    fun contains(key: String): Boolean {
        if (!isDiskCacheBodyReadable(key, bodyFenceAccount)) return false
        val hashed = fileNameFor(key)
        return synchronized(this) { hydrated && index.containsKey(hashed) }
    }

    /** The note that [put]'s tag carried for [key], under the same limits as [contains]. It counts as a use. */
    fun noteOf(key: String): String? = if (contains(key)) synchronized(this) { index[fileNameFor(key)]?.note } else null

    /** Definitive off-main probe awaiting hydration and in-flight publications without decrypting. */
    fun containsAfterHydration(key: String): Boolean = presenceAfterHydration(key) == DiskByteCachePresence.Present

    /** Like [containsAfterHydration], separating unresolved startup-read envelopes from misses. */
    internal fun presenceAfterHydration(key: String): DiskByteCachePresence {
        if (!isDiskCacheBodyReadable(key, bodyFenceAccount)) return DiskByteCachePresence.Absent
        ensureHydrated()
        val hashed = fileNameFor(key)
        return synchronized(publicationLock) {
            synchronized(this) {
                when {
                    hydrated && index.containsKey(hashed) -> DiskByteCachePresence.Present
                    hydrated && (hydrationEnumerationFailed || unresolvedEnvelopes.contains(hashed)) ->
                        DiskByteCachePresence.Unresolved
                    else -> DiskByteCachePresence.Absent
                }
            }
        }
    }

    /** The plaintext size indexed for [key], read without decrypting, or null on a miss or when its file is gone. */
    fun plaintextSizeOf(key: String): Long? {
        if (!isDiskCacheBodyReadable(key, bodyFenceAccount)) return null
        ensureHydrated()
        val hashed = fileNameFor(key)
        return synchronized(this) { index[hashed] }?.takeIf { it.file.isFile }?.plaintextSize
    }

    /** Returns an authenticated entry when its bounded allocation fits current heap headroom. */
    fun get(key: String): ByteArray? = getInternal(key, smallOnly = false)

    /**
     * Returns only entries that are safe to promote into the bounded plaintext L1, and only when the entry also fits
     * the caller's [maxBytes], so this read never decrypts an entry that budget would reject.
     */
    fun getIfSmall(
        key: String,
        maxBytes: Long = Long.MAX_VALUE,
    ): ByteArray? = getInternal(key, smallOnly = true, maxBytes = maxBytes)

    /** Authenticates and reads one entry while preserving recoverable misses on resource pressure. */
    private fun getInternal(
        key: String,
        smallOnly: Boolean,
        maxBytes: Long = Long.MAX_VALUE,
    ): ByteArray? {
        val bodyToken = captureDiskCacheBodyToken(key, bodyFenceAccount)
        if (bodyFenceAccount != null && bodyToken == null) return null
        val hashed = fileNameFor(key)
        ensureHydrated()
        // Look up (and LRU-promote) the entry under the lock, then read the
        // file OUTSIDE it. Holding the monitor across decryption serialized
        // every concurrent media load and blocked clear() for the duration of
        // disk I/O. See #99.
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
                // A concurrent clear() (sign-out / account switch) bumps
                // `generation` here, then unlinks files under publicationLock, but an
                // already-open read still succeeds after the unlink on POSIX —
                // so re-check before handing back plaintext for a session that
                // was wiped mid-read. Mirrors put()'s write-side guard (#154).
                // See #376.
                if (!isEntryCurrent(hashed, entry, generation)) return@executeEncryptedRead null
                if (!isDiskCacheBodyCurrent(key, bodyToken, bodyFenceAccount)) return@executeEncryptedRead null
                touchEntryIfStale(entry)
                bytes
            }
        }
    }

    /** Visits bounded authenticated payloads without touching either in-memory or persisted LRU recency. */
    fun forEachStoredEntry(visit: (String, ByteArray) -> Unit) {
        ensureHydrated()
        val (entries, generation) = synchronized(this) { index.toList() to cacheLifetime.capture() }
        entries.forEach { (slot, entry) ->
            val bytes = runCatching { readEncrypted(entry, slot) }.getOrNull() ?: return@forEach
            if (cacheLifetime.isCurrent(generation)) visit(slot, bytes)
        }
    }

    /** Removes a rejected logical entry only while its authenticated content is still the content read. */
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
        val bodyToken = captureDiskCacheBodyToken(key, bodyFenceAccount)
        if (bodyFenceAccount != null && bodyToken == null) return null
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
                        synchronized(this) { activeTempFiles[tmp.name] = bodyToken }
                        openPrivateCacheLease(tmp)
                    }
                // Publication performs the fsync after moving or copying the lease to its presentation directory.
                if (!output.use { readEncryptedTo(entry, hashed, it, cancellationCheck) }) {
                    return@executeEncryptedRead null
                }
                afterLeasePlaintextWritten()
                cancellationCheck()
                if (!isEntryCurrent(hashed, entry, generation)) return@executeEncryptedRead null
                if (!isDiskCacheBodyCurrent(key, bodyToken, bodyFenceAccount)) return@executeEncryptedRead null
                touchEntryIfStale(entry)
                leased = true
                @Suppress("MissingUseCall") // Caller owns closing the returned lease.
                DiskByteCacheLease(tmp, onClosed = { synchronized(this) { activeTempFiles.remove(tmp.name) } })
            }
        } finally {
            // Preserve the encrypted envelope and drop the partial plaintext lease on miss.
            if (!leased) {
                synchronized(this) { activeTempFiles.remove(tmp.name) }
                runCatching { tmp.delete() }
            }
        }
    }

    /**
     * Runs an authenticated read, evicting poisoned entries on authentication or malformed-envelope failures and
     * turning provider faults and allocation failures into a miss.
     */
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
                // Distinguish a vanished backing file from a transient read failure
                // (permission, temporary I/O). Only drop stale index state when the
                // path is actually gone; otherwise report a miss but keep accounting
                // so LRU eviction can still reclaim the bytes. See #1321.
            } else if (!entry.file.isFile) {
                synchronized(this) { detachEntryLocked(hashed, entry) }
            }
            null
        } catch (error: GeneralSecurityException) {
            if (error.isAuthenticationFailure()) evictPoisonedEntry(hashed, entry, generation)
            null
            // Keystore/provider faults are cache misses. Never fall back to
            // writing or returning plaintext when encryption is unavailable.
        } catch (_: ProviderException) {
            null
        } catch (_: OutOfMemoryError) {
            // A cache hit is optional. If the process cannot reserve the single
            // plaintext result array, preserve the authenticated envelope for a
            // later attempt and let the caller continue through its miss path.
            null
        }

    /** True when no wipe intervened since [generation] was captured and [entry] is still indexed for [hashed]. */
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

    /** Checks both invalidation dimensions carried by a deferred publication. */
    private fun publicationTokenIsCurrent(token: DiskByteCachePublicationToken): Boolean =
        cacheLifetime.isCurrent(token.generation) && expirySweeps.isCurrent(token.expirySweepEpoch)

    /** Encrypts and atomically publishes bounded plaintext under a captured invalidation token. */
    fun put(
        key: String,
        bytes: ByteArray,
        token: DiskByteCachePublicationToken,
        ciphertextTag: String? = null,
        bodyToken: AttachmentBodyFence.Token? = null,
    ) {
        if (bytes.isEmpty() || bytes.size.toLong() > entryByteLimit) return
        if (!isDiskCacheBodyCurrent(key, bodyToken, bodyFenceAccount)) return
        if (synchronized(this) { !publicationTokenIsCurrent(token) }) return
        afterPutEpochCaptured()
        ensureHydrated()
        val hashed = fileNameFor(key)
        val file = File(cacheDir, hashed)
        val putContext = preparePutContext(key, hashed, token, bodyToken) ?: return
        val evicted =
            try {
                afterTempFileCreated()
                // Atomic write into sibling `.tmp` then rename so data and metadata stay consistent (#1373).
                val written = writePutEnvelope(putContext, hashed, bytes, ciphertextTag) ?: return
                afterEncryptedWrite()
                if (written.bytes <= 0L || written.bytes > Int.MAX_VALUE) {
                    abortPut(putContext.tmp)
                    return
                }
                val size = bytes.size.toLong()
                commitPut(key, hashed, file, size, token, ciphertextTag, putContext, written, bodyToken) ?: return
            } finally {
                synchronized(this) { activeTempFiles.remove(putContext.tmp.name) }
            }
        deleteStaleEntries(evicted)
        onMutation()
    }

    /** Under the publication lock, snapshots the replaced entry and opens the sibling `.tmp` file for the write. */
    private fun preparePutContext(
        key: String,
        hashed: String,
        token: DiskByteCachePublicationToken,
        bodyToken: AttachmentBodyFence.Token?,
    ): PutContext? =
        withFilePublication {
            val (existingSnapshot, unresolvedAtStart) =
                synchronized(this) {
                    if (!publicationTokenIsCurrent(token)) return@withFilePublication null
                    index[hashed] to unresolvedEnvelopes.contains(hashed)
                }
            val (tmp, output) =
                openFencedDiskCachePutTempFile(tempPolicy, hashed, key, bodyToken) {
                    synchronized(this) { activeTempFiles[it.name] = bodyToken }
                } ?: return@withFilePublication null
            PutContext(tmp, output, existingSnapshot, unresolvedAtStart)
        }

    /** Writes the encrypted envelope into the `.tmp` file; aborts and returns null on any crypto or I/O fault. */
    private fun writePutEnvelope(
        putContext: PutContext,
        hashed: String,
        bytes: ByteArray,
        ciphertextTag: String?,
    ): WrittenEnvelope? =
        runCatchingEnvelopeFaults {
            putContext.output.use { writeEncrypted(it, hashed, bytes, ciphertextTag) }
        } ?: run {
            // Disk full / permission error. L1 still holds the bytes; only surviving a restart is lost.
            abortPut(putContext.tmp)
            null
        }

    /**
     * Renames the finished `.tmp` onto [file] and indexes it, returning entries evicted for budget, or null when
     * the write was superseded and its temp artifacts were dropped.
     */
    @Suppress("LongParameterList", "ReturnCount")
    private fun commitPut(
        key: String,
        hashed: String,
        file: File,
        plaintextSize: Long,
        token: DiskByteCachePublicationToken,
        ciphertextTag: String?,
        putContext: PutContext,
        written: WrittenEnvelope,
        bodyToken: AttachmentBodyFence.Token?,
    ): List<Pair<String, List<File>>>? =
        withFilePublication {
            // Abort if a concurrent clear() or expiry sweep superseded this write (#154, #1033).
            val canPublish =
                synchronized(this) {
                    publicationTokenIsCurrent(token) &&
                        index[hashed] === putContext.existingSnapshot &&
                        unresolvedEnvelopes.contains(hashed) == putContext.unresolvedAtStart
                }
            val renamed =
                canPublish &&
                    publishDiskCacheRename(putContext.tmp, file, key, bodyToken, tempPolicy, renameFile)
            if (!renamed) {
                abortPut(putContext.tmp)
                return@withFilePublication null
            }
            // Detach the superseded entry before directory sync so eviction cannot pick it and
            // unlink the new file. contains() misses until the swap; containsAfterHydration() waits.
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

    /** Encrypts and publishes [bytes] under a freshly captured publication token. */
    fun put(
        key: String,
        bytes: ByteArray,
    ) = put(key, bytes, capturePublicationToken())

    /** Drops one entry's backing file and index row; no-op if absent. */
    fun remove(key: String) = removeStoredEntry(fileNameFor(key))

    /** Deletes one logical entry only when every file is gone; failure preserves its retry inventory. */
    fun checkedRemove(key: String): Boolean = checkedRemoveStoredEntry(fileNameFor(key))

    /** Deletes an enumerated opaque slot without losing its index or unresolved record on unlink failure. */
    fun checkedRemoveStoredEntry(
        hashed: String,
        onlyIfPrimaryMissing: Boolean = false,
        onlyIfOwnedByOrUnmapped: String? = null,
        removedOwners: MutableList<String>? = null,
    ): Boolean {
        ensureHydrated()
        val removed =
            withFilePublication {
                if (onlyIfPrimaryMissing && File(cacheDir, hashed).exists()) return@withFilePublication true
                if (!tempPolicy.matchesRemovalAccount(hashed, onlyIfOwnedByOrUnmapped)) return@withFilePublication true
                val entry = synchronized(this) { index[hashed] }
                val files = entry?.let(::filesFor) ?: filesForUnresolved(hashed)
                if (!checkedDeleteDiskCacheEntry(cacheDir, hashed, files, deleteFile)) return@withFilePublication false
                synchronized(this) {
                    if (entry != null) detachEntryLocked(hashed, entry)
                    unresolvedEnvelopes.remove(hashed)
                }
                if (removedOwners != null) removedOwners += hashed else tempPolicy.accountOwners?.remove(hashed)
                true
            }
        if (removed && !onlyIfPrimaryMissing && onlyIfOwnedByOrUnmapped == null) onMutation()
        return removed
    }

    /** Visits every persisted envelope, sweeping orphaned/retired temps and retrying missing-primary companions. */
    fun checkedForEachStoredEntry(visit: (String, ByteArray) -> Boolean): Boolean {
        ensureHydrated()
        val generation = cacheLifetime.capture()
        return checkedScan.forEach(visit) && cacheLifetime.isCurrent(generation)
    }

    /** Clears entries attributed to [account] plus unmapped/legacy entries while preserving other accounts. */
    fun checkedClearAccount(account: String): Boolean {
        ensureHydrated()
        val removed = mutableListOf<String>()
        val complete =
            checkedScan.clearAccount { slot ->
                checkedRemoveStoredEntry(slot, onlyIfOwnedByOrUnmapped = account, removedOwners = removed)
            }
        tempPolicy.pruneRemovedOwners(publicationLock, removed, ::liveSlots)
        onMutation()
        return complete
    }

    /** Returns the currently tracked account-owner entry count when account fencing is enabled. */
    internal fun accountOwnerEntryCount(): Int? = tempPolicy.accountOwners?.entryCount()

    private fun liveSlots(): Set<String> = synchronized(this) { (index.keys + unresolvedEnvelopes).toSet() }

    private val checkedScan =
        DiskByteCacheCheckedScan(
            tempPolicy,
            ::liveSlots,
            {
                withFilePublication {
                    val active = synchronized(this) { activeTempFiles.toMap() }
                    checkedSweepDiskCacheTempFiles(tempPolicy, active, deleteFile)
                }
            },
            { h -> synchronized(this) { index[h] }?.let { runCatching { readEncrypted(it, h) }.getOrNull() } },
            { hashed, missingOnly -> checkedRemoveStoredEntry(hashed, onlyIfPrimaryMissing = missingOnly) },
        )

    /** Removes an opaque slot returned by [forEachStoredEntry], preserving concurrent publication fencing. */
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

    /** Evicts every entry whose ciphertext tag is in [ciphertextTags], failing closed on unresolved envelopes. */
    fun removeByCiphertextTags(ciphertextTags: Set<String>): Int {
        if (ciphertextTags.isEmpty()) return 0
        ensureHydrated()
        val stale = mutableListOf<Pair<String, List<File>>>()
        val removed = synchronized(publicationLock) { removeTaggedAndUnresolvedLocked(ciphertextTags, stale) }
        deleteStaleEntries(stale)
        if (removed > 0) onMutation()
        return removed
    }

    /** Advances the expiry epoch and detaches tagged and unresolved entries under the index monitor. */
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
            // Fail closed: an unresolved envelope's tag is unauthenticated, so
            // any non-empty sweep must delete all of them rather than risk leaving
            // an expired attachment readable after provider recovery.
            val unresolvedIterator = unresolvedEnvelopes.iterator()
            while (unresolvedIterator.hasNext()) {
                val hashed = unresolvedIterator.next()
                unresolvedIterator.remove()
                stale += hashed to filesForUnresolved(hashed)
                removed++
            }
            removed
        }

    /**
     * Delete each removed entry only while its key remains absent. The liveness
     * check and unlink share [publicationLock] with put's rename, so a same-key
     * re-put cannot publish between them and have its fresh envelope unlinked,
     * while the index monitor (`this`) is never held across disk I/O.
     */
    private fun deleteStaleEntries(stale: List<Pair<String, List<File>>>) {
        val removedOwners = mutableListOf<String>()
        stale.forEach { (hashed, files) ->
            if (synchronized(this) { index.containsKey(hashed) }) return@forEach
            beforeStaleFilesDeleted()
            synchronized(publicationLock) {
                if (synchronized(this) { !index.containsKey(hashed) }) {
                    files.forEach { runCatching { it.delete() } }
                    if (!File(cacheDir, hashed).exists()) removedOwners += hashed
                }
            }
        }
        tempPolicy.pruneRemovedOwners(publicationLock, removedOwners, ::liveSlots)
    }

    private fun filesFor(entry: Entry): List<File> = listOf(entry.file, legacyTagFileFor(entry.file, SUFFIX))

    private fun filesForUnresolved(hashed: String): List<File> {
        val file = File(cacheDir, hashed)
        return listOf(file, legacyTagFileFor(file, SUFFIX))
    }

    /**
     * LRU-evict down to [maxBytes], returning each evicted entry keyed by its hashed name so the caller's
     * deferred delete can skip a concurrent re-put (see [deleteStaleEntries]). Caller holds `this`.
     */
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
                        advanceAndClearMemoLocked()
                        val indexed = index.values.flatMap(::filesFor).toSet()
                        resetIndexLocked()
                        indexed
                    }
                }
            wipeDiskCacheDirectory(cacheDir, files, DISK_CACHE_CLEAR_SUFFIXES, onFailure)
            tempPolicy.accountOwners?.clear()
        }
        onMutation()
    }

    /** Clears disposable entries globally and retains the complete retry inventory if any unlink or scan fails. */
    fun checkedClear(): Boolean {
        val removed =
            directoryMutationLock.write {
                synchronized(publicationLock) {
                    val indexed =
                        synchronized(this) {
                            advanceAndClearMemoLocked()
                            index.values.flatMap(::filesFor) + unresolvedEnvelopes.flatMap(::filesForUnresolved)
                        }
                    checkedClearDiskCacheDirectory(cacheDir, indexed, DISK_CACHE_CLEAR_SUFFIXES, deleteFile).also {
                        if (it) {
                            synchronized(this) { resetIndexLocked() }
                            tempPolicy.accountOwners?.clear()
                        }
                    }
                }
            }
        onMutation()
        return removed
    }

    /** Revokes readers, writers and memoized keys before clearing index state. Caller holds `this`. */
    private fun advanceAndClearMemoLocked() {
        cacheLifetime.advance()
        synchronized(fileNameMemo) {
            fileNameMemoLifetime.advance()
            fileNameMemo.clear()
        }
    }

    /** Resets in-memory accounting after a clear. Caller holds `this`. */
    private fun resetIndexLocked() {
        index.clear()
        unresolvedEnvelopes.clear()
        hydrationEnumerationFailed = false
        residentBytes = 0L
        hydrated = true
    }

    /** Runs [block] under the publication lock while excluding a concurrent [clear]. */
    private inline fun <T> withFilePublication(block: () -> T): T =
        directoryMutationLock.read {
            synchronized(publicationLock, block)
        }

    /** Number of indexed entries, after hydration. */
    fun size(): Int {
        ensureHydrated()
        return synchronized(this) { index.size }
    }

    /** Total on-disk envelope bytes currently indexed, after hydration. */
    fun residentBytes(): Long {
        ensureHydrated()
        return synchronized(this) { residentBytes }
    }

    /** Best-effort removal of a `.tmp` envelope that will not be published. */
    private fun abortPut(tmp: File) = runCatching { tmp.delete() }

    /** Deletes stale startup artifacts only while the observed cache generation remains current. */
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
                ?: return HydratedIndex(hydratedIndex, hydratedBytes, unresolvedDuringHydration, cacheDir.exists())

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
        // Hot-trim if total resident exceeds cap (e.g., cap was reduced
        // since the previous run; or disk filled out-of-band).
        val iterator = hydratedIndex.entries.iterator()
        while (iterator.hasNext() && hydratedBytes > maxBytes) {
            val (_, entry) = iterator.next()
            dropHydrationFiles(listOf(entry.file, legacyTagFileFor(entry.file, SUFFIX)))
            hydratedBytes -= entry.size
            iterator.remove()
        }
        // The envelope is authoritative now; every legacy `.tag` is stale.
        allFiles.filter { it.name.endsWith(DISK_CACHE_LEGACY_TAG_SUFFIX) }.forEach { dropHydrationFiles(listOf(it)) }
        return HydratedIndex(hydratedIndex, hydratedBytes, unresolvedDuringHydration)
    }

    /** Computes the exact authenticated envelope length for the declared plaintext size. */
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

    /** Rejects envelopes whose declaration and physical size cannot describe the same payload. */
    private fun isInvalidEnvelopeSize(
        envelope: EnvelopeHeader,
        fileBytes: Long,
        plaintextBytes: Long,
    ): Boolean =
        fileBytes > Int.MAX_VALUE ||
            plaintextBytes !in 1L..entryByteLimit ||
            fileBytes != expectedEnvelopeBytes(envelope, plaintextBytes)

    /** Encodes a versioned header, choosing chunk authentication for large plaintext. */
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

    /** Classifies an envelope header as authenticated, corrupt, or transiently unreadable. */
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
    /** Parses and bounds the versioned header before any ciphertext allocation. */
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
        requireCacheEnvelope(
            plaintextBytes == null || plaintextBytes in 1L..entryByteLimit,
            "decrypted cache payload exceeds entry limit",
        )
        val tagBytes = if (tagLength == 0) byteArrayOf() else input.readExactly(tagLength)
        return EnvelopeHeader(
            ciphertextTag = tagBytes.toString(Charsets.UTF_8).takeIf { it.isNotBlank() },
            bytes = fixedHeader + plaintextLengthBytes + tagBytes,
            version = version,
            plaintextBytes = plaintextBytes,
        )
    }

    @Throws(GeneralSecurityException::class, IOException::class)
    /** Reads the header and authenticates its metadata record before any payload bytes are trusted. */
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

    /** Binds the metadata record to the file name and the exact header bytes. */
    private fun buildMetadataAad(
        fileName: String,
        header: ByteArray,
    ): ByteArray = METADATA_AAD_DOMAIN + fileName.toByteArray(Charsets.UTF_8) + header

    /** Binds payload ciphertext to its filename, header, and authenticated metadata record. */
    private fun buildPayloadAad(
        fileName: String,
        header: ByteArray,
        metadataIv: ByteArray,
        metadataAuthTag: ByteArray,
    ): ByteArray = PAYLOAD_AAD_DOMAIN + fileName.toByteArray(Charsets.UTF_8) + header + metadataIv + metadataAuthTag

    @Throws(GeneralSecurityException::class, IOException::class)
    /** Writes and durably syncs one metadata-bound authenticated envelope, returning its exact length and identity. */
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
        // Sync the ciphertext before the caller renames it into place so a crash cannot publish a torn envelope.
        if (durableSync) output.fd.sync()
        return WrittenEnvelope(
            bytes = header.size.toLong() + metadataIv.size + metadataAuthTag.size + payloadBytes,
            envelopeId = metadataIv + metadataAuthTag,
        )
    }

    /** Encrypts a large payload in independently authenticated, bounded-size chunks and returns bytes written. */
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

    /** Encrypts one segment under a fresh IV and [aad], returning the bytes written (IV plus ciphertext and tag). */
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
    /** Authenticates [entry]'s metadata and runs [block]; yields null when the file is another generation. */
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
    /** Authenticates one envelope matching [entry] into a bounded byte array, or null if over [maxPlaintextBytes]. */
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
                        ensurePlaintextAllocationFits(plaintextBytes, entryByteLimit, availablePlaintextAllocationBytes)
                        val plaintext = plaintextAllocator(plaintextBytes.toInt())
                        streamChunkedPayload(input, plaintextBytes, payloadAad) { decrypted, offset, chunkBytes ->
                            System.arraycopy(decrypted, 0, plaintext, offset, chunkBytes)
                        }
                        validatePlaintext(plaintext, entryByteLimit)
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
    /** Authenticates an envelope matching [entry] and streams its plaintext into an owner-private file. */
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
    /** Authenticates a single-message legacy payload into a byte array, or null when over [maxPlaintextBytes]. */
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
        val allocBytes = Math.addExact(ciphertextBytes, plaintextBytes)
        ensurePlaintextAllocationFits(allocBytes, entryByteLimit, availablePlaintextAllocationBytes)
        val payloadIv = input.readExactly(AES_GCM_IV_BYTES)
        cancellationCheck()
        val ciphertext = input.readExactly(ciphertextBytes.toInt())
        requirePayloadExhausted(input)
        cancellationCheck()
        val plaintext = newAesGcmDecryptCipher(keyProvider.getOrCreate(), payloadIv, payloadAad).doFinal(ciphertext)
        validatePlaintext(plaintext, entryByteLimit)
        requireCacheEnvelope(plaintext.size.toLong() == plaintextBytes, "invalid decrypted cache payload length")
        return plaintext
    }

    /** Verifies and streams every large-entry chunk while honoring cancellation boundaries. */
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

    /** Removes a corrupt envelope only if it is still the entry that failed authentication. */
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
            tempPolicy.accountOwners?.remove(fileName)
        }
    }

    /** Reports memo occupancy for bounded-key-retention regression tests. */
    internal fun memoizedFileNameKeyCount(): Int = synchronized(fileNameMemo) { fileNameMemo.size }

    /** Hashes privacy-sensitive logical keys into bounded, memoized disk filenames. */
    private fun fileNameFor(key: String): String {
        val epochAtLookup =
            synchronized(fileNameMemo) {
                fileNameMemo[key]?.let { return it }
                fileNameMemoLifetime.capture()
            }
        val fileName = sha256((entryNamespace + key).toByteArray(Charsets.UTF_8)).toHex() + SUFFIX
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

    /** Throttle recency touches so repeated reads don't dirty flash inodes every time. */
    private fun touchEntryIfStale(entry: Entry) {
        touchFileIfStale(entry.file, entry.lastTouchedMs) { entry.lastTouchedMs = it }
    }
}
