package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class AttachmentPlaintextResolverTest {
    @Test
    fun nativeLeaseBypassesAcquisitionAndRemainsCallerOwned() =
        runTest {
            val (file, lease) = tempLease("native-retained", byteArrayOf(3, 4))
            val events = mutableListOf<String>()
            val source =
                resolve(
                    loadMemory = {
                        events += "memory"
                        null
                    },
                    loadDisk = { _, onAcquired ->
                        events += "disk"
                        null.also(onAcquired)
                    },
                    cacheMemory = { error("leases must not be copied into memory") },
                    clearInteractiveIntent = { events += "clear" },
                    loadMiss = { error("retained reads must not join or promote network work") },
                    loadNative = {
                        events += "native"
                        lease
                    },
                )
            assertSame(lease, source)
            assertEquals(listOf("memory", "disk", "native", "clear"), events)
            assertTrue(file.exists())
            source.close()
            assertFalse(file.exists())
        }

    @Test
    fun preferredNativeLeaseSkipsPendingHostPublication() =
        runTest {
            val (file, lease) = tempLease("outgoing-retained")
            val source =
                resolve(
                    loadDisk = { _, _ -> error("must not wait for the outgoing host copy") },
                    cacheMemory = { error("leases must remain streamed") },
                    loadMiss = { error("retained data must not download") },
                    loadNative = { lease },
                    preferNative = true,
                )
            assertSame(lease, source)
            source.close()
            assertFalse(file.exists())
        }

    @Test
    fun preferredNativeMissWaitsForHostPublication() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val expected = byteArrayOf(4, 5)
            var nativeProbes = 0
            val read =
                async {
                    resolve(
                        loadDisk = { _, acquired ->
                            entered.complete(Unit)
                            release.await()
                            AttachmentPlaintext.Bytes(expected).also(acquired)
                        },
                        loadMiss = { error("pending outgoing data must not download") },
                        loadNative = {
                            nativeProbes++
                            null
                        },
                        preferNative = true,
                    )
                }
            entered.await()
            assertFalse(read.isCompleted)
            release.complete(Unit)
            assertArrayEquals(expected, (read.await() as AttachmentPlaintext.Bytes).bytes)
            assertEquals(1, nativeProbes)
        }

    @Test
    fun nativeMaterializationFailureNeverAcquiresOrClearsIntent() =
        runTest {
            val failure = IOException("local preparation failed")
            val thrown =
                runCatching {
                    resolve(
                        clearInteractiveIntent = { error("failed local reads preserve intent") },
                        loadMiss = { error("failed local reads must not download") },
                        loadNative = { throw failure },
                    )
                }.exceptionOrNull()
            assertSame(failure, thrown)
        }

    @Test
    fun nativeLeaseBookkeepingFailureDeletesPlaintext() =
        runTest {
            val (file, lease) = tempLease("native-retained")
            val failure = CancellationException("caller detached")
            val thrown =
                runCatching {
                    resolve(
                        clearInteractiveIntent = { throw failure },
                        loadMiss = { error("native hit must not download") },
                        loadNative = { lease },
                    )
                }.exceptionOrNull()
            assertSame(failure, thrown)
            assertFalse(file.exists())
        }

    @Test
    fun failedNativeMaterializationPreservesInteractiveIntent() =
        runTest {
            var cleared = false
            val request = MediaDownloadIntegrationFixture.qualifiedRequest()
            val failure =
                runCatching {
                    materializeAttachmentAcquisition(
                        AttachmentAcquisitionOutcome.NativeRetained(request),
                        openNative = { null },
                        afterSuccess = { cleared = true },
                    )
                }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(cleared)
        }

    @Test
    fun memoryHitSkipsDiskMissAndRepromotionButClearsInteractiveIntent() =
        runTest {
            val expected = byteArrayOf(1, 9)
            var promoted = false
            var cleared = false
            val resolved =
                resolve(
                    loadMemory = { expected },
                    loadDisk = { _, _ -> error("disk must not run") },
                    cacheMemory = { promoted = true },
                    clearInteractiveIntent = { cleared = true },
                )
            assertFalse(promoted)
            assertTrue(cleared)
            assertArrayEquals(expected, (resolved as AttachmentPlaintext.Bytes).bytes)
        }

    @Test
    fun smallDiskBytesArePromotedAndClearInteractiveIntent() =
        runTest {
            val expected = byteArrayOf(7, 8)
            var promoted: ByteArray? = null
            var cleared = false
            val resolved =
                resolve(
                    loadDisk = { _, onAcquired -> AttachmentPlaintext.Bytes(expected).also(onAcquired) },
                    cacheMemory = { promoted = it },
                    clearInteractiveIntent = { cleared = true },
                )
            assertArrayEquals(expected, promoted)
            assertTrue(cleared)
            assertArrayEquals(expected, (resolved as AttachmentPlaintext.Bytes).bytes)
        }

    @Test
    fun diskLeaseIsReturnedWithoutByteArrayPromotion() =
        runTest {
            val (file, lease) = tempLease("attachment-plaintext", byteArrayOf(1, 2, 3))
            var cached = false
            var cleared = false
            val resolved =
                resolve(
                    loadDisk = { _, onAcquired -> lease.also(onAcquired) },
                    cacheMemory = { cached = true },
                    clearInteractiveIntent = { cleared = true },
                )
            assertSame(lease, resolved)
            assertFalse(cached)
            assertTrue(cleared)
            assertTrue(file.exists())
            resolved.close()
            assertFalse(file.exists())
        }

    @Test
    fun postLoadFailureClosesPendingLease() =
        runTest {
            val (file, lease) = tempLease("attachment-plaintext")
            val failure = IllegalStateException("post-load bookkeeping failed")
            val thrown =
                runCatching {
                    resolve(
                        loadDisk = { _, onAcquired -> lease.also(onAcquired) },
                        clearInteractiveIntent = { throw failure },
                    )
                }.exceptionOrNull()
            assertSame(failure, thrown)
            assertFalse(file.exists())
        }

    @Test
    fun cancelledDiskHandoffClosesAcquiredLease() =
        runTest {
            val (file, lease) = tempLease("attachment-plaintext")
            val thrown =
                runCatching {
                    resolve(
                        loadDisk = { _, onAcquired ->
                            onAcquired(lease)
                            throw CancellationException("cancelled during handoff")
                        },
                    )
                }.exceptionOrNull()
            assertTrue(thrown is CancellationException)
            assertFalse(file.exists())
        }

    @Test
    fun missIsWrappedAsBoundedBytes() =
        runTest {
            val expected = byteArrayOf(4, 5, 6)
            var cleared = false
            val resolved =
                resolve(
                    clearInteractiveIntent = { cleared = true },
                    loadMiss = { AttachmentPlaintext.Bytes(expected) },
                )
            assertTrue(resolved is AttachmentPlaintext.Bytes)
            assertArrayEquals(expected, (resolved as AttachmentPlaintext.Bytes).bytes)
            assertFalse(cleared)
        }

    private fun tempLease(
        prefix: String,
        bytes: ByteArray? = null,
    ): Pair<File, AttachmentPlaintext.Lease> {
        val file = File.createTempFile(prefix, ".lease").apply { if (bytes != null) writeBytes(bytes) }
        return file to AttachmentPlaintext.Lease(DiskByteCacheLease(file))
    }

    private suspend fun resolve(
        loadMemory: () -> ByteArray? = { null },
        loadDisk: suspend (() -> Unit, (AttachmentPlaintext?) -> Unit) -> AttachmentPlaintext? = { _, onAcquired ->
            null.also(onAcquired)
        },
        cacheMemory: (ByteArray) -> Unit = {},
        clearInteractiveIntent: () -> Unit = {},
        loadMiss: suspend () -> AttachmentPlaintext = { error("cache miss must not run") },
        loadNative: suspend () -> AttachmentPlaintext? = { null },
        preferNative: Boolean = false,
    ): AttachmentPlaintext =
        resolveAttachmentPlaintext(
            loadMemory = loadMemory,
            loadDisk = loadDisk,
            cacheMemory = cacheMemory,
            clearInteractiveIntent = clearInteractiveIntent,
            loadMiss = loadMiss,
            loadNative = loadNative,
            preferNative = preferNative,
        )
}
