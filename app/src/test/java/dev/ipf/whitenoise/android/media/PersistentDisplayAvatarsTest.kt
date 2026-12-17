package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.Color
import android.util.AtomicFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PersistentDisplayAvatarsTest {
    private val fixture = Files.createTempDirectory("display-avatars-test").toFile()
    private val root = File(fixture, "entries")
    private val keyFile = File(fixture, "wrapped")
    private val wrappingKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    private val key = DisplayAvatarKey("alice", "chat", "target", "ref", 1uL)
    private val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }

    @After
    fun cleanUp() {
        bitmap.recycle()
        fixture.deleteRecursively()
    }

    @Test
    fun aReopenedPackSuppliesPixelsOnlyForCurrentSelections() {
        val writer = cache()
        writer.write(key, DisplayAvatarPixels(bitmap, true), writer.generation(key.accountRef))
        writer.writeStartupPack(key.accountRef, listOf(key), writer.generation(key.accountRef))
        val reader = cache()
        val replaced = key.copy(revision = 2uL)
        val result = reader.readStartupPack(key.accountRef, listOf(key, replaced), reader.generation(key.accountRef))

        assertEquals(setOf(key), result.keys)
        val pixels = result.getValue(key)
        assertEquals(true, pixels.animated)
        assertEquals(Color.MAGENTA, pixels.bitmap.getPixel(4, 4))
        pixels.bitmap.recycle()
        assertNull(reader.read(replaced, reader.generation(key.accountRef)))
    }

    /** A person's picture is kept only once known still, and its still copy reads back under either key. */
    @Test
    fun aPersonsPictureIsKeptOnlyWhenItIsKnownToBeStill() {
        val cache = cache()
        val person = key.copy(stillOnly = true)
        val generation = cache.generation(key.accountRef)
        cache.write(person, DisplayAvatarPixels(bitmap, true), generation)
        cache.write(person, DisplayAvatarPixels(bitmap, null), generation)
        assertNull("a moving or unclassified person picture is not written", cache.read(person, generation))

        cache.write(person, DisplayAvatarPixels(bitmap, false), generation)
        val still = checkNotNull(cache.read(person, generation))
        assertEquals(false, still.animated)
        still.bitmap.recycle()
        cache.writeStartupPack(key.accountRef, listOf(person), generation)
        val packed = cache.readStartupPack(key.accountRef, listOf(person), generation)
        assertEquals("the pack returns the requested key", setOf(person), packed.keys)
        packed.values.forEach { it.bitmap.recycle() }
        // The marker is not part of the entry's identity, so retiring the plain key removes the same file.
        val plain = checkNotNull(cache.read(key, generation))
        plain.bitmap.recycle()
        cache.retireSelections(key.accountRef, listOf(key))
        assertFalse(cache.hasEntry(person))
    }

    /** Another surface's animated copy of the same picture never shows as a person's still picture. */
    @Test
    fun aPersonsPictureNeverReadsAnAnimatedCopy() {
        val cache = cache()
        val person = key.copy(stillOnly = true)
        val generation = cache.generation(key.accountRef)
        cache.write(key, DisplayAvatarPixels(bitmap, true), generation)
        cache.writeStartupPack(key.accountRef, listOf(key), generation)

        assertNull(cache.read(person, generation))
        assertTrue(cache.readStartupPack(key.accountRef, listOf(person), generation).isEmpty())
        val plain = checkNotNull(cache.read(key, generation))
        assertEquals(true, plain.animated)
        plain.bitmap.recycle()
    }

    @Test
    fun clearingOneAccountRetiresLateWritesAndPreservesOtherAccounts() {
        val cache = cache()
        val other = key.copy(accountRef = "bob")
        val pending = cache.generation(key.accountRef)
        val otherPending = cache.generation(other.accountRef)
        val pixels = DisplayAvatarPixels(bitmap, null)
        cache.write(key, pixels, pending)
        cache.write(other, pixels, otherPending)
        assertTrue(cache.clearAccount(key.accountRef))
        cache.write(key, pixels, pending)

        assertNull(cache.read(key, cache.generation(key.accountRef)))
        val surviving = checkNotNull(cache.read(other, otherPending))
        assertEquals(Color.MAGENTA, surviving.bitmap.getPixel(4, 4))
        surviving.bitmap.recycle()
    }

    @Test
    fun aDamagedWrappedKeyDropsTheOldDerivativesAndRecovers() {
        val writer = cache()
        val pixels = DisplayAvatarPixels(bitmap, false)
        writer.write(key, pixels, writer.generation(key.accountRef))
        keyFile.writeBytes(byteArrayOf(1))
        val reopened = cache()

        assertNull(reopened.read(key, reopened.generation(key.accountRef)))
        assertEquals(0L, reopened.residentBytes())
        reopened.write(key, pixels, reopened.generation(key.accountRef))
        val repairedCache = cache()
        val repaired = checkNotNull(repairedCache.read(key, repairedCache.generation(key.accountRef)))
        assertEquals(false, repaired.animated)
        repaired.bitmap.recycle()
    }

    @Test
    fun anUnreadableEnvelopeDoesNotPublishAnUnrecoverableKey() {
        assertTrue(keyFile.mkdir())
        File(keyFile, "obstruction").writeText("Blocks the atomic rename")
        val provider = keyProvider()

        assertThrows(IOException::class.java) { provider.getOrCreate() }

        assertTrue(keyFile.deleteRecursively())
        val recovered = provider.getOrCreate()
        assertArrayEquals(recovered.encoded, keyProvider().getOrCreate().encoded)
    }

    @Test
    fun retiringAnOldRevisionPreservesItsReplacement() {
        val cache = cache()
        val replacement = key.copy(revision = 2uL)
        val old = cache.generation(key.accountRef)
        val pixels = DisplayAvatarPixels(bitmap, false)
        cache.write(key, pixels, old)
        cache.write(replacement, pixels, old)

        cache.retireSelections(key.accountRef, listOf(key))
        assertFalse(cache.hasEntry(key))
        cache.evictRetiredSelections(key.accountRef)

        cache.write(key, pixels, old)
        assertNull(cache.read(key, cache.generation(key.accountRef)))
        checkNotNull(cache.read(replacement, cache.generation(key.accountRef))).bitmap.recycle()
    }

    @Test
    fun delayedEvictionPreservesTheReselectedEntryAndItsNewPack() {
        val writer = cache()
        val account = key.accountRef
        val unselected = key.copy(groupIdHex = "other-chat")
        val old = writer.generation(account)
        val pixels = DisplayAvatarPixels(bitmap, false)
        writer.write(key, pixels, old)
        writer.write(unselected, pixels, old)
        writer.writeStartupPack(account, listOf(key, unselected), old)

        writer.retireSelections(account, listOf(key))
        writer.retireSelections(account, listOf(unselected))
        val current = writer.generation(account)
        assertNull(writer.read(unselected, old))
        writer.write(key, pixels.copy(animated = true), current)
        writer.writeStartupPack(account, listOf(key), current)
        writer.evictRetiredSelections(account)

        val reopened = cache()
        val generation = reopened.generation(account)
        val stored = checkNotNull(reopened.read(key, generation))
        assertEquals(true, stored.animated)
        stored.bitmap.recycle()
        assertNull(reopened.read(unselected, generation))
        val pack = reopened.readStartupPack(account, listOf(key, unselected), generation)
        assertEquals(setOf(key), pack.keys)
        assertEquals(true, pack.getValue(key).animated)
        pack.getValue(key).bitmap.recycle()
    }

    @Test
    fun copiesBetweenAccountDirectoriesCannotSatisfyAnExactRead() {
        val cache = cache()
        val other = key.copy(accountRef = "bob")
        val generation = cache.generation(key.accountRef)
        val pixels = DisplayAvatarPixels(bitmap, false)
        cache.write(key, pixels, generation)
        val first = root.walkTopDown().single { it.extension == "dav1" }
        cache.write(other, pixels, cache.generation(other.accountRef))
        val second = root.walkTopDown().single { it.extension == "dav1" && it != first }
        first.copyTo(second, overwrite = true)

        assertNull(cache.read(other, cache.generation(other.accountRef)))
        checkNotNull(cache.read(key, generation)).bitmap.recycle()
    }

    @Test
    fun acceptedAccountInventoryCleansUpAnInterruptedWipe() {
        val cache = cache()
        val other = key.copy(accountRef = "bob")
        val generation = cache.generation(key.accountRef)
        val pixels = DisplayAvatarPixels(bitmap, false)
        cache.write(key, pixels, generation)
        cache.write(other, pixels, cache.generation(other.accountRef))

        cache.retainAccounts(emptySet()) { false }
        assertTrue(cache.hasEntry(key))
        assertTrue(keyFile.isFile)
        cache.retainAccounts(setOf(other.accountRef)) { false }
        assertTrue(cache.hasEntry(key))
        cache.retainAccounts(setOf(other.accountRef)) { action ->
            action()
            true
        }

        assertNull(cache.read(key, cache.generation(key.accountRef)))
        assertTrue(cache.hasEntry(other))

        val retired = cache.generation(other.accountRef)
        cache.retainAccounts(emptySet()) { action ->
            action()
            true
        }
        cache.write(other, pixels, retired)
        assertNull(cache.read(other, cache.generation(other.accountRef)))
        assertFalse(keyFile.exists())
    }

    @Test
    fun pruneLeavesACacheWithinBudgetAloneAndEvictsTheOldestFileOnceOver() {
        val cache = cache()
        val now = System.currentTimeMillis()
        val third = CACHE_BUDGET_BYTES / 3
        // Sparse files: the cache budgets logical length, so no test writes 48 MiB.
        val files =
            listOf("newest", "middle", "oldest").mapIndexed { index, name ->
                File(root, "acct-test/$name.dav1").apply {
                    parentFile?.mkdirs()
                    RandomAccessFile(this, "rw").use { it.setLength(third - 1) }
                    setLastModified(now - index * 60_000L)
                }
            }

        cache.prune()
        assertEquals(listOf(true, true, true), files.map(File::exists))

        RandomAccessFile(files[1], "rw").use { it.setLength(third + 16) }
        cache.prune()
        assertEquals(listOf(true, true, false), files.map(File::exists))
    }

    @Test
    fun oversizedPixelsAreScaledWithoutChangingTheOriginal() {
        val original = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        try {
            original.eraseColor(Color.MAGENTA)
            val encoded = checkNotNull(DisplayAvatarCodec.encode(DisplayAvatarPixels(original, null)))
            val display = checkNotNull(DisplayAvatarCodec.decode(encoded))
            assertEquals(512, original.width)
            assertEquals(256, display.bitmap.width)
            assertEquals(128, display.bitmap.height)
            assertEquals(Color.MAGENTA, display.bitmap.getPixel(4, 4))
            display.bitmap.recycle()
        } finally {
            original.recycle()
        }
    }

    /**
     * Retries wrapping-key reset across failures and restarts via a durable pending-reset marker:
     * fresh `clear()` does zero resets, `getOrCreate()` + `clear()` does one reset, and a `clear()` whose
     * wrapping-key reset throws after deleting the envelope still resets on retry and clears its marker.
     */
    @Test
    fun clearPersistsPendingResetMarkerWhenWrappingKeyResetThrowsAndRetriesCleanly() {
        var resets = 0
        var failNextReset = false
        val marker = File("${keyFile.path}.reset-pending")

        fun countingProvider() =
            EnvelopeCacheKeyProvider(
                AtomicFile(keyFile),
                { wrappingKey },
                resetWrappingKey = {
                    resets += 1
                    if (failNextReset) {
                        failNextReset = false
                        throw IOException("keystore busy")
                    }
                },
                clearDerivatives = root::deleteRecursively,
            )

        val provider = countingProvider()
        provider.clear()
        assertEquals("fresh clear without a key must not reset wrapping key", 0, resets)
        assertFalse(marker.exists())

        provider.getOrCreate()
        assertTrue(keyFile.exists())
        provider.clear()
        assertEquals("clearing an existing key must reset wrapping key once", 1, resets)
        assertFalse(keyFile.exists())
        assertFalse(marker.exists())

        provider.getOrCreate()
        assertTrue(keyFile.exists())
        failNextReset = true
        assertThrows(IOException::class.java) { provider.clear() }
        assertEquals(2, resets)
        assertFalse("envelope was already deleted before wrapping-key failure", keyFile.exists())
        assertTrue("pending-reset marker must survive for retry", marker.exists())

        // Retry on a fresh provider instance (simulating process restart) must still invoke resetWrappingKey.
        countingProvider().clear()
        assertEquals(3, resets)
        assertFalse("pending-reset marker must be removed once reset succeeds", marker.exists())

        countingProvider().clear()
        assertEquals("subsequent clear with no key or marker must do zero resets", 3, resets)
    }

    @Test
    fun oversizedNonPremultipliedPixelsAreRejectedBeforeDrawing() {
        val original = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        try {
            original.setPremultiplied(false)
            assertNull(DisplayAvatarCodec.encode(DisplayAvatarPixels(original, null)))
        } finally {
            original.recycle()
        }
    }

    private fun cache(): PersistentDisplayAvatars = PersistentDisplayAvatars(root, keyProvider())

    private fun keyProvider(): EnvelopeCacheKeyProvider =
        EnvelopeCacheKeyProvider(
            AtomicFile(keyFile),
            { wrappingKey },
            {},
            root::deleteRecursively,
        )

    private companion object {
        /** `PersistentDisplayAvatars.MAX_BYTES`. */
        const val CACHE_BUDGET_BYTES = 48L * 1024 * 1024
    }
}
