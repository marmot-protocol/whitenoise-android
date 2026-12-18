package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import kotlin.coroutines.cancellation.CancellationException

@Suppress("LargeClass") // Cache lifecycle scenarios share one disk fixture; split by topic from a larger suite.
internal class DiskByteCacheTest : DiskByteCacheTestBase() {
    @Test
    fun memoizedFileNamesAreDroppedByClear() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.contains("account-a:blob-1")
        assertEquals(1, cache.memoizedFileNameKeyCount())

        cache.clear()

        assertEquals(0, cache.memoizedFileNameKeyCount())
    }

    @Test
    fun clearDuringHashingCannotResurrectMemoizedKeys() {
        // Deterministic interleaving: the lookup misses, hashes the key, and a
        // clear() lands before the memo insert — the stale key must be
        // rejected, not re-inserted after the wipe.
        var cache: DiskByteCache? = null
        var clearOnceMidHash = true
        cache =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                afterFileNameHashed = {
                    if (clearOnceMidHash) {
                        clearOnceMidHash = false
                        cache!!.clear()
                    }
                },
            )

        cache.contains("old-account:blob-1")

        assertEquals(0, cache.memoizedFileNameKeyCount())
    }

    @Test
    fun definitiveContainsHydratesAColdIndexBeforeReporting() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("cached", byteArrayOf(1, 2, 3))
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertFalse("the composition-safe peek remains non-blocking", reopened.contains("cached"))
        assertTrue(reopened.containsAfterHydration("cached"))
        assertFalse(reopened.containsAfterHydration("missing"))
    }

    @Test
    fun putThenGet_roundTripsThroughDisk() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val payload = ByteArray(40) { it.toByte() }
        cache.put("k", payload)
        val out = cache.get("k")
        assertNotNull(out)
        assertTrue(out!!.contentEquals(payload))
        assertEquals(102L, cache.residentBytes())
    }

    @Test
    fun put_persistsCiphertextInsteadOfPlaintext() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val payload = "private attachment bytes".toByteArray()

        cache.put("k", payload)

        val stored = dir.listFiles()!!.single { it.name.endsWith(".enc") }.readBytes()
        assertFalse("decrypted media must not be persisted verbatim", stored.contentEquals(payload))
        assertEquals(
            "AES-GCM envelope stores a 6-byte header, metadata auth, and payload IV/tag",
            payload.size + 62,
            stored.size,
        )
    }

    @Test
    fun oneByteEntry_survivesRestart() {
        val payload = byteArrayOf(7)
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("tiny", payload)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertTrue(reopened.get("tiny")!!.contentEquals(payload))
    }

    /** Rejects pre-envelope data even when its first byte resembles a supported version. */
    @Test
    fun malformedPreEnvelopeEntry_withVersionLikeIvPrefix_isRejectedDuringHydration() {
        val file = File(dir, sha256Hex("legacy") + ".enc")
        file.writeBytes(ByteArray(64).also { bytes -> bytes[0] = 1 })

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertEquals(0, reopened.size())
        assertFalse(file.exists())
    }

    /** Confirms a lease cleanup failure is diagnostic-only after publication completes. */
    @Test
    fun leaseCloseDoesNotMaskCompletedPublicationWhenDeletionFails() {
        val backing = File(dir, "undeletable.lease").apply { writeBytes(byteArrayOf(1)) }
        val undeletable =
            object : File(backing.absolutePath) {
                /** Simulates a filesystem cleanup failure without replacing the published result. */
                override fun delete(): Boolean = false
            }

        var diagnostic: String? = null
        DiskByteCacheLease(undeletable) { diagnostic = it }.close()
        assertTrue(backing.exists())
        assertTrue(diagnostic?.contains("failed to delete plaintext cache lease") == true)
    }

    @Test
    fun hydrationSweepsLegacySidecar_evenWhenEnvelopeExists() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            .put("k", ByteArray(32) { 1 }, DiskByteCachePublicationToken(0, 0), "old-ciphertext")
        val legacySidecar = File(dir, sha256Hex("k") + ".tag").also { it.writeText("stale-ciphertext") }

        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).size()

        assertFalse("the single-file format never retains legacy sidecars", legacySidecar.exists())
    }

    @Test
    fun repeatedWritesUseFreshRandomIvs() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val payload = ByteArray(32) { 7 }
        cache.put("k", payload)
        val file = File(dir, sha256Hex("k") + ".enc")
        val first = file.readBytes()

        cache.put("k", payload)
        val second = file.readBytes()

        assertFalse(
            "same plaintext must not reuse an AES-GCM IV",
            first.copyOfRange(6, 18).contentEquals(second.copyOfRange(6, 18)),
        )
        assertTrue(cache.get("k")!!.contentEquals(payload))
    }

    @Test
    fun encryptedEntries_areBoundToTheirHashedCacheKey() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val first = ByteArray(32) { 1 }
        cache.put("first", first)
        cache.put("second", ByteArray(32) { 2 })
        val firstFile = File(dir, sha256Hex("first") + ".enc")
        val secondFile = File(dir, sha256Hex("second") + ".enc")

        secondFile.writeBytes(firstFile.readBytes())

        assertNull("moving ciphertext to another cache key must fail authentication", cache.get("second"))
        assertFalse("the poisoned entry must be removed from the index", cache.contains("second"))
        assertFalse("the poisoned ciphertext must be deleted", secondFile.exists())
        assertEquals(1, cache.size())
    }

    /** A tampered or truncated entry reads as a miss and is evicted from disk so it cannot poison later reads. */
    @Test
    fun corruptPayloadIsRejectedAndPoisonedEntryIsEvicted() {
        listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "tampered tag" to { bytes -> bytes.also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() } },
            "truncated" to { bytes -> bytes.copyOf(55) },
        ).forEach { (label, corrupt) ->
            val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            cache.put(label, ByteArray(32) { it.toByte() })
            val encrypted = File(dir, sha256Hex(label) + ".enc")
            encrypted.writeBytes(corrupt(encrypted.readBytes()))

            assertNull(label, cache.get(label))
            assertFalse("$label: authentication failure must evict the index row", cache.contains(label))
            assertFalse("$label: authentication failure must delete the envelope", encrypted.exists())
            assertEquals(label, 0L, cache.residentBytes())
        }
    }

    @Test
    fun legacyPlaintextEntries_areWipedInsteadOfMigrated() {
        val key = "legacy"
        val legacy = File(dir, sha256Hex(key) + ".bin").also { it.writeText("decrypted media") }
        val legacyTag = File(dir, sha256Hex(key) + ".tag").also { it.writeText("ciphertext-hash") }
        val foreign = File(dir, "keep-me.txt").also { it.writeText("foreign") }

        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertEquals(0, cache.size())
        assertNull(cache.get(key))
        assertFalse("upgrade must delete legacy plaintext", legacy.exists())
        assertFalse("legacy metadata must not be orphaned", legacyTag.exists())
        assertTrue("foreign cache-directory files are not ours to wipe", foreign.isFile)
    }

    @Test
    fun prepareWipesLegacyPlaintextBeforeFirstCacheAccess() {
        val legacy = File(dir, sha256Hex("legacy") + ".bin").also { it.writeText("decrypted media") }
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(legacy.isFile)

        cache.prepare()

        assertFalse("background startup preparation must delete legacy plaintext", legacy.exists())
    }

    @Test
    fun unavailableKeyFailsClosedWithoutPersistingPlaintext() {
        val existingPayload = "already encrypted".toByteArray()
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("existing", existingPayload)
        val unavailableKey =
            DiskByteCacheKeyProvider {
                throw ProviderException("keystore unavailable")
            }
        val cache = DiskByteCache(dir, keyProvider = unavailableKey, maxBytes = 1024)

        assertNull("provider failure on read must be a cache miss", cache.get("existing"))
        cache.put("new", "private attachment bytes".toByteArray())

        assertFalse(File(dir, sha256Hex("new") + ".enc").exists())
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".bin") } ?: true)
    }

    /** Confirms entries larger than the configured plaintext bound are never persisted. */
    @Test
    fun oversizedEntry_isNotPersistedOrReadBack() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024, maxEntryBytes = 64)
        cache.put("too-large", ByteArray(65))

        assertNull(cache.get("too-large"))
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".enc") } ?: true)
    }

    /** Ensures a stricter restarted cache drops an envelope before attempting plaintext reads. */
    @Test
    fun rehydrateDropsOversizedEntryBeforeReadBytes() {
        val writer = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024, maxEntryBytes = 128)
        writer.put("large", ByteArray(120) { 1 })

        val tighter = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024, maxEntryBytes = 64)
        assertNull(tighter.get("large"))
        assertEquals(0L, tighter.residentBytes())
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".enc") } ?: true)
    }

    /** Deletes a chunked envelope above a lowered entry limit instead of stranding it outside the LRU budget. */
    @Test
    fun hydrationDeletesChunkedEnvelopeAboveLoweredEntryLimit() {
        val payloadBytes = 1024 * 1024 + 1
        val file = writeChunkedEntry("chunked", payloadBytes)

        val keyResolutions = AtomicInteger()
        val tighter = chunkedCache(maxEntryBytes = payloadBytes - 1L, countingKeyProvider(keyResolutions))

        assertNull(tighter.get("chunked"))
        assertEquals(0L, tighter.residentBytes())
        assertFalse("an over-limit chunked envelope must be deleted at hydration", file.exists())
        assertEquals("the header check must reject before resolving the key", 0, keyResolutions.get())
    }

    /** Deletes a chunked envelope whose header declares a zero plaintext length. */
    @Test
    fun hydrationDeletesChunkedEnvelopeDeclaringZeroLength() {
        val file = writeChunkedEntry("zero", 1024 * 1024 + 1)
        val bytes = file.readBytes()
        bytes.fill(0, fromIndex = 6, toIndex = 6 + Long.SIZE_BYTES)
        file.writeBytes(bytes)

        val keyResolutions = AtomicInteger()
        val reopened = chunkedCache(maxEntryBytes = 2L * 1024L * 1024L, countingKeyProvider(keyResolutions))

        assertNull(reopened.get("zero"))
        assertEquals(0L, reopened.residentBytes())
        assertFalse("a zero-length chunked envelope must be deleted at hydration", file.exists())
        assertEquals("the header check must reject before resolving the key", 0, keyResolutions.get())
    }

    /** Control for the rejection tests: a valid chunked envelope survives hydration and reads through the key. */
    @Test
    fun hydrationResolvesKeyForValidChunkedEnvelope() {
        val payloadBytes = 1024 * 1024 + 1
        writeChunkedEntry("valid", payloadBytes)
        val keyResolutions = AtomicInteger()

        val reopened = chunkedCache(maxEntryBytes = 2L * 1024L * 1024L, countingKeyProvider(keyResolutions))

        assertEquals(payloadBytes, reopened.get("valid")?.size)
        assertTrue("a valid envelope must authenticate with the key", keyResolutions.get() > 0)
    }

    /** Writes [payloadBytes] through the chunked v3 format and returns its envelope file. */
    private fun writeChunkedEntry(
        key: String,
        payloadBytes: Int,
    ): File {
        chunkedCache(maxEntryBytes = 2L * 1024L * 1024L).put(key, ByteArray(payloadBytes) { 7 })
        val file = File(dir, sha256Hex(key) + ".enc")
        assertEquals("the fixture must use the chunked format", 3, file.readBytes()[4].toInt())
        return file
    }

    /** Counts each key resolution before delegating to the shared test key. */
    private fun countingKeyProvider(calls: AtomicInteger) =
        DiskByteCacheKeyProvider {
            calls.incrementAndGet()
            keyProvider.getOrCreate()
        }

    /** Builds a cache over [dir] with room for chunked entries and the given [maxEntryBytes]. */
    private fun chunkedCache(
        maxEntryBytes: Long,
        provider: DiskByteCacheKeyProvider = keyProvider,
    ): DiskByteCache =
        DiskByteCache(
            dir,
            keyProvider = provider,
            maxBytes = 4L * 1024L * 1024L,
            maxEntryBytes = maxEntryBytes,
            availablePlaintextAllocationBytes = { Long.MAX_VALUE },
        )

    /** Verifies large entries use chunk authentication and materialize without whole-result allocation. */
    @Test
    fun largeEntry_usesChunkAuthenticatedEnvelopeAndRoundTrips() {
        val payload = ByteArray(1024 * 1024 + 37) { index -> (index * 31).toByte() }
        val nearLimit = payload.size.toLong() + 1L
        val cache =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = nearLimit,
                availablePlaintextAllocationBytes = { Long.MAX_VALUE },
            )

        cache.put("large", payload)

        val envelope = File(dir, sha256Hex("large") + ".enc")
        assertEquals("large entries must use the bounded chunked format", 3, envelope.readBytes()[4].toInt())
        val reopened =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = nearLimit,
                availablePlaintextAllocationBytes = { Long.MAX_VALUE },
                plaintextAllocator = {
                    throw AssertionError("materialization must not allocate a whole plaintext result")
                },
            )
        assertNull("large entries must never allocate through getIfSmall()", reopened.getIfSmall("large"))
        reopened.materialize("large").use { lease ->
            assertNotNull(lease)
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(lease!!.file.toPath()),
            )
            assertTrue(payload.contentEquals(lease.file.readBytes()))
        }
    }

    /** Preserves compatibility for callers whose decoding API still requires a byte array. */
    @Test
    fun get_largeEntryStillSupportsByteOrientedCallers() {
        val payload = ByteArray(1024 * 1024 + 37) { 6 }
        largeCache().put("large", payload)
        val reopened = largeCache()

        assertTrue(payload.contentEquals(reopened.get("large")))
    }

    /** Rejects tampered chunked ciphertext and removes every partial plaintext artifact. */
    @Test
    fun materialize_rejectsTamperedLargeEntryAndDeletesPartialPlaintext() {
        val payload = ByteArray(1024 * 1024 + 37) { 7 }
        val cache = largeCache()
        cache.put("large", payload)
        val envelope = File(dir, sha256Hex("large") + ".enc")
        val bytes = envelope.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
        envelope.writeBytes(bytes)

        assertNull(cache.materialize("large"))
        assertFalse(envelope.exists())
        assertTrue(dir.listFiles()?.none { it.name.contains("lease") } ?: true)
    }

    /** Drops stale index accounting when the encrypted backing file disappeared. */
    @Test
    fun materialize_dropsStaleIndexWhenBackingFileIsMissing() {
        val cache = largeCache()
        cache.put("large", ByteArray(1024 * 1024 + 37) { 3 })
        File(dir, sha256Hex("large") + ".enc").delete()

        assertNull(cache.materialize("large"))
        assertFalse(cache.contains("large"))
        assertEquals(0L, cache.residentBytes())
    }

    /** Prevents plaintext completed before a concurrent clear from escaping its generation. */
    @Test
    fun materialize_generationFenceRejectsPlaintextCompletedAcrossClear() {
        val plaintextCompleted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache =
            largeCache(
                afterLeasePlaintextWritten = {
                    plaintextCompleted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                },
            )
        cache.put("large", ByteArray(1024 * 1024 + 37) { 4 })
        var lease: DiskByteCacheLease? = null
        val reader = Thread { lease = cache.materialize("large") }
        reader.start()
        assertTrue(plaintextCompleted.await(5, TimeUnit.SECONDS))
        cache.clear()
        release.countDown()
        reader.join(5_000)

        assertNull(lease)
        assertTrue(dir.listFiles()?.none { it.name.contains("lease") } ?: true)
    }

    /** Ensures cancellation removes partial plaintext while retaining valid ciphertext. */
    @Test
    fun materialize_cancellationDeletesPartialPlaintext() {
        val cache = largeCache()
        cache.put("large", ByteArray(1024 * 1024 + 37) { 5 })
        var checks = 0

        try {
            cache.materialize("large") {
                checks += 1
                if (checks >= 3) throw CancellationException("test cancellation")
            }
            throw AssertionError("expected cancellation")
        } catch (_: CancellationException) {
            // Expected.
        }

        assertTrue(dir.listFiles()?.none { it.name.contains("lease") } ?: true)
        assertTrue(cache.contains("large"))
    }

    /** Treats materialization allocation failure as a recoverable, non-destructive miss. */
    @Test
    fun materialize_allocationFailureIsRecoverableAndPreservesEncryptedEnvelope() {
        val payload = ByteArray(1024 * 1024 + 37) { 5 }
        val cache =
            largeCache(
                afterLeasePlaintextWritten = {
                    throw OutOfMemoryError("simulated allocation failure")
                },
            )
        cache.put("large", payload)
        val envelope = File(dir, sha256Hex("large") + ".enc")

        assertNull(cache.materialize("large"))

        assertTrue(envelope.isFile)
        assertTrue(cache.contains("large"))
        assertTrue(dir.listFiles()?.none { it.name.contains("lease") } ?: true)
    }

    /** Verifies sign-out clear deletes plaintext leases that were already handed out. */
    @Test
    fun clearDeletesAlreadyIssuedPlaintextLease() {
        val cache = largeCache()
        cache.put("large", ByteArray(1024 * 1024 + 37) { 8 })
        val lease = requireNotNull(cache.materialize("large"))
        assertTrue(lease.file.isFile)

        cache.clear()

        assertFalse(lease.file.exists())
        lease.close()
    }

    /** Verifies restart hydration sweeps an orphaned owner-private plaintext lease. */
    @Test
    fun hydrationSweepsOrphanedPlaintextLeaseAfterProcessRestart() {
        val cache = largeCache()
        cache.put("large", ByteArray(1024 * 1024 + 37) { 9 })
        val lease = requireNotNull(cache.materialize("large"))
        assertTrue(lease.file.isFile)

        largeCache().size()

        assertFalse(lease.file.exists())
        lease.close()
    }

    /** Confirms per-chunk authentication failure evicts the poisoned envelope. */
    @Test
    fun chunkAuthenticationFailure_isRejectedAndEvicted() {
        val payload = ByteArray(1024 * 1024 + 37) { 7 }
        val writer =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = 2L * 1024L * 1024L,
            )
        writer.put("large", payload)
        val envelope = File(dir, sha256Hex("large") + ".enc")
        val bytes = envelope.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
        envelope.writeBytes(bytes)
        val reopened =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = 2L * 1024L * 1024L,
                availablePlaintextAllocationBytes = { Long.MAX_VALUE },
            )

        assertNull(reopened.materialize("large"))
        assertFalse(envelope.exists())
    }

    /** Confirms legacy authentication completes before any plaintext lease is published. */
    @Test
    fun legacyAuthenticationFailure_isRejectedBeforePlaintextPublication() {
        val payload = ByteArray(512 * 1024) { 4 }
        DiskByteCache(
            dir,
            keyProvider = keyProvider,
            maxBytes = 2L * 1024L * 1024L,
            maxEntryBytes = 2L * 1024L * 1024L,
        ).put("legacy", payload)
        val envelope = File(dir, sha256Hex("legacy") + ".enc")
        val bytes = envelope.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
        envelope.writeBytes(bytes)
        val reopened = largeCache()

        assertNull(reopened.materialize("legacy"))
        assertFalse(envelope.exists())
        assertTrue(dir.listFiles()?.none { it.name.contains("lease") } ?: true)
    }

    /** Treats an oversized legacy envelope as a non-destructive cache miss. */
    @Test
    fun oversizedLegacyEnvelope_isRecoverableNonDestructiveMiss() {
        val payload = ByteArray(1024 * 1024 + 37) { 2 }
        val envelope = writeLegacyEnvelope("legacy-large", payload)
        val reopened = largeCache()

        assertNull(reopened.get("legacy-large"))
        assertTrue(envelope.isFile)
        assertNull(reopened.materialize("legacy-large"))
        assertTrue(envelope.isFile)
    }

    /** Applies the live heap budget to legacy reads without deleting valid ciphertext. */
    @Test
    fun legacyReadsHonorHeapBudgetWithoutEviction() {
        val payload = ByteArray(512 * 1024) { 5 }
        val envelope = writeLegacyEnvelope("legacy-budget", payload)
        val reopened =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 128L * 1024L * 1024L,
                maxEntryBytes = 64L * 1024L * 1024L,
                // Legacy ciphertext and plaintext coexist during authenticated decryption.
                availablePlaintextAllocationBytes = { payload.size.toLong() },
            )

        assertNull(reopened.get("legacy-budget"))
        assertTrue(envelope.isFile)
        assertNull(reopened.materialize("legacy-budget"))
        assertTrue(envelope.isFile)
    }

    /** Keeps small entries usable by reserving headroom proportionally on constrained heaps. */
    @Test
    fun proportionalReserve_preservesTinyEntriesUnderLowHeadroom() {
        val budget = plaintextAllocationBudget(256L * 1024L, 256L * 1024L * 1024L)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = 2L * 1024L * 1024L,
                availablePlaintextAllocationBytes = { budget },
            )
        val payload = ByteArray(64 * 1024) { 9 }

        cache.put("tiny-pending-share", payload)

        assertEquals(192L * 1024L, budget)
        assertArrayEquals(payload, cache.get("tiny-pending-share"))
    }

    /** Leaves a valid entry intact when current heap headroom cannot hold its plaintext. */
    @Test
    fun insufficientHeapHeadroom_isRecoverableMissWithoutEvictingValidEntry() {
        val payload = ByteArray(1024 * 1024 + 1) { 5 }
        DiskByteCache(
            dir,
            keyProvider = keyProvider,
            maxBytes = 2L * 1024L * 1024L,
            maxEntryBytes = 2L * 1024L * 1024L,
        ).put("large", payload)
        val constrained =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = 2L * 1024L * 1024L,
                availablePlaintextAllocationBytes = { payload.size.toLong() - 1L },
            )

        assertNull(constrained.get("large"))
        assertTrue(constrained.contains("large"))
        assertTrue(File(dir, sha256Hex("large") + ".enc").exists())
    }

    /** Converts an allocator OOM into a recoverable cache miss without envelope eviction. */
    @Test
    fun plaintextAllocationFailure_isRecoverableMiss() {
        val payload = ByteArray(1024 * 1024 + 1) { 9 }
        DiskByteCache(
            dir,
            keyProvider = keyProvider,
            maxBytes = 2L * 1024L * 1024L,
            maxEntryBytes = 2L * 1024L * 1024L,
        ).put("large", payload)
        val constrained =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 2L * 1024L * 1024L,
                maxEntryBytes = 2L * 1024L * 1024L,
                availablePlaintextAllocationBytes = { Long.MAX_VALUE },
                plaintextAllocator = { throw OutOfMemoryError("injected") },
            )

        assertNull(constrained.get("large"))
        assertTrue(constrained.contains("large"))
    }

    /** A write scheduled before a cache wipe is dropped, while one scheduled after the wipe persists. */
    @Test
    fun putHonoursOnlyTheGenerationCurrentAtClear() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        // A deferred write captured before sign-out wipes the cache must not re-persist.
        val scheduledToken = cache.capturePublicationToken()
        cache.clear()
        cache.put("k", ByteArray(40) { 7 }, scheduledToken)
        assertNull("a write from a wiped session must not re-persist", cache.get("k"))
        assertEquals(0L, cache.residentBytes())

        cache.put("k", ByteArray(40) { 7 }, cache.capturePublicationToken())
        assertNotNull("a write scheduled after the wipe is honoured", cache.get("k"))
        assertEquals(102L, cache.residentBytes())
    }

    @Test
    fun emptyPut_ignored() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(0))
        assertNull(cache.get("k"))
        assertEquals(0L, cache.residentBytes())
    }

    @Test
    fun replacingKey_updatesByteAccounting() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(40))
        cache.put("k", ByteArray(70))
        assertEquals(1, cache.size())
        assertEquals(132L, cache.residentBytes())
    }

    @Test
    fun get_refreshesFileLastModifiedForReadRecency() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("a", ByteArray(40))
        val file = dir.listFiles { f -> f.isFile }!!.single()
        file.setLastModified(1_000L)
        cache.get("a")
        // Post-restart rehydration orders by lastModified, so a read must
        // refresh it or read-hot entries get evicted first. See #228.
        assertTrue(file.lastModified() > 1_000L)
    }

    @Test
    fun pastCap_evictsLRU() {
        // 220-byte cap; three 40-byte payloads (102-byte envelopes) push over → oldest evicted.
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 220)
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.put("c", ByteArray(40)) // 306 → evict a
        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertTrue(cache.residentBytes() <= 220)
    }

    @Test
    fun successfulMutationsPublishCacheRevisionSignals() {
        val mutations = AtomicInteger(0)
        val cache =
            DiskByteCache(
                dir,
                keyProvider = keyProvider,
                maxBytes = 220,
                onMutation = { mutations.incrementAndGet() },
            )

        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.put("c", ByteArray(40)) // publishes the put and its LRU eviction
        cache.remove("b")
        cache.remove("missing")
        cache.put(
            "tagged",
            ByteArray(8),
            cache.capturePublicationToken(),
            ciphertextTag = "ciphertext-tag",
        )
        val mutationsBeforeTagRemoval = mutations.get()
        assertEquals(0, cache.removeByCiphertextTags(setOf("missing-tag")))
        assertEquals(mutationsBeforeTagRemoval, mutations.get())
        assertEquals(1, cache.removeByCiphertextTags(setOf("ciphertext-tag")))
        assertEquals(mutationsBeforeTagRemoval + 1, mutations.get())
        assertFalse(cache.contains("tagged"))
        cache.clear()

        assertEquals(7, mutations.get())
        assertFalse(cache.contains("a"))
        assertFalse(cache.contains("b"))
        assertFalse(cache.contains("c"))
    }

    @Test
    fun get_promotesToMRU_protectsFromEviction() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 220)
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.get("a") // bump a to MRU
        cache.put("c", ByteArray(40)) // 306 → evict b (now LRU)
        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))
    }

    @Test
    fun clear_deletesAllFiles() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("a", ByteArray(30))
        cache.put("b", ByteArray(30))
        cache.clear()
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
        assertNull(cache.get("a"))
        // Directory remains but empty (orphan-sweep happens in clear).
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    /** An undeletable indexed entry does not hide the failure or block deletion of its siblings. */
    @Test
    fun clearReportsAFileWhichRemainsAndContinues() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("a", ByteArray(30))
        val blocked = dir.listFiles().orEmpty().single { it.name.endsWith(".enc") }
        cache.put("b", ByteArray(30))
        assertTrue(blocked.delete())
        assertTrue(blocked.mkdir())
        File(blocked, "child").writeText("nonempty")
        val failures = mutableListOf<Throwable>()

        cache.clear { failures += it }

        assertEquals(1, failures.size)
        assertEquals(listOf(blocked), dir.listFiles().orEmpty().toList())
    }

    @Test
    fun clearBeforeHydrationSweepsOwnedFilesWithoutIndexScan() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("a", ByteArray(30))
        val fresh = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        fresh.clear()

        assertEquals(0, fresh.size())
        assertEquals(0L, fresh.residentBytes())
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun reinit_rehydratesIndexFromDisk() {
        // The whole point of L2: process restart rehydrates the cache.
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).run {
            put("a", ByteArray(40) { 1 })
            put("b", ByteArray(50) { 2 })
        }
        // Simulate process restart by constructing a new instance.
        val rehydrated = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertEquals(2, rehydrated.size())
        assertEquals(214L, rehydrated.residentBytes())
        val a = rehydrated.get("a")
        assertNotNull(a)
        assertTrue(a!!.all { it == 1.toByte() })
        val b = rehydrated.get("b")
        assertNotNull(b)
        assertTrue(b!!.all { it == 2.toByte() })
    }

    @Test
    fun rehydration_isDeferredUntilFirstAccess() {
        // #100: the constructor must not do directory I/O (it ran on the main
        // thread at app launch). Proof: build the cache over an empty dir, then
        // have a *separate* instance write an entry to the same dir. If the
        // first instance only rehydrates on first access it scans the dir now
        // and sees the entry; eager constructor rehydration would have missed
        // it (the dir was empty at construction time).
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("late", ByteArray(40) { 9 })

        val out = cache.get("late")
        assertNotNull(out)
        assertTrue(out!!.all { it == 9.toByte() })
    }

    @Test
    fun contains_beforeHydration_reportsMissWithoutStattingDisk() {
        // #983: contains() is reached from composition, so the un-hydrated
        // branch must not stat the backing file — it reports a plain miss and
        // leaves hydration to the first real get/put on Dispatchers.IO. Proof:
        // an entry persisted by a previous "session" is invisible to a fresh
        // instance's contains() until something hydrates the index.
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("persisted", ByteArray(40) { 7 })

        val cold = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertFalse(cold.contains("persisted"))

        // First real read hydrates; the probe now sees the on-disk entry.
        assertNotNull(cold.get("persisted"))
        assertTrue(cold.contains("persisted"))
    }

    @Test
    fun contains_afterHydration_reflectsIndexWithoutSeedingIt() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("present", ByteArray(40) { 1 })

        assertTrue(cache.contains("present"))
        assertFalse(cache.contains("absent"))
        // Strictly a peek: probing an absent key must not create an entry.
        assertEquals(1, cache.size())
    }

    @Test
    fun reinit_evictsToFitReducedCap() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).run {
            put("a", ByteArray(40))
            put("b", ByteArray(40))
            put("c", ByteArray(40))
        }
        // Restart with tighter cap — should trim down on init.
        val tighter = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 50)
        assertTrue(tighter.residentBytes() <= 50)
        assertTrue(tighter.size() <= 1)
    }

    @Test
    fun missingFileOnDisk_evictsIndexEntryReturnsNull() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(40))
        // Tamper: delete the file out from under the cache.
        dir.listFiles()?.forEach { it.delete() }
        assertNull(cache.get("k"))
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
    }

    @Test
    fun get_transientReadError_keepsIndexedEntrySubjectToByteCap() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 220)
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        val unreadable = File(dir, sha256Hex("a") + ".enc")
        assertTrue(unreadable.setReadable(false, false))

        assertNull("transient read failure is a miss", cache.get("a"))
        assertTrue("backing path must still exist", unreadable.isFile)
        assertTrue(cache.contains("a"))
        assertEquals(2, cache.size())
        assertEquals(204L, cache.residentBytes())

        cache.put("c", ByteArray(40))
        assertTrue(cache.residentBytes() <= 220)
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))

        unreadable.setReadable(true, false)
    }

    @Test
    fun clear_skipsForeignFilesInDir() {
        // Defensive: if a future co-tenant ever drops files in cacheDir,
        // clear() must not wipe them. Only our own `.enc` / `.tmp` files.
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("a", ByteArray(30))
        val foreign = File(dir, "not-mine.txt").also { it.writeText("hello") }
        cache.clear()
        // Our entry is gone…
        assertNull(cache.get("a"))
        assertEquals(0, cache.size())
        // …but the foreign file survives.
        assertTrue("foreign file should survive", foreign.exists())
        assertEquals("hello", foreign.readText())
    }

    @Test
    fun put_writesAtomically_noPartialFile() {
        // Sanity check that the .tmp → rename dance leaves no `.tmp` files
        // behind on successful writes.
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(40))
        val tmpFiles = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("no .tmp file should linger after successful put", tmpFiles.isEmpty())
    }

    @Test
    fun tempFileNamesUseAProcessCounterForSameKeyWrites() {
        val names =
            (0 until 256).map {
                uniqueDiskCacheTempFile(dir, "same-hash", "bin", ".tmp").name
            }

        assertEquals(names.size, names.toSet().size)
        assertTrue(names.all { it.startsWith("same-hash-bin-") && it.endsWith(".tmp") })
    }

    @Test
    fun removeByCiphertextTags_evictsTaggedEntriesOnly() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("acct|grp|msg-1|0", ByteArray(30), cache.capturePublicationToken(), "hash-a")
        cache.put("acct|grp|msg-2|0", ByteArray(30), cache.capturePublicationToken(), "hash-b")
        cache.put("acct|grp|msg-3|0", ByteArray(30)) // untagged
        val removed = cache.removeByCiphertextTags(setOf("hash-a"))
        assertEquals(1, removed)
        assertNull(cache.get("acct|grp|msg-1|0"))
        assertNotNull(cache.get("acct|grp|msg-2|0"))
        assertNotNull(cache.get("acct|grp|msg-3|0"))
        assertEquals(190L, cache.residentBytes())
    }

    @Test
    fun removeByCiphertextTags_worksAfterRehydrate_forUnloadedMedia() {
        // The #334 crux: media cached in a prior session must still be evictable
        // by ciphertext hash after a process restart, when nothing in memory maps
        // the hash to its cache key. Proven by tagging, dropping the instance, and
        // evicting purely by hash from a fresh instance over the same dir.
        // generation 0 is the initial generation of a fresh instance.
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            .put("acct|grp|old-msg|0", ByteArray(40) { 5 }, DiskByteCachePublicationToken(0, 0), "expired-hash")
        val rehydrated = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNotNull("entry should survive the restart", rehydrated.get("acct|grp|old-msg|0"))
        val removed = rehydrated.removeByCiphertextTags(setOf("expired-hash"))
        assertEquals("the persisted tag must drive eviction across sessions", 1, removed)
        assertNull(rehydrated.get("acct|grp|old-msg|0"))
        assertEquals(0L, rehydrated.residentBytes())
        // The sidecar must be gone too, not orphaned.
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".tag") } ?: true)
    }

    @Test
    fun blankLegacyTagCannotDowngradeAuthenticatedEnvelopeMetadata() {
        val key = "acct|grp|expired-msg|0"
        val writer = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        writer.put(key, ByteArray(40) { 7 }, writer.capturePublicationToken(), "expired-hash")
        File(dir, sha256Hex(key) + ".tag").writeText("")

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertEquals(1, reopened.removeByCiphertextTags(setOf("expired-hash")))
        assertNull(reopened.get(key))
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".tag") } ?: true)
    }

    @Test
    fun taggedPut_failsClosed_whenCommitCannotComplete() {
        // The ciphertext tag authorizes hash-based expiry deletion, so a tagged
        // write must fail closed: if the envelope cannot be published, no
        // encrypted cache entry may survive without its expiry metadata.
        var failCommit = false
        val key = "acct|grp|msg|0"
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    if (failCommit && source.name.contains("-enc-") && target.name.endsWith(".enc")) {
                        false
                    } else {
                        source.renameTo(target)
                    }
                },
            )
        failCommit = true
        cache.put(key, ByteArray(40) { 1 }, cache.capturePublicationToken(), "the-hash")
        assertNull("a tagged write whose commit failed must not be readable", cache.get(key))
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
        assertTrue(
            "no encrypted cache entry may linger when its required envelope could not be published",
            dir.listFiles()?.none { it.isFile && it.name.endsWith(".enc") } ?: true,
        )
    }

    @Test
    fun removeByCiphertextTags_emptySet_isNoOp() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(30), cache.capturePublicationToken(), "h")
        assertEquals(0, cache.removeByCiphertextTags(emptySet()))
        assertNotNull(cache.get("k"))
    }

    /** Guards that distinct privacy-sensitive cache keys hash to distinct disk entries. */
    @Test
    fun differentKeys_collideToDifferentFiles() {
        // Defense against hash collision oversight — two keys must map to
        // two distinct files. (sha256 makes real collisions improbable; this
        // pins that we're hashing the key, not the file content.)
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("alice|group|msg-1", ByteArray(20))
        cache.put("bob|group|msg-1", ByteArray(30))
        assertEquals(2, cache.size())
        assertEquals(174L, cache.residentBytes())
    }

    /** Writes a valid legacy envelope to exercise backward-compatible read safeguards. */
    private fun writeLegacyEnvelope(
        key: String,
        plaintext: ByteArray,
    ): File {
        val cache = largeCache()
        val fileName = sha256Hex(key) + ".enc"
        val header =
            DiskByteCache::class.java
                .getDeclaredMethod("envelopeHeaderBytes", String::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(cache, null, 1) as ByteArray
        val metadataAad =
            DiskByteCache::class.java
                .getDeclaredMethod("buildMetadataAad", String::class.java, ByteArray::class.java)
                .apply { isAccessible = true }
                .invoke(cache, fileName, header) as ByteArray
        val metadataCipher = Cipher.getInstance("AES/GCM/NoPadding")
        metadataCipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreate())
        metadataCipher.updateAAD(metadataAad)
        val metadataTag = metadataCipher.doFinal()
        val payloadAad =
            DiskByteCache::class.java
                .getDeclaredMethod(
                    "buildPayloadAad",
                    String::class.java,
                    ByteArray::class.java,
                    ByteArray::class.java,
                    ByteArray::class.java,
                ).apply { isAccessible = true }
                .invoke(cache, fileName, header, metadataCipher.iv, metadataTag) as ByteArray
        val payloadCipher = Cipher.getInstance("AES/GCM/NoPadding")
        payloadCipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreate())
        payloadCipher.updateAAD(payloadAad)
        val envelope = File(dir, fileName)
        FileOutputStream(envelope).use { output ->
            output.write(header)
            output.write(metadataCipher.iv)
            output.write(metadataTag)
            output.write(payloadCipher.iv)
            output.write(payloadCipher.doFinal(plaintext))
        }
        return envelope
    }
}
