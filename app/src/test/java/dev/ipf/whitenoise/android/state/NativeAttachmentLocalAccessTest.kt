package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.toByteArrayWithin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class NativeAttachmentLocalAccessTest {
    /** Directory, query, and streaming work leave a caller-confined UI dispatcher. */
    @Test
    fun `open confines native materialization to io`() =
        runBlocking {
            val caller = Executors.newSingleThreadExecutor { task -> Thread(task, "native-access-caller") }
            val callerDispatcher = caller.asCoroutineDispatcher()
            try {
                val observedThreads = mutableListOf<String>()
                withContext(callerDispatcher) {
                    NativeAttachmentLocalAccess(
                        cacheRoot = temporaryRoot(),
                        queryAssets = {
                            observedThreads += Thread.currentThread().name
                            listOf(localAssetFixture("empty", 0u))
                        },
                        readAsset = { _, _, _ ->
                            observedThreads += Thread.currentThread().name
                            AttachmentLocalBytesFfi(true, byteArrayOf())
                        },
                    ).open(listOf(target())).single()?.close()
                }

                assertTrue(observedThreads.isNotEmpty())
                assertTrue(observedThreads.none { it == "native-access-caller" })
            } finally {
                callerDispatcher.close()
                caller.shutdownNow()
            }
        }

    /** Neither a retained hit nor a completed acquisition can expose a native asset with no verdict. */
    @Test
    fun readableAssetWithoutVerificationIsRejectedBeforeReading() =
        runTest {
            val access =
                NativeAttachmentLocalAccess(
                    cacheRoot = temporaryRoot(),
                    queryAssets = { listOf(localAssetFixture("unverified", 8u, verification = null)) },
                    readAsset = { _, _, _ -> error("no read before verification") },
                )
            val failure = runCatching { access.open(listOf(target())) }.exceptionOrNull()
            assertTrue(failure is IOException)
        }

    /** Native targets never substitute a display ID for their source ID. */
    @Test
    fun `target preserves display id source id and original album index`() {
        val target = NativeAttachmentTarget(DISPLAY_ID, SOURCE_ID, 7)

        val ffi = target.toFfi()

        assertEquals(DISPLAY_ID, ffi.messageIdHex)
        assertEquals(SOURCE_ID, ffi.sourceMessageIdHex)
        assertEquals(7u, ffi.attachmentIndex)
    }

    /** Large retained assets stream through bounded reads and closeable leases. */
    @Test
    fun `reader uses bounded chunks and deletes lease when closed`() =
        runTest {
            val root = temporaryRoot()
            val bytes = ByteArray(NATIVE_ATTACHMENT_READ_CHUNK_BYTES * 2 + 17) { (it % 251).toByte() }
            val limits = mutableListOf<UInt>()
            val source =
                NativeAttachmentLocalAccess(
                    cacheRoot = root,
                    queryAssets = { listOf(localAssetFixture("opaque", bytes.size.toULong())) },
                    readAsset = { _, offset, limit ->
                        limits += limit
                        val start = offset.toInt()
                        AttachmentLocalBytesFfi(
                            available = true,
                            bytes = bytes.copyOfRange(start, minOf(start + limit.toInt(), bytes.size)),
                        )
                    },
                ).open(listOf(target())).single()

            requireNotNull(source)
            assertEquals(verifiedTestPhoto(), source.verification)
            val output = ByteArrayOutputStream()
            source.copyTo(output)
            assertArrayEquals(bytes, output.toByteArray())
            assertTrue(limits.all { it in 1u..1_048_576u })
            assertEquals(listOf(1_048_576u, 1_048_576u, 17u), limits)
            val leaseFile = checkNotNull(source.leaseFileForTesting())
            assertTrue(leaseFile.isFile)
            source.close()
            assertFalse(leaseFile.exists())
            root.deleteRecursively()
        }

    /** A zero-length retained asset is represented by a valid empty lease. */
    @Test
    fun `available empty chunk is eof including zero byte attachment`() =
        runTest {
            val source =
                NativeAttachmentLocalAccess(
                    cacheRoot = temporaryRoot(),
                    queryAssets = { listOf(localAssetFixture("empty", 0u)) },
                    readAsset = { _, _, _ -> AttachmentLocalBytesFfi(true, byteArrayOf()) },
                ).open(listOf(target())).single()

            requireNotNull(source)
            assertEquals(0L, source.size)
            source.close()
        }

    /** An unavailable later chunk deletes every byte of the partial lease. */
    @Test
    fun `unavailable chunk invalidates and removes partial file`() =
        runTest {
            val root = temporaryRoot()
            var reads = 0
            val result =
                NativeAttachmentLocalAccess(
                    cacheRoot = root,
                    queryAssets = { listOf(localAssetFixture("opaque", 8u)) },
                    readAsset = { _, _, _ ->
                        reads++
                        if (reads == 1) {
                            AttachmentLocalBytesFfi(true, byteArrayOf(1, 2, 3, 4))
                        } else {
                            AttachmentLocalBytesFfi(false, byteArrayOf())
                        }
                    },
                ).open(listOf(target())).single()

            assertNull(result)
            assertTrue(File(root, "native_attachment_leases").listFiles().orEmpty().isEmpty())
            root.deleteRecursively()
        }

    /** A same-process sign-out wipe recreates the previously prepared lease root safely. */
    @Test
    fun `removed prepared directory is recreated before the next lease`() =
        runTest {
            val root = temporaryRoot()
            val access =
                NativeAttachmentLocalAccess(
                    cacheRoot = root,
                    queryAssets = { listOf(localAssetFixture("empty", 0u)) },
                    readAsset = { _, _, _ -> AttachmentLocalBytesFfi(true, byteArrayOf()) },
                )
            access.open(listOf(target())).single()?.close()
            val directory = File(root, "native_attachment_leases")
            assertTrue(directory.deleteRecursively())

            access.open(listOf(target())).single()?.close()

            assertTrue(directory.isDirectory)
            root.deleteRecursively()
        }

    /** A file that is not retained still frees what a crashed copy left, before its download can need the space. */
    @Test
    fun `orphaned leases are removed when the asset is not retained`() =
        runTest {
            val root = temporaryRoot()
            val directory = File(root, "native_attachment_leases").apply { mkdirs() }
            val orphan = File(directory, "lease-orphan.tmp").apply { writeText("left by a crashed copy") }
            try {
                val access =
                    NativeAttachmentLocalAccess(
                        cacheRoot = root,
                        queryAssets = { listOf(localAssetFixture("missing", 0u).copy(reference = null)) },
                        readAsset = { _, _, _ -> error("nothing is retained") },
                    )

                assertNull(access.open(listOf(target()), maxBytes = BUDGET_BYTES).single())

                assertFalse("the crashed copy still uses storage", orphan.exists())
            } finally {
                root.deleteRecursively()
            }
        }

    /** A disk too full for the lease directory still answers that a file is missing, so its download can start. */
    @Test
    fun `missing asset is a miss when the lease directory cannot be created`() =
        runTest {
            val root = temporaryRoot()
            val blocked = File(root, "not-a-directory").apply { writeText("") }
            try {
                val access =
                    NativeAttachmentLocalAccess(
                        cacheRoot = blocked,
                        queryAssets = { listOf(localAssetFixture("missing", 0u).copy(reference = null)) },
                        readAsset = { _, _, _ -> error("nothing is retained") },
                    )

                assertNull(access.open(listOf(target())).single())
            } finally {
                root.deleteRecursively()
            }
        }

    /** Cancellation at a 1 MiB read boundary removes the incomplete lease before it can be opened. */
    @Test
    fun `cancelled bounded read deletes partial lease`() =
        runTest {
            val root = temporaryRoot()
            var reads = 0
            try {
                NativeAttachmentLocalAccess(
                    cacheRoot = root,
                    queryAssets = { listOf(localAssetFixture("opaque", 2_097_152u)) },
                    readAsset = { _, _, limit ->
                        reads++
                        if (reads > 1) throw CancellationException("fixture cancelled")
                        AttachmentLocalBytesFfi(true, ByteArray(limit.toInt()))
                    },
                ).open(listOf(target()))
                error("cancelled read escaped")
            } catch (_: CancellationException) {
                assertEquals(2, reads)
                assertTrue(File(root, "native_attachment_leases").listFiles().orEmpty().isEmpty())
            } finally {
                root.deleteRecursively()
            }
        }

    /** An asset declaring more than the read budget is refused from its declaration, with no chunk read or file. */
    @Test
    fun `asset declaring more than the budget is refused without a read or lease file`() =
        runTest {
            val root = temporaryRoot()
            var reads = 0
            try {
                val source =
                    NativeAttachmentLocalAccess(
                        cacheRoot = root,
                        queryAssets = { listOf(localAssetFixture("opaque", BUDGET_BYTES.toULong() + 1u)) },
                        readAsset = { _, _, limit ->
                            reads++
                            AttachmentLocalBytesFfi(true, ByteArray(limit.toInt()))
                        },
                    ).open(listOf(target()), maxBytes = BUDGET_BYTES).single()

                assertEquals(0, reads)
                assertTrue(File(root, "native_attachment_leases").listFiles().orEmpty().isEmpty())
                requireNotNull(source)
                assertNull(source.leaseFileForTesting())
                assertEquals(BUDGET_BYTES + 1, source.size)
                val failure =
                    assertThrows(AttachmentTooLargeToPresentException::class.java) {
                        source.toByteArrayWithin(BUDGET_BYTES)
                    }
                assertEquals(BUDGET_BYTES, failure.limitBytes)
                assertEquals(BUDGET_BYTES + 1, failure.declaredBytes)
                assertThrows(AttachmentTooLargeToPresentException::class.java) {
                    source.copyTo(ByteArrayOutputStream())
                }
                source.close()
            } finally {
                root.deleteRecursively()
            }
        }

    /** A disk too full for the lease directory cannot turn a too-large answer into a storage failure. */
    @Test
    fun `asset over the budget is refused when the lease directory cannot be created`() =
        runTest {
            val root = temporaryRoot()
            val blocked = File(root, "not-a-directory").apply { writeText("") }
            try {
                val access =
                    NativeAttachmentLocalAccess(
                        cacheRoot = blocked,
                        queryAssets = { listOf(localAssetFixture("opaque", BUDGET_BYTES.toULong() + 1u)) },
                        readAsset = { _, _, _ -> error("the body must not be read") },
                    )

                val source = access.open(listOf(target()), maxBytes = BUDGET_BYTES).single()

                assertTrue("expected a too-large answer, got $source", source is AttachmentPlaintext.Oversized)
                assertThrows(IllegalStateException::class.java) { runBlocking { access.open(listOf(target())) } }
            } finally {
                root.deleteRecursively()
            }
        }

    /** The budget is inclusive: an asset declaring exactly the budget is materialized whole into a lease. */
    @Test
    fun `asset declaring exactly the budget is materialized`() =
        runTest {
            val root = temporaryRoot()
            val bytes = ByteArray(BUDGET_BYTES.toInt()) { (it % 97).toByte() }
            try {
                val source =
                    NativeAttachmentLocalAccess(
                        cacheRoot = root,
                        queryAssets = { listOf(localAssetFixture("opaque", bytes.size.toULong())) },
                        readAsset = { _, offset, limit ->
                            val start = offset.toInt()
                            AttachmentLocalBytesFfi(true, bytes.copyOfRange(start, start + limit.toInt()))
                        },
                    ).open(listOf(target()), maxBytes = BUDGET_BYTES).single()

                requireNotNull(source)
                assertTrue(checkNotNull(source.leaseFileForTesting()).isFile)
                assertArrayEquals(bytes, source.toByteArrayWithin(BUDGET_BYTES))
                source.close()
            } finally {
                root.deleteRecursively()
            }
        }

    /** A budget never relaxes the streaming check, so a source that streams past its declaration is still refused. */
    @Test
    fun `asset streaming past a declaration within the budget is still refused`() =
        runTest {
            val root = temporaryRoot()
            try {
                val failure =
                    runCatching {
                        NativeAttachmentLocalAccess(
                            cacheRoot = root,
                            queryAssets = { listOf(localAssetFixture("opaque", 4u)) },
                            readAsset = { _, _, _ -> AttachmentLocalBytesFfi(true, ByteArray(8)) },
                        ).open(listOf(target()), maxBytes = BUDGET_BYTES)
                    }.exceptionOrNull()

                assertTrue("expected a streaming refusal, got $failure", failure is IOException)
                assertTrue(File(root, "native_attachment_leases").listFiles().orEmpty().isEmpty())
            } finally {
                root.deleteRecursively()
            }
        }

    /** Native local-access batches enforce the MarmotKit request bound. */
    @Test(expected = IllegalArgumentException::class)
    fun `query batches are capped at sixty four`() =
        runTest {
            NativeAttachmentLocalAccess(
                cacheRoot = temporaryRoot(),
                queryAssets = { emptyList() },
                readAsset = { _, _, _ -> error("unused") },
            ).open(List(65) { target(index = it) })
        }

    /** Builds an exact native target for one authored attachment slot. */
    private fun target(index: Int = 0) = NativeAttachmentTarget(DISPLAY_ID, SOURCE_ID, index)

    /** Creates an isolated lease root for one local-access scenario. */
    private fun temporaryRoot(): File =
        File(
            System.getProperty("java.io.tmpdir"),
            "native-attachment-${System.nanoTime()}",
        ).apply { mkdirs() }

    private companion object {
        val DISPLAY_ID = "11".repeat(32)
        val SOURCE_ID = "22".repeat(32)
        const val BUDGET_BYTES = 4096L
    }
}
