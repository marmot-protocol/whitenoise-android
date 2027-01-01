package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.SecretKeySpec

/** Checks durable account-scoped thumbnail removal and its common body generation boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PersistentDisplayThumbnailRemovalTest {
    private val directory = Files.createTempDirectory("thumbnail-removal-test").toFile()
    private val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
    private val account = UUID.randomUUID().toString()
    private val source = DisplayThumbnailSource("$account|group|display|0", 1uL, "a".repeat(64), "source")
    private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")

    /** Deletes only this fixture's disposable files and bitmap. */
    @After
    fun cleanup() {
        bitmap.recycle()
        directory.deleteRecursively()
    }

    /** After a restart the store knows a picture's shape without reading it, and an older entry only lacks that. */
    @Test
    fun shapesSurviveARestartAndOlderEntriesStayReadable() {
        val writer = cache()
        val older = source.copy(attachmentKey = "$account|group|older|0")
        for (each in listOf(source, older)) {
            writer.write(each, MediaThumbnail(bitmap, 128), writer.captureGeneration(each))
        }
        val files = DiskByteCache(directory, PersistentDisplayThumbnails.MAX_BYTES, DiskByteCacheKeyProvider { key })
        val slot = "${older.attachmentKey}:display-thumbnail-v1:128"
        files.put(slot, checkNotNull(files.get(slot)), files.capturePublicationToken(), older.ciphertextTag)

        val reader = cache()
        assertNull("nothing is known before the files were listed", reader.shapeOf(source.attachmentKey))
        reader.prepare()

        assertEquals(1.5f, checkNotNull(reader.shapeOf(source.attachmentKey)), 0f)
        assertNull(reader.shapeOf(older.attachmentKey))
        for (each in listOf(source, older)) {
            assertEquals(24, checkNotNull(reader.read(each, 0, reader.captureGeneration(each))).bitmap.width)
        }
        reader.removeByCiphertextTags(setOf(source.ciphertextTag))
        assertEquals("both go with their message", emptySet<DisplayThumbnailSource>(), reader.storedSources())
        assertEquals(0L, cache().residentBytes())
    }

    /** A cold index reaches all sizes and source epochs while preserving another account's derivative. */
    @Test
    fun checkedRemovalRetriesAcrossRestartAndPreservesOtherAccounts() {
        val writer = cache()
        val newer = source.copy(sourceEpoch = 2uL)
        val other = source.copy(attachmentKey = "other-$account|group|display|0")
        writer.write(source, MediaThumbnail(bitmap, 128), writer.captureGeneration(source))
        writer.write(newer, MediaThumbnail(bitmap, 256), writer.captureGeneration(newer))
        writer.write(other, MediaThumbnail(bitmap, 128), writer.captureGeneration(other))
        var fail = true
        val reader = cache(deleteFile = { file -> if (fail && file.name.endsWith(".enc")) false else file.delete() })
        val before = reader.captureGeneration(source)
        val unrelated = reader.captureGeneration(other)
        val matches: (DisplayThumbnailSource) -> Boolean = { attachmentCacheAccount(it.attachmentKey) == account }
        assertFalse(reader.checkedRemoveSources(matches))
        assertEquals(3, reader.storedSources().size)
        assertFalse(reader.isCurrent(before))
        assertTrue(reader.isCurrent(unrelated))
        fail = false
        assertTrue(reader.checkedRemoveSources(matches))
        assertEquals(setOf(other), reader.storedSources())
    }

    /** A generation captured before the disk read rejects bytes even when no physical delete succeeded yet. */
    @Test
    fun storedReadCannotCaptureANewerGenerationAfterReadingOldBytes() {
        val pause = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache =
            cache(
                keyProvider =
                    DiskByteCacheKeyProvider {
                        if (pause.compareAndSet(true, false)) {
                            reading.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        key
                    },
            )
        cache.write(source, MediaThumbnail(bitmap, 256), cache.captureGeneration(source))
        pause.set(true)
        val reader = CompletableFuture.supplyAsync { cache.readStoredByAttachmentKey(source.attachmentKey) }
        try {
            check(reading.await(5, TimeUnit.SECONDS))
            AttachmentBodyFence.advance(account)
        } finally {
            release.countDown()
        }
        assertNull(reader.get(5, TimeUnit.SECONDS))
    }

    /** Account retirement rejects already-decoded publications and a failed reconciliation permits fresh retries. */
    @Test
    fun accountReconciliationRejectsLateWriteAndReopensAdmission() {
        val cache = cache()
        val stale = cache.captureGeneration(source)
        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        try {
            cache.write(source, MediaThumbnail(bitmap, 128), stale)
            assertFalse(cache.isCurrent(cache.captureGeneration(source)))
        } finally {
            AttachmentBodyFence.endReconciliation(account)
        }
        cache.write(source, MediaThumbnail(bitmap, 128), stale)
        assertEquals(0L, cache.residentBytes())
        cache.write(source, MediaThumbnail(bitmap, 128), cache.captureGeneration(source))
        assertTrue(cache.residentBytes() > 0L)
    }

    /** Creates a store over stable fixture keys so a new instance exercises cold provenance enumeration. */
    private fun cache(
        deleteFile: (java.io.File) -> Boolean = java.io.File::delete,
        keyProvider: DiskByteCacheKeyProvider = DiskByteCacheKeyProvider { key },
    ): PersistentDisplayThumbnails =
        PersistentDisplayThumbnails(
            DiskByteCache(
                directory,
                maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
                keyProvider = keyProvider,
                deleteFile = deleteFile,
            ),
        )
}
