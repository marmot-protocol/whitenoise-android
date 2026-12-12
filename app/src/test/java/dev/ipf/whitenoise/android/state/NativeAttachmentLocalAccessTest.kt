package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.toByteArrayWithin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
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
    @Test
    fun `open confines native materialization to io`() =
        runBlocking {
            val caller = Executors.newSingleThreadExecutor { task -> Thread(task, "native-access-caller") }
            val callerDispatcher = caller.asCoroutineDispatcher()
            try {
                withMediaSendLeaseRoot { root ->
                    val observedThreads = mutableListOf<String>()
                    withContext(callerDispatcher) {
                        localAccess(
                            root = root,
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
                }
            } finally {
                callerDispatcher.close()
                caller.shutdownNow()
            }
        }

    /** Neither a retained hit nor a completed acquisition can expose a native asset with no verdict. */
    @Test
    fun readableAssetWithoutVerificationIsRejectedBeforeReading() =
        runLeaseTest { root ->
            val access =
                localAccess(
                    root,
                    queryAssets = { listOf(localAssetFixture("unverified", 8u, verification = null)) },
                    readAsset = { _, _, _ -> error("no read before verification") },
                )
            val failure = runCatching { access.open(listOf(target())) }.exceptionOrNull()
            assertTrue(failure is IOException)
        }

    @Test
    fun `target preserves display id source id and original album index`() {
        val ffi = NativeAttachmentTarget(DISPLAY_ID, SOURCE_ID, 7).toFfi()
        assertEquals(DISPLAY_ID, ffi.messageIdHex)
        assertEquals(SOURCE_ID, ffi.sourceMessageIdHex)
        assertEquals(7u, ffi.attachmentIndex)
    }

    @Test
    fun `reader uses bounded chunks and deletes lease when closed`() =
        runLeaseTest { root ->
            val bytes = ByteArray(NATIVE_ATTACHMENT_READ_CHUNK_BYTES * 2 + 17) { (it % 251).toByte() }
            val limits = mutableListOf<UInt>()
            val source =
                requireNotNull(
                    openSingle(root, bytes.size.toULong()) { _, offset, limit ->
                        limits += limit
                        val start = offset.toInt()
                        val end = minOf(start + limit.toInt(), bytes.size)
                        AttachmentLocalBytesFfi(true, bytes.copyOfRange(start, end))
                    },
                )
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
        }

    @Test
    fun `available empty chunk is eof including zero byte attachment`() =
        runLeaseTest { root ->
            val source = requireNotNull(openSingle(root))
            assertEquals(0L, source.size)
            source.close()
        }

    @Test
    fun `unavailable chunk invalidates and removes partial file`() =
        runLeaseTest { root ->
            var reads = 0
            val result =
                openSingle(root, declaredBytes = 8u) { _, _, _ ->
                    if (++reads == 1) {
                        AttachmentLocalBytesFfi(true, byteArrayOf(1, 2, 3, 4))
                    } else {
                        AttachmentLocalBytesFfi(false, byteArrayOf())
                    }
                }
            assertNull(result)
            assertLeaseDirEmpty(root)
        }

    @Test
    fun `removed prepared directory is recreated before the next lease`() =
        runLeaseTest { root ->
            val access = localAccess(root)
            access.open(listOf(target())).single()?.close()
            val directory = leaseDir(root)
            assertTrue(directory.deleteRecursively())
            access.open(listOf(target())).single()?.close()
            assertTrue(directory.isDirectory)
        }

    @Test
    fun `cancelled bounded read deletes partial lease`() =
        runLeaseTest { root ->
            var reads = 0
            try {
                openSingle(root, declaredBytes = 2_097_152u) { _, _, limit ->
                    if (++reads > 1) throw CancellationException("fixture cancelled")
                    AttachmentLocalBytesFfi(true, ByteArray(limit.toInt()))
                }
                error("cancelled read escaped")
            } catch (_: CancellationException) {
                assertEquals(2, reads)
                assertLeaseDirEmpty(root)
            }
        }

    @Test
    fun `asset declaring more than the budget is refused without a read or lease file`() =
        runLeaseTest { root ->
            var reads = 0
            val source =
                requireNotNull(
                    openSingle(root, BUDGET_BYTES.toULong() + 1u, BUDGET_BYTES) { _, _, limit ->
                        reads++
                        AttachmentLocalBytesFfi(true, ByteArray(limit.toInt()))
                    },
                )
            assertEquals(0, reads)
            assertLeaseDirEmpty(root)
            assertNull(source.leaseFileForTesting())
            assertEquals(BUDGET_BYTES + 1, source.size)
            val failure =
                assertThrows(AttachmentTooLargeToPresentException::class.java) {
                    source.toByteArrayWithin(BUDGET_BYTES)
                }
            assertEquals(BUDGET_BYTES, failure.limitBytes)
            assertEquals(BUDGET_BYTES + 1, failure.declaredBytes)
            assertThrows(AttachmentTooLargeToPresentException::class.java) { source.copyTo(ByteArrayOutputStream()) }
            source.close()
        }

    @Test
    fun `asset declaring exactly the budget is materialized`() =
        runLeaseTest { root ->
            val bytes = ByteArray(BUDGET_BYTES.toInt()) { (it % 97).toByte() }
            val source =
                requireNotNull(
                    openSingle(root, bytes.size.toULong(), BUDGET_BYTES) { _, offset, limit ->
                        val start = offset.toInt()
                        AttachmentLocalBytesFfi(true, bytes.copyOfRange(start, start + limit.toInt()))
                    },
                )
            assertTrue(checkNotNull(source.leaseFileForTesting()).isFile)
            assertArrayEquals(bytes, source.toByteArrayWithin(BUDGET_BYTES))
            source.close()
        }

    @Test
    fun `asset streaming past a declaration within the budget is still refused`() =
        runLeaseTest { root ->
            val failure =
                runCatching {
                    openSingle(root, declaredBytes = 4u, maxBytes = BUDGET_BYTES) { _, _, _ ->
                        AttachmentLocalBytesFfi(true, ByteArray(8))
                    }
                }.exceptionOrNull()
            assertTrue("expected a streaming refusal, got $failure", failure is IOException)
            assertLeaseDirEmpty(root)
        }

    @Test(expected = IllegalArgumentException::class)
    fun `query batches are capped at sixty four`() =
        runLeaseTest { root ->
            localAccess(root, queryAssets = { emptyList() }, readAsset = { _, _, _ -> error("unused") })
                .open(List(65) { target(index = it) })
        }

    private fun runLeaseTest(block: suspend TestScope.(File) -> Unit) = runTest { withMediaSendLeaseRoot { block(it) } }

    private fun localAccess(
        root: File,
        declaredBytes: ULong = 0u,
        queryAssets: (suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>)? = null,
        readAsset: suspend (String, ULong, UInt) -> AttachmentLocalBytesFfi = { _, _, _ -> EMPTY_BYTES },
    ): NativeAttachmentLocalAccess {
        val assetRef = if (declaredBytes == 0uL) "empty" else "opaque"
        val query = queryAssets ?: { listOf(localAssetFixture(assetRef, declaredBytes)) }
        return NativeAttachmentLocalAccess(root, query, readAsset)
    }

    private suspend fun openSingle(
        root: File,
        declaredBytes: ULong = 0u,
        maxBytes: Long? = null,
        readAsset: suspend (String, ULong, UInt) -> AttachmentLocalBytesFfi = { _, _, _ -> EMPTY_BYTES },
    ) = localAccess(root, declaredBytes, readAsset = readAsset).open(listOf(target()), maxBytes).single()

    private fun target(index: Int = 0) = NativeAttachmentTarget(DISPLAY_ID, SOURCE_ID, index)

    private fun leaseDir(root: File) = File(root, "native_attachment_leases")

    private fun assertLeaseDirEmpty(root: File) = assertTrue(leaseDir(root).listFiles().orEmpty().isEmpty())

    private companion object {
        val DISPLAY_ID = "11".repeat(32)
        val SOURCE_ID = "22".repeat(32)
        val EMPTY_BYTES = AttachmentLocalBytesFfi(true, byteArrayOf())
        const val BUDGET_BYTES = 4096L
    }
}
