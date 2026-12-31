package dev.ipf.whitenoise.android.media.editor

import android.app.Application
import android.net.Uri
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.security.InvalidKeyException
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EditorSourceStoreTest {
    private val fixture = Files.createTempDirectory("editor-source-store-test").toFile()
    private val wrappedKey = File(fixture, EDITOR_SOURCE_WRAPPED_KEY_FILE)
    private val legacyKey = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
    private val kek = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    private val workingKek = DiskByteCacheKeyProvider { kek }
    private var legacyKeyRetired = false
    private var nextId = 0

    /** Deletes the on-disk stores each test built. */
    @After
    fun deleteFixture() {
        fixture.deleteRecursively()
    }

    @Test
    fun stagePersistsAndReturnsSource() {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings()
        val store = store(payloads, records)
        val bytes = "private photo".encodeToByteArray()

        val result = store.stageBytes(bytes) as EditorSourceStageResult.Success

        assertTrue(payloads.values.containsKey(result.lease.id))
        assertArrayEquals(bytes, store.bytes(result.lease.id))
        assertEquals(1, records.values.size)
    }

    @Test
    fun identicalSourceReusesLeaseAndIncrementsReference() {
        val store = store()
        val bytes = byteArrayOf(1, 2, 3)
        val first = (store.stageBytes(bytes) as EditorSourceStageResult.Success).lease
        val second = (store.stageBytes(bytes) as EditorSourceStageResult.Success).lease

        assertEquals(first.id, second.id)
        assertEquals(2, second.references)
        assertTrue(store.release(first.id))
        assertEquals(1, store.lease(first.id)?.references)
    }

    @Test
    fun finalReleaseDeletesPayloadAndRecord() {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings()
        val store = store(payloads, records)
        val lease = (store.stageBytes(byteArrayOf(9)) as EditorSourceStageResult.Success).lease

        assertTrue(store.release(lease.id))

        assertNull(store.lease(lease.id))
        assertNull(store.bytes(lease.id))
        assertTrue(records.values.isEmpty())
    }

    @Test
    fun sourceAndTotalBudgetsFailClosed() {
        val ids = sequenceOf("one", "two").iterator()
        val store =
            EditorSourceStore(
                payloads = InMemoryEditorPayloads(),
                records = InMemoryEditorStrings(),
                newId = ids::next,
                maxSourceBytes = 3,
                maxTotalBytes = 4,
            )

        assertEquals(EditorSourceStageResult.TooLarge, store.stageBytes(byteArrayOf(1, 2, 3, 4)))
        assertTrue(store.stageBytes(byteArrayOf(1, 2, 3)) is EditorSourceStageResult.Success)
        assertEquals(EditorSourceStageResult.BudgetExceeded, store.stageBytes(byteArrayOf(4, 5)))
    }

    @Test
    fun failedMetadataCommitDoesNotPublishPayload() {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings().apply { failWrites = true }
        val store = store(payloads, records)

        assertEquals(EditorSourceStageResult.Unavailable, store.stageBytes(byteArrayOf(1)))
        assertTrue(payloads.values.isEmpty())
    }

    @Test
    fun encryptedRecordReadFailureNeverReleasesPayloadsAndCanRetry() {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings()
        val lease = (store(payloads, records).stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
        records.failReads = true
        val reloaded = store(payloads, records)

        assertNull(reloaded.reconcile(emptyMap()))
        assertTrue(payloads.values.containsKey(lease.id))
        assertEquals(EditorSourceStageResult.Unavailable, reloaded.stageBytes(byteArrayOf(2)))

        records.failReads = false
        assertArrayEquals(byteArrayOf(1), reloaded.bytes(lease.id))
    }

    @Test
    fun reconciliationDeletesOnlyUnownedLeases() {
        val store = store()
        val keep = (store.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
        val remove = (store.stageBytes(byteArrayOf(2)) as EditorSourceStageResult.Success).lease

        assertEquals(1, store.reconcile(setOf(keep.id)))
        assertTrue(store.bytes(keep.id) != null)
        assertNull(store.bytes(remove.id))
    }

    @Test
    fun reconciliationRepairsDeduplicatedReferenceCount() {
        val store = store()
        val lease = (store.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
        store.stageBytes(byteArrayOf(1))
        assertEquals(2, store.lease(lease.id)?.references)

        store.reconcile(mapOf(lease.id to 3))

        assertEquals(3, store.lease(lease.id)?.references)
    }

    @Test
    fun reconciliationMetadataWriteFailureReturnsUnavailableWithoutDeletingPayloads() {
        val payloads = InMemoryEditorPayloads()
        val records = InMemoryEditorStrings()
        val store = store(payloads, records)
        val lease = (store.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
        records.failWrites = true

        assertNull(store.reconcile(emptyMap()))
        assertTrue(payloads.values.containsKey(lease.id))
        assertTrue(store.bytes(lease.id) != null)
    }

    @Test
    fun stageUriMapsMissingStreamToUnavailableWithoutPublishing() {
        val payloads = InMemoryEditorPayloads()
        val store = store(payloads = payloads)
        val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
        val uri = Uri.fromFile(File("/definitely-missing/editor-source/photo"))
        ShadowContentResolver.reset()

        assertEquals(EditorSourceStageResult.Unavailable, store.stageUri(resolver, uri))
        assertTrue(payloads.values.isEmpty())
    }

    @Test
    fun stageUriMapsBoundedReadOverflowToTooLargeWithoutPublishing() {
        val payloads = InMemoryEditorPayloads()
        val store = store(payloads = payloads, maxSourceBytes = 3)
        val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
        val uri = Uri.parse("content://editor-source/large")
        ShadowContentResolver.reset()
        shadowOf(resolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }

        assertEquals(EditorSourceStageResult.TooLarge, store.stageUri(resolver, uri))
        assertTrue(payloads.values.isEmpty())
    }

    @Test
    fun stageUriMapsIoAndSecurityFailuresToUnavailableWithoutPublishing() {
        val payloads = InMemoryEditorPayloads()
        val store = store(payloads = payloads)
        val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
        val ioUri = Uri.parse("content://editor-source/io")
        val securityUri = Uri.parse("content://editor-source/security")
        ShadowContentResolver.reset()
        shadowOf(resolver).registerInputStreamSupplier(ioUri) { throw IOException("unreadable") }
        shadowOf(resolver).registerInputStreamSupplier(securityUri) { throw SecurityException("denied") }

        assertEquals(EditorSourceStageResult.Unavailable, store.stageUri(resolver, ioUri))
        assertEquals(EditorSourceStageResult.Unavailable, store.stageUri(resolver, securityUri))
        assertTrue(payloads.values.isEmpty())
    }

    @Test
    fun generatedIdsRemainUniqueAfterAReleasedLease() {
        val store = store()
        val first = (store.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
        assertTrue(store.release(first.id))

        val second = (store.stageBytes(byteArrayOf(2)) as EditorSourceStageResult.Success).lease

        assertTrue(first.id != second.id)
    }

    /** A draft photo picked before the upgrade is still read, and its legacy payload is deleted when released. */
    @Test
    fun sourcesPickedBeforeTheUpgradeAreStillReadAndReleased() {
        val records = InMemoryEditorStrings()
        val original = "picked before the upgrade".encodeToByteArray()
        val old = (store(LegacyDiskPayloads(legacyCache()), records).stageBytes(original) as Success).lease

        val upgraded = store(upgradedPayloads(), records)
        val picked = "picked after the upgrade".encodeToByteArray()
        val fresh = (upgraded.stageBytes(picked) as Success).lease

        assertArrayEquals(original, upgraded.bytes(old.id))
        assertArrayEquals(picked, upgraded.bytes(fresh.id))
        assertEquals(1, entryFiles(LEGACY_EDITOR_SOURCE_DIRECTORY))
        assertEquals(1, entryFiles(EDITOR_SOURCE_DIRECTORY))
        assertTrue(upgraded.release(old.id))
        assertEquals(0, entryFiles(LEGACY_EDITOR_SOURCE_DIRECTORY))
        assertArrayEquals(picked, store(upgradedPayloads(), records).bytes(fresh.id))
    }

    /** Keeps the live original and leaves the wipe pending until both orphan layouts can be swept. */
    @Test
    fun wipeReplaySweepsUnindexedOriginalsInBothLayoutsAndWaitsForDeletion() {
        var failCurrentUnlink = false
        val currentDir = editorSourceDir(fixture)

        /** Builds the encrypted current-layout backing store with a controllable delete boundary. */
        fun currentCache() =
            DiskByteCache(
                currentDir,
                maxBytes = BUDGET,
                keyProvider = legacyKey,
                deleteFile = { file -> !(failCurrentUnlink && file.extension == "enc") && file.delete() },
            )

        val records = InMemoryEditorStrings()
        val legacyWriter = store(LegacyDiskPayloads(legacyCache()), records)
        val oldOrphan = (legacyWriter.stageBytes(byteArrayOf(1)) as Success).lease
        val writer = store(EnvelopeEditorPayloadStore(currentCache(), legacyCache()) {}, records)
        val newOrphan = (writer.stageBytes(byteArrayOf(2)) as Success).lease
        val survivor = (writer.stageBytes(byteArrayOf(3)) as Success).lease
        // Previous builds could stop after dropping these lease records and before unlinking the originals.
        records.values.keys.removeAll(setOf(oldOrphan.id, newOrphan.id))
        val sessions = EditorSessionStore(InMemoryEditorStrings())
        assertTrue(
            sessions.savePending(
                EditorAttachmentSession(
                    accountRef = "surviving-account",
                    groupIdHex = "group",
                    attachmentId = "surviving-photo",
                    attachmentDigest = "digest",
                    sourceLeaseId = survivor.id,
                    qualityPreference = "standard",
                    recipe = PhotoEditRecipe(quarterTurnsClockwise = 1),
                    phase = EditorSessionPhase.Pending,
                    updatedAtMs = 0,
                ),
            ),
        )
        val reopened = store(EnvelopeEditorPayloadStore(currentCache(), legacyCache()) {}, records)

        failCurrentUnlink = true
        assertFalse(reopened.reconcileAfterAccountWipe("wiped-account", sessions))
        assertEquals(0, entryFiles(LEGACY_EDITOR_SOURCE_DIRECTORY))
        assertEquals(2, entryFiles(EDITOR_SOURCE_DIRECTORY))
        assertArrayEquals(byteArrayOf(3), reopened.bytes(survivor.id))

        failCurrentUnlink = false
        assertTrue(reopened.reconcileAfterAccountWipe("wiped-account", sessions))
        assertEquals(1, entryFiles(EDITOR_SOURCE_DIRECTORY))
        assertArrayEquals(byteArrayOf(3), reopened.bytes(survivor.id))
    }

    /** Picking a photo again after the upgrade still shares the copy stored before it. */
    @Test
    fun aRepeatedPickSharesTheSourceStoredBeforeTheUpgrade() {
        val records = InMemoryEditorStrings()
        val original = byteArrayOf(4, 5, 6)
        val old = (store(LegacyDiskPayloads(legacyCache()), records).stageBytes(original) as Success).lease

        val again = (store(upgradedPayloads(), records).stageBytes(original) as Success).lease

        assertEquals(old.id, again.id)
        assertEquals(2, again.references)
        assertEquals(0, entryFiles(EDITOR_SOURCE_DIRECTORY))
    }

    /** With no lease left, clearing deletes both stores' payloads and retires every payload key. */
    @Test
    fun clearIfUnusedWipesBothStoresAndRetiresTheirKeysOnlyOnceNoLeaseRemains() {
        val records = InMemoryEditorStrings()
        val old = (store(LegacyDiskPayloads(legacyCache()), records).stageBytes(byteArrayOf(1)) as Success).lease
        val upgraded = store(upgradedPayloads(), records)
        val fresh = (upgraded.stageBytes(byteArrayOf(2)) as Success).lease

        assertTrue(upgraded.clearIfUnused())
        assertArrayEquals(byteArrayOf(1), upgraded.bytes(old.id))
        assertTrue(wrappedKey.exists())
        assertFalse(legacyKeyRetired)

        assertEquals(2, upgraded.reconcile(emptyMap()))
        assertTrue(upgraded.clearIfUnused())

        assertEquals(0, entryFiles(LEGACY_EDITOR_SOURCE_DIRECTORY))
        assertEquals(0, entryFiles(EDITOR_SOURCE_DIRECTORY))
        assertFalse(wrappedKey.exists())
        assertTrue(legacyKeyRetired)
        assertNull(upgraded.bytes(fresh.id))
        val next = (upgraded.stageBytes(byteArrayOf(3)) as Success).lease
        assertArrayEquals(byteArrayOf(3), store(upgradedPayloads(), records).bytes(next.id))
    }

    /** A lost software key drops only the sources it sealed: older sources stay readable and new picks still work. */
    @Test
    fun aLostSoftwareKeyDropsOnlyTheSourcesItSealedAndTheStoreKeepsWorking() {
        val records = InMemoryEditorStrings()
        val old = (store(LegacyDiskPayloads(legacyCache()), records).stageBytes(byteArrayOf(1)) as Success).lease
        val sealed = (store(upgradedPayloads(), records).stageBytes(byteArrayOf(2)) as Success).lease
        assertTrue(wrappedKey.delete())

        val restarted = store(upgradedPayloads(), records)

        assertNull(restarted.bytes(sealed.id))
        assertArrayEquals(byteArrayOf(1), restarted.bytes(old.id))
        val next = (restarted.stageBytes(byteArrayOf(3)) as Success).lease
        assertArrayEquals(byteArrayOf(3), restarted.bytes(next.id))
    }

    /**
     * Decision for #5965: lease records stay in their Keystore-sealed store. Reads open it once per process, and each
     * lease change seals one small record map, the same for a 4 MB photo as for a 1-byte one.
     */
    @Test
    fun leaseRecordsAreReadOncePerProcessAndWrittenOncePerLeaseChange() {
        val records = CountingEditorStrings()
        val store = store(upgradedPayloads(), records)
        val large = ByteArray(4 * 1024 * 1024) { it.toByte() }

        val lease = (store.stageBytes(large) as Success).lease
        (store.stageBytes(byteArrayOf(1)) as Success).lease
        repeat(3) { assertArrayEquals(large, store.bytes(lease.id)) }

        assertEquals(1, records.reads)
        assertEquals(2, records.writes)
    }

    /**
     * A Keystore error that is not an authentication failure, here on the first unwrap after a restart, must not be
     * taken for a lost key: every original stays on disk and reads back once the key works again.
     */
    @Test
    fun aTransientWrappingKeyErrorKeepsEveryOriginal() {
        val records = InMemoryEditorStrings()
        val originals = List(3) { byteArrayOf(it.toByte(), 9) }
        val writer = store(upgradedPayloads(), records)
        val leases = originals.map { (writer.stageBytes(it) as Success).lease }
        var failures = 1
        val flaky =
            DiskByteCacheKeyProvider {
                if (failures-- > 0) throw InvalidKeyException("Keystore temporarily unavailable")
                kek
            }

        runCatching { store(upgradedPayloads(flaky), records).bytes(leases.first().id) }

        assertTrue(wrappedKey.exists())
        assertEquals(originals.size, entryFiles(EDITOR_SOURCE_DIRECTORY))
        val reopened = store(upgradedPayloads(), records)
        leases.forEachIndexed { index, lease -> assertArrayEquals(originals[index], reopened.bytes(lease.id)) }
    }

    /** An existing key file that fails to open once is not a missing key: no new key replaces it. */
    @Test
    fun aKeyFileThatFailsToOpenOnceKeepsEveryOriginal() {
        assertOneReadFailureKeepsEveryOriginal(FileNotFoundException("open failed: EAGAIN"))
    }

    /** A read error on the key file that is not proven corruption leaves the key and every original in place. */
    @Test
    fun aTransientKeyFileReadErrorKeepsEveryOriginal() = assertOneReadFailureKeepsEveryOriginal(IOException("EIO"))

    /** A key file that is truncated is proven corrupt, so the store still recovers with a new key. */
    @Test
    fun aTruncatedKeyFileIsStillReplaced() {
        val records = InMemoryEditorStrings()
        val lease = (store(upgradedPayloads(), records).stageBytes(byteArrayOf(1)) as Success).lease
        wrappedKey.writeBytes(wrappedKey.readBytes().copyOf(10))

        val recovered = store(upgradedPayloads(), records)

        assertNull(recovered.bytes(lease.id))
        val next = (recovered.stageBytes(byteArrayOf(2)) as Success).lease
        assertArrayEquals(byteArrayOf(2), store(upgradedPayloads(), records).bytes(next.id))
    }

    /** Keeps the failed write represented until the encrypted temporary file can be removed. */
    @Test
    fun failedEncryptedPublishKeepsItsLeaseUntilTheTemporaryCanBeDeleted() {
        val directory = editorSourceDir(fixture)
        var failPublish = false
        var failUnlink = true
        val current =
            DiskByteCache(
                directory,
                maxBytes = BUDGET,
                keyProvider = legacyKey,
                renameFile = { source, target -> !failPublish && source.renameTo(target) },
                deleteFile = { file -> !(failUnlink && file.extension == "tmp") && file.delete() },
            )
        val payloads = EnvelopeEditorPayloadStore(current, legacyCache()) {}
        val records = InMemoryEditorStrings()
        val sources = store(payloads, records)
        val survivor = (sources.stageBytes(byteArrayOf(1)) as Success).lease
        failPublish = true

        assertEquals(EditorSourceStageResult.Unavailable, sources.stageBytes(byteArrayOf(2)))
        val temporary = directory.listFiles().orEmpty().single { it.extension == "tmp" }
        assertTrue(temporary.length() > 1)
        assertEquals(setOf(survivor.id, "lease-1"), records.values.keys)
        assertNull(sources.reconcile(setOf(survivor.id)))

        failUnlink = false
        val reopened = store(payloads, records)
        assertEquals(1, reopened.reconcile(setOf(survivor.id)))
        assertFalse(temporary.exists())
        assertEquals(setOf(survivor.id), records.values.keys)
        assertArrayEquals(byteArrayOf(1), reopened.bytes(survivor.id))
    }

    /** Stores originals, fails the next open of the key file once with [failure], then checks a reopen reads them. */
    private fun assertOneReadFailureKeepsEveryOriginal(failure: IOException) {
        val records = InMemoryEditorStrings()
        val originals = List(3) { byteArrayOf(it.toByte(), 7) }
        val writer = store(upgradedPayloads(), records)
        val leases = originals.map { (writer.stageBytes(it) as Success).lease }

        val interrupted = store(upgradedPayloads(keyFile = FailingOnceAtomicFile(wrappedKey, failure)), records)
        runCatching { interrupted.bytes(leases.first().id) }

        assertEquals(originals.size, entryFiles(EDITOR_SOURCE_DIRECTORY))
        val reopened = store(upgradedPayloads(), records)
        leases.forEachIndexed { index, lease -> assertArrayEquals(originals[index], reopened.bytes(lease.id)) }
    }

    /** A store over [fixture] that writes new sources under [wrapping]'s software key and reads legacy ones. */
    private fun upgradedPayloads(
        wrapping: DiskByteCacheKeyProvider = workingKek,
        keyFile: AtomicFile = AtomicFile(wrappedKey),
    ): EnvelopeEditorPayloadStore {
        val envelope = editorSourceKeyEnvelope(keyFile, wrapping) {}
        return envelopeEditorPayloads(
            editorSourceDir(fixture),
            legacyEditorSourceDir(fixture),
            envelope,
            legacyKey,
            { legacyKeyRetired = true },
            BUDGET,
            BUDGET,
        )
    }

    /** The pre-upgrade store directory sealed with the per-entry legacy key. */
    private fun legacyCache(): DiskByteCache {
        val directory = File(fixture, LEGACY_EDITOR_SOURCE_DIRECTORY)
        return DiskByteCache(directory, maxBytes = BUDGET, keyProvider = legacyKey)
    }

    /** Encrypted entry files in [directory] under [fixture]. */
    private fun entryFiles(directory: String): Int {
        val files = File(fixture, directory).listFiles().orEmpty()
        return files.count { it.isFile && it.extension == "enc" }
    }

    /** A store over [payloads] and [records] with fixed time and lease ids unique within the test. */
    private fun store(
        payloads: EditorEncryptedPayloadStore = InMemoryEditorPayloads(),
        records: EditorStringStore = InMemoryEditorStrings(),
        maxSourceBytes: Int = 64 * 1024 * 1024,
    ): EditorSourceStore =
        EditorSourceStore(
            payloads = payloads,
            records = records,
            nowMs = { 123L },
            newId = { "lease-${nextId++}" },
            maxSourceBytes = maxSourceBytes,
        )
}

private typealias Success = EditorSourceStageResult.Success

private const val BUDGET = 64L * 1024L * 1024L

/** The pre-#5965 payload store: one Keystore-keyed disk cache, as the app wrote it before the upgrade. */
private class LegacyDiskPayloads(
    private val cache: DiskByteCache,
) : EditorEncryptedPayloadStore {
    /** Loads the index. */
    override fun prepare() = cache.prepare()

    /** Whether the loaded index holds [key]. */
    override fun contains(key: String): Boolean = cache.containsAfterHydration(key)

    /** Decrypts [key]. */
    override fun get(key: String): ByteArray? = cache.get(key)

    /** Encrypts [bytes] under [key] and reports whether the index holds it. */
    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        cache.put(key, bytes)
        return cache.containsAfterHydration(key)
    }

    /** Deletes [key]. */
    override fun remove(key: String): Boolean = cache.checkedRemove(key)

    /** Checks every stored test key before claiming the sweep is complete. */
    override fun retainOnly(keys: Set<String>): Boolean = cache.checkedRetainKeys(keys)

    /** Deletes every entry. */
    override fun clear() = cache.clear()
}

/** [InMemoryEditorStrings] that counts the record-store opens and seals a Keystore-backed store pays for. */
private class CountingEditorStrings : EditorStringStore {
    private val delegate = InMemoryEditorStrings()
    var reads = 0
    var writes = 0

    /** Counts one open of the sealed record map. */
    override fun readAll(): Map<String, String>? {
        reads += 1
        return delegate.readAll()
    }

    /** Counts one seal of the whole record map. */
    override fun replaceAll(values: Map<String, String>): Boolean {
        writes += 1
        return delegate.replaceAll(values)
    }

    /** Clears the records. */
    override fun clear() = delegate.clear()
}

/** An [AtomicFile] whose first [openRead] fails with [failure], as a busy or briefly unavailable file would. */
private class FailingOnceAtomicFile(
    file: File,
    private var failure: IOException?,
) : AtomicFile(file) {
    /** Throws the pending failure once, then opens the file normally. */
    override fun openRead(): FileInputStream {
        failure?.let {
            failure = null
            throw it
        }
        return super.openRead()
    }
}
