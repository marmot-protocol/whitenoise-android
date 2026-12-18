package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Directory sync, interrupted replacement and cold-readiness recovery across restarts for [DiskByteCache]. */
internal class DiskByteCacheRestartRecoveryTest : DiskByteCacheTestBase() {
    @Test
    fun put_syncsParentDirectoryAfterRename_beforeIndexReflectsCommit() {
        val syncOrder = mutableListOf<String>()
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    syncOrder += "rename"
                    source.renameTo(target)
                },
                syncCacheDirectory = { directory ->
                    syncOrder += "sync"
                    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
                },
            )

        cache.put("k", ByteArray(40))

        assertEquals(listOf("rename", "sync"), syncOrder)
        assertNotNull(cache.get("k"))
    }

    @Test
    fun put_directorySyncFailure_keepsCompleteEnvelopeRecoverable() {
        val payload = ByteArray(40) { 1 }
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                syncCacheDirectory = { throw IOException("sync failed") },
            )

        cache.put("k", payload)

        assertTrue(
            "a completed atomic rename must not be undone after sync failure",
            cache.get("k")!!.contentEquals(payload),
        )
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue("the complete envelope remains recoverable", reopened.get("k")!!.contentEquals(payload))
    }

    @Test
    fun replacingKey_keepsTheNewBytesReadableAndOnDisk() {
        // Regression: the replace path scheduled the previous entry's file for
        // deletion after the monitor, but same-key entries share the destination
        // path, so the deferred delete removed the freshly-renamed bytes.
        val cache = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        cache.put("k", ByteArray(40) { 1 })
        val updated = ByteArray(70) { 2 }
        cache.put("k", updated)

        val out = cache.get("k")
        assertNotNull("replaced value must still be readable", out)
        assertTrue(out!!.contentEquals(updated))
        assertTrue(
            "a `.enc` must remain on disk after replace",
            dir.listFiles()?.any { it.name.endsWith(".enc") } ?: false,
        )

        // Survives a restart: a fresh cache over the same dir rehydrates it.
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val afterRestart = reopened.get("k")
        assertNotNull("replaced value must survive restart", afterRestart)
        assertTrue(afterRestart!!.contentEquals(updated))
    }

    @Test
    fun interruptedTaggedReplacement_neverPairsOldBytesWithNewTagAfterRestart() {
        // Regression for the old two-file layout: an interrupted replace could leave
        // the previous envelope paired with a freshly published `.tag` sidecar.
        // Expiry metadata must come only from the envelope, never a legacy sidecar.
        val original = ByteArray(40) { 1 }
        val writer = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        writer.put("k", original, writer.capturePublicationToken(), ciphertextTag = "old-ciphertext")
        File(dir, sha256Hex("k") + ".tag").writeText("new-ciphertext")

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        val bytes = reopened.get("k")
        assertNotNull(bytes)
        assertTrue(bytes!!.contentEquals(original))

        val oldTagEvicts =
            DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
                .let { it.removeByCiphertextTags(setOf("old-ciphertext")) == 1 }
        val newTagEvicts =
            DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
                .let { it.removeByCiphertextTags(setOf("new-ciphertext")) == 1 }
        assertTrue(oldTagEvicts)
        assertFalse(newTagEvicts)
    }

    @Test
    fun interruptedTaggedReplacement_beforeDataRename_keepsOldEnvelopeAfterRestart() {
        class SimulatedCrash : RuntimeException("simulated process death")

        var crashBeforeDataRename = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    if (
                        crashBeforeDataRename &&
                        source.name.contains("-enc-") &&
                        target.name.endsWith(".enc")
                    ) {
                        throw SimulatedCrash()
                    }
                    source.renameTo(target)
                },
            )
        val original = ByteArray(40) { 1 }
        cache.put("k", original, cache.capturePublicationToken(), ciphertextTag = "old-ciphertext")

        crashBeforeDataRename = true
        try {
            cache.put("k", ByteArray(40) { 2 }, cache.capturePublicationToken(), ciphertextTag = "new-ciphertext")
            error("expected simulated crash before data publication")
        } catch (_: SimulatedCrash) {
            // Abrupt termination before the sole data rename lands.
        }

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(reopened.get("k")!!.contentEquals(original))
        assertEquals(1, reopened.removeByCiphertextTags(setOf("old-ciphertext")))
        assertNull(reopened.get("k"))
    }

    @Test
    fun interruptedTaggedReplacement_afterDataRename_publishesNewEnvelopeAfterRestart() {
        class SimulatedCrash : RuntimeException("simulated process death")

        var crashAfterDataRename = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    val renamed = source.renameTo(target)
                    val crashNow = crashAfterDataRename && renamed
                    if (crashNow && source.name.contains("-enc-") && target.name.endsWith(".enc")) {
                        throw SimulatedCrash()
                    }
                    renamed
                },
            )
        cache.put("k", ByteArray(40) { 1 }, cache.capturePublicationToken(), ciphertextTag = "old-ciphertext")
        val updated = ByteArray(40) { 2 }

        crashAfterDataRename = true
        try {
            cache.put("k", updated, cache.capturePublicationToken(), ciphertextTag = "new-ciphertext")
            error("expected simulated crash after data publication")
        } catch (_: SimulatedCrash) {
            // Index may be inconsistent in-memory; restart is the proof.
        }

        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(reopened.get("k")!!.contentEquals(updated))
        assertEquals(1, reopened.removeByCiphertextTags(setOf("new-ciphertext")))
        assertNull(reopened.get("k"))
    }

    @Test
    fun failedReplacementKeepsOldBytesAndRestoresTheirTagAcrossRestart() {
        var failDataCommit = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    if (failDataCommit && source.name.contains("-enc-") && target.name.endsWith(".enc")) {
                        false
                    } else {
                        source.renameTo(target)
                    }
                },
            )
        val original = ByteArray(40) { 1 }
        cache.put("k", original, cache.capturePublicationToken(), ciphertextTag = "old-ciphertext")

        failDataCommit = true
        cache.put("k", ByteArray(40) { 2 }, cache.capturePublicationToken(), ciphertextTag = "new-ciphertext")

        assertTrue(cache.get("k")!!.contentEquals(original))
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue(reopened.get("k")!!.contentEquals(original))
        assertEquals(0, reopened.removeByCiphertextTags(setOf("new-ciphertext")))
        assertEquals(1, reopened.removeByCiphertextTags(setOf("old-ciphertext")))
        assertNull(reopened.get("k"))
    }

    @Test
    fun failedUntaggedReplacementKeepsTaggedExistingEntryAndTag() {
        // Regression: an untagged same-key replacement whose `.enc` rename fails
        // never touches the tag file, so the still-valid tagged existing entry
        // must survive — the fail-closed cleanup only applies to puts that
        // attempted a tag rename (tagTmp != null).
        var failDataCommit = false
        val cache =
            DiskByteCache(
                cacheDir = dir,
                keyProvider = keyProvider,
                maxBytes = 1024,
                renameFile = { source, target ->
                    if (failDataCommit && source.name.contains("-enc-") && target.name.endsWith(".enc")) {
                        false
                    } else {
                        source.renameTo(target)
                    }
                },
            )
        val original = ByteArray(40) { 1 }
        cache.put("k", original, cache.capturePublicationToken(), ciphertextTag = "old-ciphertext")

        failDataCommit = true
        cache.put("k", ByteArray(40) { 2 }, cache.capturePublicationToken(), ciphertextTag = null)

        assertTrue("old bytes must survive a failed untagged replacement", cache.get("k")!!.contentEquals(original))
        val reopened = DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024)
        assertTrue("old bytes must survive restart", reopened.get("k")!!.contentEquals(original))
        // The old tag must still authorize eviction — proof the sidecar was untouched.
        assertEquals(1, reopened.removeByCiphertextTags(setOf("old-ciphertext")))
        assertNull(reopened.get("k"))
    }

    @Test
    fun coldReadinessHandoffPublishesOnlyAfterAuthenticatedBytesAreReadable() {
        val payload = ByteArray(40) { 8 }
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("persisted", payload)
        val hydrationEntered = CountDownLatch(1)
        val releaseHydration = CountDownLatch(1)
        val cold =
            DiskByteCache(
                BlockingListFilesDir(dir, hydrationEntered, releaseHydration),
                keyProvider = keyProvider,
                maxBytes = 1024,
            )
        val readFinished = CountDownLatch(1)
        var authenticated: ByteArray? = null
        val reader =
            Thread {
                try {
                    authenticated = cold.get("persisted")
                } finally {
                    readFinished.countDown()
                }
            }

        val peek = FutureTask { cold.contains("persisted") }
        val probe = Thread(peek)
        reader.start()
        try {
            assertTrue(hydrationEntered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "readiness must not publish while cold hydration is blocked",
                readFinished.count == 0L,
            )
            probe.start()
            assertFalse("the main-safe peek remains a miss before handoff", peek.get(10, TimeUnit.SECONDS))
        } finally {
            releaseHydration.countDown()
            reader.join(5_000)
            probe.join(5_000)
        }

        assertTrue(readFinished.await(5, TimeUnit.SECONDS))
        assertTrue(authenticated!!.contentEquals(payload))
        assertTrue("the index is ready after the authenticated handoff", cold.contains("persisted"))
    }

    @Test
    fun put_coldHydrationDoesNotBlockContainsMonitor() {
        DiskByteCache(dir, keyProvider = keyProvider, maxBytes = 1024).put("persisted", ByteArray(40) { 3 })

        val hydrationEntered = CountDownLatch(1)
        val releaseHydration = CountDownLatch(1)
        val blockingDir = BlockingListFilesDir(dir, hydrationEntered, releaseHydration)
        val cache = DiskByteCache(blockingDir, keyProvider = keyProvider, maxBytes = 1024)
        val putFinished = CountDownLatch(1)
        val putThread =
            Thread {
                try {
                    cache.put("new", ByteArray(40) { 4 }, cache.capturePublicationToken())
                } finally {
                    putFinished.countDown()
                }
            }
        val peek = FutureTask { cache.contains("persisted") }
        val probe = Thread(peek)
        putThread.start()
        try {
            assertTrue(
                "put should enter cold hydration",
                hydrationEntered.await(5, TimeUnit.SECONDS),
            )
            assertFalse(
                "put should still be parked in cold hydration",
                putFinished.count == 0L,
            )
            probe.start()
            assertFalse(
                "cold contains still reports miss before hydration is installed",
                peek.get(10, TimeUnit.SECONDS),
            )
        } finally {
            releaseHydration.countDown()
            putThread.join(5_000)
            probe.join(5_000)
        }
        assertTrue("put should finish after hydration is released", putFinished.await(5, TimeUnit.SECONDS))
        assertNotNull(cache.get("new"))
    }

    private class BlockingListFilesDir(
        private val delegate: File,
        private val hydrationEntered: CountDownLatch,
        private val releaseHydration: CountDownLatch,
    ) : File(delegate.path) {
        override fun mkdirs(): Boolean = delegate.mkdirs()

        override fun listFiles(): Array<File>? {
            hydrationEntered.countDown()
            try {
                releaseHydration.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return delegate.listFiles()
        }
    }
}
