package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Cross-thread interleavings, crash windows and restart recovery for [DiskByteCache]. */
internal class DiskByteCacheInterleavingTest : DiskByteCacheTestBase() {
    @Test
    fun tamperedEnvelopeTag_rejectedDuringHydration_beforeExpirySweepTrustsIt() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            .put("k", ByteArray(40) { 1 }, DiskByteCachePublicationToken(0, 0), "real-tag")
        val enc = File(dir, sha256Hex("k") + ".enc")
        val bytes = enc.readBytes()
        val tagLen = bytes[5].toInt() and 0xFF
        require(tagLen > 0) { "test requires a tagged envelope" }
        bytes[6] = (bytes[6].toInt() xor 0xFF).toByte()
        enc.writeBytes(bytes)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)

        assertEquals(0, reopened.size())
        assertFalse("tampered envelopes must be deleted during hydration", enc.exists())
        assertEquals(0, reopened.removeByCiphertextTags(setOf("real-tag")))
    }

    @Test
    fun put_pausedAfterTempCreation_thenClearAndCrash_leavesNoOldSessionFile() {
        class SimulatedCrash : RuntimeException("simulated process death")

        val tempCreated = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        var crashObserved = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                afterTempFileCreated = {
                    tempCreated.countDown()
                    releaseWrite.await(5, TimeUnit.SECONDS)
                },
                afterEncryptedWrite = { throw SimulatedCrash() },
            )
        val payload = ByteArray(40) { 9 }
        val scheduledToken = cache.capturePublicationToken()
        val putThread =
            Thread {
                try {
                    cache.put("k", payload, scheduledToken)
                } catch (_: SimulatedCrash) {
                    crashObserved = true
                }
            }
        putThread.start()
        assertTrue("put must open its temp file under the cache monitor", tempCreated.await(5, TimeUnit.SECONDS))
        cache.clear()
        releaseWrite.countDown()
        putThread.join(5_000)

        assertTrue("test must interrupt the writer before its final generation cleanup", crashObserved)
        assertTrue(
            "clear must leave no old-session temp path even if the process dies before final put cleanup",
            dir.listFiles()?.none { it.isFile && it.name.endsWith(".tmp") } ?: true,
        )
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull("a cleared-session put must not survive restart", reopened.get("k"))
        assertTrue(
            "clear must not leave decryptable old-session cache artifacts behind",
            dir.listFiles()?.none { it.isFile && (it.name.endsWith(".enc") || it.name.endsWith(".tmp")) } ?: true,
        )
    }

    @Test
    fun inFlightPut_rejectedWhenExpirySweepDuringWrite() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            .put("k", ByteArray(40) { 1 }, DiskByteCachePublicationToken(0, 0), "old-tag")
        val writeFinished = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                afterEncryptedWrite = {
                    writeFinished.countDown()
                    releaseCommit.await(5, TimeUnit.SECONDS)
                },
            )
        val putThread =
            Thread {
                cache.put("k", ByteArray(40) { 2 }, cache.capturePublicationToken(), "new-tag")
            }
        putThread.start()
        assertTrue("replacement write must finish before commit", writeFinished.await(5, TimeUnit.SECONDS))
        assertEquals(1, cache.removeByCiphertextTags(setOf("old-tag")))
        releaseCommit.countDown()
        putThread.join(5_000)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull("an in-flight replacement must not publish after an expiry sweep", reopened.get("k"))
        assertEquals(0, reopened.removeByCiphertextTags(setOf("new-tag")))
    }

    @Test
    fun expirySweep_afterPutEntryBeforeContext_invalidatesWriter() {
        val epochCaptured = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                afterPutEpochCaptured = {
                    epochCaptured.countDown()
                    releasePut.await(5, TimeUnit.SECONDS)
                },
            )
        cache.prepare()
        val putThread =
            Thread {
                cache.put("k", ByteArray(40) { 2 }, cache.capturePublicationToken(), "expired-tag")
            }

        putThread.start()
        assertTrue("put must capture its sweep epoch at entry", epochCaptured.await(5, TimeUnit.SECONDS))
        assertEquals(0, cache.removeByCiphertextTags(setOf("expired-tag")))
        releasePut.countDown()
        putThread.join(5_000)

        assertNull("a sweep must invalidate a put already in flight at entry", cache.get("k"))
        assertFalse(dir.listFiles()?.any { it.isFile && it.name.endsWith(".enc") } ?: false)
    }

    @Test
    fun put_rejectedWhenExpirySweepRunsDuringSimulatedFetch() {
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(40) { 1 }, cache.capturePublicationToken(), "sweep-tag")
        val tokenBeforeFetch = cache.capturePublicationToken()
        val fetchPaused = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val putThread =
            Thread {
                fetchPaused.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                cache.put("k", ByteArray(40) { 2 }, tokenBeforeFetch, "sweep-tag")
            }
        putThread.start()
        assertTrue("simulated fetch must start before the sweep", fetchPaused.await(5, TimeUnit.SECONDS))
        assertEquals(1, cache.removeByCiphertextTags(setOf("sweep-tag")))
        releaseFetch.countDown()
        putThread.join(5_000)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull("a deferred put must not publish after an expiry sweep during fetch", reopened.get("k"))
        assertEquals(0, reopened.removeByCiphertextTags(setOf("sweep-tag")))
    }

    @Test
    fun staleHydration_doesNotDeleteCurrentGenerationEnvelopeAfterClear() {
        File(dir, sha256Hex("k") + ".enc").writeBytes(ByteArray(64).also { bytes -> bytes[0] = 1 })
        val destructiveDeletePaused = CountDownLatch(1)
        val releaseDestructiveDelete = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                beforeHydrationDestructiveDelete = {
                    destructiveDeletePaused.countDown()
                    releaseDestructiveDelete.await(5, TimeUnit.SECONDS)
                },
            )
        val hydrationThread =
            Thread {
                cache.size()
            }
        hydrationThread.start()
        assertTrue(
            "hydration must reach destructive envelope cleanup",
            destructiveDeletePaused.await(5, TimeUnit.SECONDS),
        )
        cache.clear()
        val payload = ByteArray(40) { 9 }
        cache.put("k", payload, cache.capturePublicationToken())
        releaseDestructiveDelete.countDown()
        hydrationThread.join(5_000)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(
            "current-generation put must survive stale hydration cleanup",
            reopened.get("k")!!.contentEquals(payload),
        )
    }

    @Test
    fun staleHydration_doesNotDeleteCurrentGenerationTempAfterClear() {
        val orphanSweepPaused = CountDownLatch(1)
        val releaseOrphanSweep = CountDownLatch(1)
        val orphanSweepComplete = CountDownLatch(1)
        val encryptedWriteFinished = CountDownLatch(1)
        val releasePutCommit = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                beforeOrphanTmpSweep = {
                    orphanSweepPaused.countDown()
                    releaseOrphanSweep.await(5, TimeUnit.SECONDS)
                },
                afterOrphanTmpSweep = { orphanSweepComplete.countDown() },
                afterEncryptedWrite = {
                    encryptedWriteFinished.countDown()
                    releasePutCommit.await(5, TimeUnit.SECONDS)
                },
            )
        val hydrationThread =
            Thread {
                cache.put("seed", ByteArray(40) { 1 })
            }
        hydrationThread.start()
        assertTrue("hydration must reach orphan tmp sweep", orphanSweepPaused.await(5, TimeUnit.SECONDS))
        cache.clear()
        val payload = ByteArray(40) { 9 }
        val putThread =
            Thread {
                cache.put("k", payload, cache.capturePublicationToken())
            }
        putThread.start()
        assertTrue(
            "current-generation put must finish encrypting its temp",
            encryptedWriteFinished.await(5, TimeUnit.SECONDS),
        )
        releaseOrphanSweep.countDown()
        assertTrue(
            "stale hydration must finish its tmp sweep before put commits",
            orphanSweepComplete.await(5, TimeUnit.SECONDS),
        )
        releasePutCommit.countDown()
        hydrationThread.join(5_000)
        putThread.join(5_000)

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(
            "current-generation put must survive stale hydration cleanup",
            reopened.get("k")!!.contentEquals(payload),
        )
    }

    @Test
    fun hydration_preservesEntryOnTransientEnvelopeReadFailure() {
        val payload = ByteArray(40) { 3 }
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("k", payload)
        val enc = File(dir, sha256Hex("k") + ".enc")
        val remainingFailures = AtomicInteger(1)
        val flakyProvider =
            DiskByteCacheKeyProvider {
                if (remainingFailures.getAndDecrement() > 0) {
                    throw ProviderException("transient keystore fault")
                }
                keyProvider.getOrCreate()
            }
        val flaky = DiskByteCache(dir, keyProvider = flakyProvider, maxBytes = 1024)
        assertEquals("transient read failure must not index the entry", 0, flaky.size())
        assertTrue("transient read failure must not delete a valid envelope", enc.isFile)

        val recovered = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(recovered.get("k")!!.contentEquals(payload))
    }

    @Test
    fun expirySweep_failClosedDeletesUnresolvedEnvelopeBeforeProviderRecovers() {
        val key = "acct|grp|expired-msg|0"
        val payload = ByteArray(40) { 5 }
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
            .put(key, payload, DiskByteCachePublicationToken(0, 0), "expired-hash")
        val enc = File(dir, sha256Hex(key) + ".enc")
        val remainingFailures = AtomicInteger(1)
        val flakyProvider =
            DiskByteCacheKeyProvider {
                if (remainingFailures.getAndDecrement() > 0) {
                    throw ProviderException("transient keystore fault")
                }
                keyProvider.getOrCreate()
            }
        val flaky = DiskByteCache(dir, keyProvider = flakyProvider, maxBytes = 1024)
        assertEquals("transient hydration must not index the entry", 0, flaky.size())
        assertTrue("transient hydration must preserve the valid envelope", enc.isFile)

        assertTrue(
            "any non-empty expiry sweep must fail closed and delete unresolved envelopes",
            flaky.removeByCiphertextTags(setOf("different-hash")) >= 1,
        )
        assertFalse("unresolved envelope must be deleted during the sweep", enc.exists())

        val recovered = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull("expired attachment must not reappear after provider recovery", recovered.get(key))
        assertEquals(0, recovered.size())
    }

    @Test
    fun inFlightReplacement_rejectedWhenExactKeyRemoveDuringUnresolvedWrite() {
        val key = "k"
        val original = ByteArray(40) { 6 }
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put(key, original)
        val enc = File(dir, sha256Hex(key) + ".enc")
        val remainingFailures = AtomicInteger(1)
        val flakyProvider =
            DiskByteCacheKeyProvider {
                if (remainingFailures.getAndDecrement() > 0) {
                    throw ProviderException("transient keystore fault")
                }
                keyProvider.getOrCreate()
            }
        val writeFinished = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = flakyProvider,
                maxBytes = 1024,
                afterEncryptedWrite = {
                    writeFinished.countDown()
                    releaseCommit.await(5, TimeUnit.SECONDS)
                },
            )
        assertEquals("transient hydration must leave the envelope unresolved", 0, cache.size())
        assertTrue(enc.isFile)

        val replacement = ByteArray(40) { 9 }
        val putThread =
            Thread {
                cache.put(key, replacement, cache.capturePublicationToken())
            }
        putThread.start()
        assertTrue("replacement write must finish before commit", writeFinished.await(5, TimeUnit.SECONDS))
        cache.remove(key)
        releaseCommit.countDown()
        putThread.join(5_000)

        assertNull("an in-flight replacement must not publish after exact-key remove", cache.get(key))
        assertFalse("exact-key remove must delete the unresolved envelope", enc.exists())
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull("removed unresolved envelope must not reappear after restart", reopened.get(key))
        assertEquals(0, reopened.size())
    }

    @Test
    fun remove_deletesUnresolvedEnvelopeAtExactHashedPath() {
        val payload = ByteArray(40) { 6 }
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("k", payload)
        val enc = File(dir, sha256Hex("k") + ".enc")
        val remainingFailures = AtomicInteger(1)
        val flakyProvider =
            DiskByteCacheKeyProvider {
                if (remainingFailures.getAndDecrement() > 0) {
                    throw ProviderException("transient keystore fault")
                }
                keyProvider.getOrCreate()
            }
        val flaky = DiskByteCache(dir, keyProvider = flakyProvider, maxBytes = 1024)
        assertEquals(0, flaky.size())
        assertTrue(enc.isFile)

        flaky.remove("k")

        assertFalse("exact-key remove must delete an unresolved envelope", enc.exists())
        val recovered = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertNull(recovered.get("k"))
        assertEquals(0, recovered.size())
    }

    @Test
    fun concurrentSameKeyPuts_publishReadableEnvelopeAfterRestart() {
        val tempFilesCreated = CountDownLatch(2)
        val releaseEncryption = CountDownLatch(1)
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 10_000,
                afterTempFileCreated = {
                    tempFilesCreated.countDown()
                    releaseEncryption.await(5, TimeUnit.SECONDS)
                },
            )
        val payloadA = ByteArray(40) { 1 }
        val payloadB = ByteArray(40) { 2 }
        val done = CountDownLatch(2)
        Thread {
            cache.put("k", payloadA)
            done.countDown()
        }.start()
        Thread {
            cache.put("k", payloadB)
            done.countDown()
        }.start()
        assertTrue(
            "both puts must create distinct temp files before either encrypts",
            tempFilesCreated.await(5, TimeUnit.SECONDS),
        )
        releaseEncryption.countDown()
        assertTrue("both concurrent puts must finish", done.await(5, TimeUnit.SECONDS))

        val finalBytes = cache.get("k")
        assertNotNull(finalBytes)
        assertTrue(
            "concurrent same-key puts must leave one complete payload",
            finalBytes!!.contentEquals(payloadA) || finalBytes.contentEquals(payloadB),
        )
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 10_000)
        val afterRestart = reopened.get("k")
        assertNotNull(afterRestart)
        assertTrue(
            "the winning concurrent put must survive restart",
            afterRestart!!.contentEquals(payloadA) || afterRestart.contentEquals(payloadB),
        )
    }

    @Test
    fun expiryDelete_cannotUnlinkConcurrentSameKeyReput() {
        val staleDeleteStarted = CountDownLatch(1)
        val reputPublished = CountDownLatch(1)
        var observeReput = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                syncCacheDirectory = { directory ->
                    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
                    if (observeReput) reputPublished.countDown()
                },
                beforeStaleFilesDeleted = {
                    staleDeleteStarted.countDown()
                    reputPublished.await(5, TimeUnit.SECONDS)
                },
            )
        cache.put("k", ByteArray(40) { 1 }, cache.capturePublicationToken(), "old-tag")
        observeReput = true

        val removeThread = Thread { cache.removeByCiphertextTags(setOf("old-tag")) }
        removeThread.start()
        assertTrue("expiry delete must reach its deferred unlink", staleDeleteStarted.await(5, TimeUnit.SECONDS))

        val updated = ByteArray(40) { 2 }
        val putThread = Thread { cache.put("k", updated, cache.capturePublicationToken(), "new-tag") }
        putThread.start()
        assertTrue(
            "the concurrent re-put must publish before stale delete unlinks it",
            reputPublished.await(5, TimeUnit.SECONDS),
        )
        removeThread.join(5_000)
        putThread.join(5_000)

        assertTrue("the concurrent re-put must remain readable", cache.get("k")!!.contentEquals(updated))
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue("the concurrent re-put must survive restart", reopened.get("k")!!.contentEquals(updated))
    }
}
