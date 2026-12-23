package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import dev.ipf.whitenoise.android.media.editor.EditorEncryptedPayloadStore
import dev.ipf.whitenoise.android.media.editor.editorSourceDir
import dev.ipf.whitenoise.android.media.editor.envelopeEditorPayloads
import dev.ipf.whitenoise.android.media.editor.legacyEditorSourceDir
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** Keeps the Keystore cost of persistent media caches independent of how many entries they hold. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EnvelopeDiskCacheKeysTest {
    private val fixture = Files.createTempDirectory("envelope-disk-cache-test").toFile()
    private val root = File(fixture, "entries")
    private val keyFile = File(fixture, "wrapped")
    private val kekUses = AtomicInteger()
    private val kek = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    private val payload = ByteArray(2048) { it.toByte() }

    @After
    fun cleanUp() {
        fixture.deleteRecursively()
    }

    @Test
    fun coldStartTouchesTheKeystoreOnceRegardlessOfEntryCount() {
        val writer = envelopeCache()
        repeat(ENTRIES) { writer.put("account:blob-$it", payload) }
        kekUses.set(0)

        val reopened = envelopeCache()
        reopened.prepare()
        assertEquals(ENTRIES, reopened.size())
        assertArrayEquals(payload, reopened.get("account:blob-0"))

        println("keystore key uses at cold start, $ENTRIES entries, envelope: ${kekUses.get()}")
        assertEquals(1, kekUses.get())
    }

    @Test
    fun directKeystoreKeysPayOneOperationPerEntryAtColdStart() {
        val uses = AtomicInteger()
        val direct = DiskByteCacheKeyProvider { kek.also { uses.incrementAndGet() } }
        val writer = DiskByteCache(root, keyProvider = direct, maxBytes = BUDGET)
        repeat(ENTRIES) { writer.put("account:blob-$it", payload) }
        uses.set(0)

        DiskByteCache(root, keyProvider = direct, maxBytes = BUDGET).prepare()

        println("keystore key uses at cold start, $ENTRIES entries, direct: ${uses.get()}")
        assertTrue("expected at least one key use per entry, saw ${uses.get()}", uses.get() >= ENTRIES)
    }

    @Test
    fun entriesSealedUnderARetiredKeyAreDeletedAtHydration() {
        val old = DiskByteCache(root, keyProvider = { kek }, maxBytes = BUDGET)
        repeat(ENTRIES) { old.put("account:blob-$it", payload) }
        assertEquals(ENTRIES, root.listFiles().orEmpty().count { it.isFile })

        val migrated = envelopeCache()
        migrated.prepare()

        assertEquals(0, migrated.size())
        assertEquals(0, root.listFiles().orEmpty().count { it.isFile })
        assertNull(migrated.get("account:blob-0"))
    }

    @Test
    fun aLostWrappedKeyStrandsEntriesWhichThenAreDeleted() {
        val writer = envelopeCache()
        writer.put("account:blob-0", payload)
        keyFile.delete()

        val reopened = envelopeCache()
        reopened.prepare()

        assertEquals(0, reopened.size())
        assertEquals(0, root.listFiles().orEmpty().count { it.isFile })
        reopened.put("account:blob-1", payload)
        assertArrayEquals(payload, envelopeCache().get("account:blob-1"))
    }

    @Test
    fun clearDeletesEnvelopeSealedFiles() {
        val cache = envelopeCache()
        cache.put("account:blob-0", payload)
        cache.clear()

        assertEquals(0, root.listFiles().orEmpty().count { it.isFile })
        assertEquals(0, cache.size())
    }

    /**
     * Issue #5965: once the editor source key is unwrapped, storing and reading photos of any size and number uses no
     * further Keystore operation, and a cold start pays one unwrap. Before, every 256 KB chunk of every photo used it.
     */
    @Test
    fun editorSourcesUseTheKeystoreOnlyToUnlockTheirKey() {
        val legacyUses = AtomicInteger()
        val photo = ByteArray(PHOTO_BYTES) { it.toByte() }
        val writer = editorPayloads(legacyUses)
        repeat(ENTRIES) { assertTrue(writer.put("lease-$it", photo)) }
        repeat(ENTRIES) { assertArrayEquals(photo, writer.get("lease-$it")) }

        println("keystore key uses for $ENTRIES editor sources of $PHOTO_BYTES bytes each: ${kekUses.get()}")
        assertEquals(1, kekUses.get())

        kekUses.set(0)
        val reopened = editorPayloads(legacyUses)
        reopened.prepare()
        repeat(ENTRIES) { assertArrayEquals(photo, reopened.get("lease-$it")) }

        assertEquals(1, kekUses.get())
        assertEquals(0, legacyUses.get())
    }

    /** The editor payload store over [fixture], counting uses of the wrapping key and of the pre-upgrade key. */
    private fun editorPayloads(legacyUses: AtomicInteger): EditorEncryptedPayloadStore {
        val envelope =
            EnvelopeCacheKeyProvider(
                AtomicFile(keyFile),
                { kek.also { kekUses.incrementAndGet() } },
                {},
                { true },
            )
        val legacy = DiskByteCacheKeyProvider { kek.also { legacyUses.incrementAndGet() } }
        return envelopeEditorPayloads(
            editorSourceDir(fixture),
            legacyEditorSourceDir(fixture),
            envelope,
            legacy,
            {},
            EDITOR_BUDGET,
            EDITOR_BUDGET,
        )
    }

    private fun envelopeCache(): DiskByteCache {
        val envelope =
            EnvelopeCacheKeyProvider(
                AtomicFile(keyFile),
                { kek.also { kekUses.incrementAndGet() } },
                {},
                { true },
            )
        return DiskByteCache(root, keyProvider = { envelope.getOrCreate() }, maxBytes = BUDGET)
    }

    private companion object {
        const val ENTRIES = 12
        const val BUDGET = 1L shl 20
        const val PHOTO_BYTES = 1_200_000
        const val EDITOR_BUDGET = 64L shl 20
    }
}
