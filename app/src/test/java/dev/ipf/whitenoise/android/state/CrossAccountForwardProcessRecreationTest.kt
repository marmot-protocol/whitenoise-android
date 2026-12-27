package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardPickerRestoration
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardDisposition
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/**
 * The encrypted no-backup pending-forward entry must restore the complete
 * unresolved request — source owner, immutable payload identity and order,
 * selected destination owner, and chat selections — across process
 * recreation, without ever exposing plaintext on disk.
 */
class CrossAccountForwardProcessRecreationTest {
    private lateinit var dir: File
    private val keyProvider =
        DiskByteCacheKeyProvider {
            SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        }

    /** Creates a fresh temp directory for the encrypted store. */
    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pending-forward-store-test").toFile()
    }

    /** Deletes the temp store directory. */
    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** Builds the encrypted store over the temp directory with a fixed key. */
    private fun store(): EncryptedPendingForwardRequestStore =
        EncryptedPendingForwardRequestStore(DiskByteCache(dir, maxBytes = 512 * 1024, keyProvider = keyProvider))

    /** Builds one complete media attachment reference. */
    private fun reference(fileName: String) =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://media.example/$fileName")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = fileName,
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 4uL,
            sourceEpochIdentity = "branch-$fileName",
            dim = "800x600",
            thumbhash = "hash",
        )

    /** Builds one pending request with ordered text and media payloads. */
    private fun request(
        requestId: String = "request-1",
        destination: String? = "account-b",
        selected: List<String> = listOf("11".repeat(32), "22".repeat(32)),
    ) = PendingForwardRequest(
        requestId = requestId,
        sourceAccountRef = "account-a",
        originGroupIdHex = "aa".repeat(32),
        payloads =
            listOf(
                ForwardMessagePayload.Text(
                    sourceGroupIdHex = "aa".repeat(32),
                    sourceMessageIdHex = "01".repeat(32),
                    text = "private forwarded text",
                    expiresAtSeconds = 987uL,
                ),
                ForwardMessagePayload.Media(
                    sourceGroupIdHex = "aa".repeat(32),
                    sourceMessageIdHex = "02".repeat(32),
                    caption = "private caption",
                    expiresAtSeconds = 1234uL,
                    attachments =
                        listOf(
                            ForwardAttachmentSource(0, reference("first.png")),
                            ForwardAttachmentSource(1, reference("second.png")),
                        ),
                ),
            ),
        destinationAccountRef = destination,
        selectedGroupIds = selected,
    )

    /** A cold inventory completes a wipe interrupted after native deletion while a surviving forward stays intact. */
    @Test
    fun interruptedAccountWipeReconcilesTheEncryptedForwardOnColdStart() =
        runTest {
            val owned = request(destination = "account-b")
            val survivor = request(destination = null, selected = emptyList())
            for (original in listOf(owned, survivor)) {
                assertTrue(store().save(original))
                // Native B is removed here; the process dies before its Android wipe callback.
                val reopened = ForwardRequestPersistence(this) { SerializedPendingForwardRequestStore(store()) }
                reopened.retainAccounts(setOf("account-a", "account-b")) { true }
                assertEquals(original, store().load())
                reopened.retainAccounts(setOf("account-a")) { false }
                assertEquals(original, store().load())
                reopened.retainAccounts(setOf("account-a")) { true }
                assertEquals(original.takeIf { it.destinationAccountRef == null }, store().load())
            }
        }

    /** A live picker writing its slot cannot open a second sheet when any account summary changes. */
    @Test
    fun livePickerIsNotRestoredAfterAnAccountUpdate() =
        runTest {
            val persistence = ForwardRequestPersistence(this) { SerializedPendingForwardRequestStore(store()) }
            val live = request()
            val first = ForwardPickerRestoration()
            val valid = { _: PendingForwardRequest -> RestoredForwardDisposition.Restore }
            first.refresh(persistence, true, valid) { error("nothing to discard") }
            assertTrue(store().save(live))
            first.refresh(persistence, true, valid) { error("live entry must stay intact") }
            assertNull(first.visible)
            assertEquals(live, store().load())
            val waiting = ForwardPickerRestoration()
            waiting.refresh(persistence, false, valid) { error("inventory not available") }
            persistence.openPickerIds.add(live.requestId)
            waiting.refresh(persistence, true, valid) { error("live picker already owns this entry") }
            assertNull(waiting.visible)
        }

    /** A removed or replaced entry closes its restored picker; a late picker write cannot resurrect it. */
    @Test
    fun restoredPickerClosesWhenItsBackingRequestDisappearsOrIsReplaced() =
        runTest {
            val serialized = SerializedPendingForwardRequestStore(store())
            val persistence = ForwardRequestPersistence(this) { serialized }
            val original = request()
            val replacement = request(requestId = "newer-forward")
            val valid = { _: PendingForwardRequest -> RestoredForwardDisposition.Restore }
            for (next in listOf(null, replacement)) {
                val restore = ForwardPickerRestoration()
                assertTrue(serialized.save(original))
                restore.refresh(persistence, true, valid) { error("account is signed in") }
                assertEquals(original, restore.visible)
                persistence.retainAccounts(setOf("account-a", "account-b")) { true }
                restore.refresh(persistence, true, valid) { error("failed wipe retained both owners") }
                assertEquals(original, restore.visible)
                persistence.removeForAccount("account-b")
                if (next != null) assertTrue(serialized.save(next))
                assertFalse(serialized.save(original, requireExistingId = true))
                restore.refresh(persistence, true, valid) { error("do not discard another request") }
                assertNull(restore.visible)
                assertEquals(next, serialized.load())
            }
        }

    /** A request round-trips across store recreation with identity, order and each source deadline intact. */
    @Test
    fun requestRoundTripsAcrossStoreRecreationPreservingIdentityAndOrder() {
        val request = request()
        assertTrue(store().save(request))
        val restored = store().load()
        assertEquals(request, restored)
        assertEquals(
            listOf("01".repeat(32), "02".repeat(32)),
            restored!!.payloads.map(ForwardMessagePayload::sourceMessageIdHex),
        )
        val media = restored.payloads[1] as ForwardMessagePayload.Media
        assertEquals(listOf(0, 1), media.attachments.map(ForwardAttachmentSource::attachmentIndex))
        assertEquals(listOf("first.png", "second.png"), media.attachments.map { it.reference?.fileName })
        assertEquals(listOf(987uL, 1234uL), restored.payloads.map(ForwardMessagePayload::expiresAtSeconds))
    }

    /** A text forward saved before text carried a source deadline still decodes, with no deadline (#6383). */
    @Test
    fun textStoredWithoutASourceDeadlineStillDecodes() {
        val text = request().payloads.first() as ForwardMessagePayload.Text
        val legacy =
            encodePendingForwardRequest(request().copy(payloads = listOf(text)))
                .decodeToString()
                .replace(Regex(""","?"expiresAtSeconds":"[^"]*""""), "")
                .encodeToByteArray()
        val restored = checkNotNull(decodePendingForwardRequest(legacy)).payloads.single()
        assertEquals(text.copy(expiresAtSeconds = null), restored)
    }

    /** A request stored before upload branch identity existed still decodes, with no identity. */
    @Test
    fun requestStoredWithoutBranchIdentityStillDecodes() {
        val legacy =
            encodePendingForwardRequest(request())
                .decodeToString()
                .replace(Regex(""","?"sourceEpochIdentity":"[^"]*""""), "")
                .encodeToByteArray()
        val restored = checkNotNull(decodePendingForwardRequest(legacy))
        val media = restored.payloads[1] as ForwardMessagePayload.Media
        assertEquals(listOf("first.png", "second.png"), media.attachments.map { it.reference?.fileName })
        assertEquals(listOf(null, null), media.attachments.map { it.reference?.sourceEpochIdentity })
    }

    /** No message text, caption, or account ref appears unencrypted on disk. */
    @Test
    fun plaintextNeverReachesDiskUnencrypted() {
        assertTrue(store().save(request()))
        val onDisk = dir.walkTopDown().filter(File::isFile).joinToString("") { it.readBytes().decodeToString() }
        assertFalse("private forwarded text" in onDisk)
        assertFalse("private caption" in onDisk)
        assertFalse("account-a" in onDisk)
    }

    /** Saving a second request replaces the first entirely. */
    @Test
    fun storeHoldsOnlyTheNewestUnresolvedRequest() {
        val store = store()
        assertTrue(store.save(request(requestId = "request-1")))
        assertTrue(store.save(request(requestId = "request-2", destination = null, selected = emptyList())))
        val restored = store.load()
        assertEquals("request-2", restored?.requestId)
        assertNull(restored?.destinationAccountRef)
        assertTrue(restored!!.selectedGroupIds.isEmpty())
    }

    /** Removal only deletes the entry whose id matches. */
    @Test
    fun removalIsIdMatchedSoAStaleDismisserCannotDeleteANewerRequest() {
        val store = store()
        assertTrue(store.save(request(requestId = "request-2")))
        store.remove("request-1")
        assertEquals("request-2", store.load()?.requestId)
        store.remove("request-2")
        assertNull(store.load())
    }

    /** Malformed decodes return null and invalid saves are refused. */
    @Test
    fun malformedAndBlankRequestsAreRejectedOrIgnored() {
        assertNull(decodePendingForwardRequest("not json".encodeToByteArray()))
        assertNull(decodePendingForwardRequest("""{"version":99}""".encodeToByteArray()))
        assertFalse(store().save(request().copy(requestId = "")))
        assertFalse(store().save(request().copy(payloads = emptyList())))
    }
}
