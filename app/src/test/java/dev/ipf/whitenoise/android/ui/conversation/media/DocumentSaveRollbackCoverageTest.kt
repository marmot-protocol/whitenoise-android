package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentSaveRollbackCoverageTest {
    @get:Rule val temporary = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val destination = Uri.parse("content://$FIXTURE_AUTHORITY/document/result.txt")
    private val payload = byteArrayOf(2, 4, 6, 8)
    private lateinit var source: File
    private lateinit var document: File
    private lateinit var provider: FixtureDocuments

    @Before
    fun setUp() {
        FixtureDocuments.directory = temporary.newFolder("documents")
        document = File(FixtureDocuments.directory, "result.txt").apply { writeBytes(byteArrayOf()) }
        provider = Robolectric.buildContentProvider(FixtureDocuments::class.java).create(FIXTURE_AUTHORITY).get()
        source = temporary.newFile("source.bin").apply { writeBytes(payload) }
    }

    @Test
    fun partialWriteFailureRestoresTheEmptyOutput() =
        runBlocking {
            val writeFailure = IOException("synthetic write failure")
            val sizesBeforeOpen = recordPartialWrite { throw writeFailure }

            val failure = runCatching { save() }.exceptionOrNull() as AttachmentSaveException

            assertEquals(AttachmentSaveStage.DOCUMENT_DESTINATION_WRITE, failure.stage)
            assertSame(writeFailure, failure.cause)
            assertEquals(listOf(0L, 1L), sizesBeforeOpen)
            assertArrayEquals(byteArrayOf(), document.readBytes())
            assertArrayEquals(payload, source.readBytes())
        }

    @Test
    fun ownerRevokedDuringCopyTruncatesTheOutputWhenItWasEmpty() =
        runBlocking {
            val ownerRetired = CancellationException("synthetic owner retirement")
            val failure = runCatching { save(ownerCheckAfterCopy(ownerRetired)) }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
            assertEquals(listOf("w", "wt"), provider.openModes)
            assertEquals(listOf(payload.size.toLong()), provider.sizesBeforeTruncation)
            assertArrayEquals(byteArrayOf(), document.readBytes())
        }

    @Test
    fun rollbackFailurePreservesTheSaveFailure() =
        runBlocking {
            val truncateFailure = UnsupportedOperationException("synthetic truncate failure")
            provider.truncateFailure = truncateFailure
            val ownerRetired = CancellationException("synthetic owner retirement")

            val failure = runCatching { save(ownerCheckAfterCopy(ownerRetired)) }.exceptionOrNull()

            assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
            val cleanup = ownerRetired.suppressed.single()
            assertSame(truncateFailure, generateSequence(cleanup) { it.cause }.last())
            assertEquals(listOf("w", "wt"), provider.openModes)
        }

    @Test
    fun cancellationDuringCopyRestoresTheEmptyOutput() =
        runBlocking {
            val largePayload = ByteArray(DEFAULT_BUFFER_SIZE + 1) { 42 }
            source.writeBytes(largePayload)
            lateinit var sizesBeforeOpen: List<Long>
            val job =
                launch {
                    val caller = currentCoroutineContext()
                    sizesBeforeOpen = recordPartialWrite { caller.cancel() }
                    save()
                }
            job.join()

            assertTrue(job.isCancelled)
            assertEquals(listOf(0L, 1L), sizesBeforeOpen)
            assertArrayEquals(byteArrayOf(), document.readBytes())
            assertArrayEquals(largePayload, source.readBytes())
        }

    @Test
    fun checksSourceOwnerBetweenWrites() =
        runBlocking {
            val largePayload = ByteArray(DEFAULT_BUFFER_SIZE + 1) { 42 }
            source.writeBytes(largePayload)
            val checkedSizes = mutableListOf<Long>()

            save { checkedSizes += document.length() }

            assertTrue(DEFAULT_BUFFER_SIZE.toLong() in checkedSizes)
            assertArrayEquals(largePayload, document.readBytes())
        }

    @Test
    fun cancellationBeforeCopyLeavesTheEmptyDestinationIntact() =
        runBlocking {
            var queries = 0
            provider.beforeQueryResult = { queries++ }
            val save =
                launch {
                    saveDocumentToChosenDestination(context, source, beforePublish = {}) {
                        currentCoroutineContext().cancel()
                        destination
                    }
                }
            save.join()

            assertTrue(save.isCancelled)
            assertEquals(0, queries)
            assertTrue(provider.openModes.isEmpty())
            assertArrayEquals(byteArrayOf(), document.readBytes())
        }

    @Test
    fun ownerRetiredDuringSizeQueryNeverOpensTheOutput() =
        runBlocking {
            var owned = true
            provider.reportSize = false
            provider.beforeQueryResult = { owned = false }
            val ownerRetired = CancellationException("synthetic owner retirement")

            val failure = runCatching { save { if (!owned) throw ownerRetired } }.exceptionOrNull()

            assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
            assertTrue(provider.openModes.isEmpty())
            assertArrayEquals(byteArrayOf(), document.readBytes())
        }

    @Test
    fun ownerRetiredDuringOpenClosesTheStreamWithoutWriting() =
        runBlocking {
            var owned = true
            var opens = 0
            var closed = false
            val output =
                object : ByteArrayOutputStream() {
                    override fun close() {
                        super.close()
                        closed = true
                    }
                }
            shadowOf(context.contentResolver).registerOutputStreamSupplier(destination) {
                opens++
                owned = false
                output
            }
            val ownerRetired = CancellationException("synthetic owner retirement")

            val failure = runCatching { save { if (!owned) throw ownerRetired } }.exceptionOrNull()

            assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
            assertTrue(closed)
            assertEquals(1, opens)
            assertEquals(0, output.size())
            assertArrayEquals(byteArrayOf(), document.readBytes())
        }

    @Test
    fun failureOpeningExistingDocumentLeavesItIntact() =
        runBlocking {
            val existing = byteArrayOf(32, 33)
            document.writeBytes(existing)
            val openFailure = IOException("synthetic open failure")
            var attempts = 0
            shadowOf(context.contentResolver).registerOutputStreamSupplier(destination) {
                attempts++
                throw openFailure
            }

            val failure = runCatching { save() }.exceptionOrNull() as AttachmentSaveException

            assertEquals(AttachmentSaveStage.DOCUMENT_DESTINATION_OPEN, failure.stage)
            assertSame(openFailure, failure.cause)
            assertEquals(1, attempts)
            assertArrayEquals(existing, document.readBytes())
        }

    @Test
    fun failureAfterOpenDoesNotClearContentsIfTheOriginalSizeWasNonzeroOrUnknown() =
        runBlocking {
            val ownerRetired = CancellationException("synthetic owner retirement")
            for (reportSize in listOf(true, false)) {
                document.writeBytes(byteArrayOf(32, 33))
                provider.reportSize = reportSize
                provider.openModes.clear()

                val failure = runCatching { save(ownerCheckAfterCopy(ownerRetired)) }.exceptionOrNull()

                assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
                // The normal write is all the provider saw. No rollback operation reopened or deleted the URI.
                assertEquals(listOf("w"), provider.openModes)
                assertArrayEquals(payload, document.readBytes())
            }
        }

    @Test
    fun nextSaveToTheSameUriSettlesAfterRollback() =
        runBlocking {
            val rollbackStarted = CompletableDeferred<Unit>()
            val nextQuery = CompletableDeferred<Unit>()
            val releaseRollback = CountDownLatch(1)
            provider.beforeQueryResult = {
                if (rollbackStarted.isCompleted) nextQuery.complete(Unit)
            }
            provider.beforeTruncate = {
                rollbackStarted.complete(Unit)
                check(releaseRollback.await(5, TimeUnit.SECONDS))
            }
            val nextPayload = byteArrayOf(32, 33)
            val nextSource = temporary.newFile("next-source.bin").apply { writeBytes(nextPayload) }
            val ownerRetired = CancellationException("synthetic owner retirement")
            val retiredSave = async { runCatching { save(ownerCheckAfterCopy(ownerRetired)) }.exceptionOrNull() }
            try {
                withTimeout(5_000) { rollbackStarted.await() }
                val nextSave =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        saveDocumentToChosenDestination(context, nextSource, beforePublish = {}) { destination }
                    }
                assertNull(withTimeoutOrNull(100) { nextQuery.await() })
                releaseRollback.countDown()
                nextSave.await()

                assertSame(ownerRetired, generateSequence(retiredSave.await()) { it.cause }.last())
                assertEquals(listOf("w", "wt", "w"), provider.openModes)
                assertArrayEquals(nextPayload, document.readBytes())
            } finally {
                releaseRollback.countDown()
            }
        }

    private fun ownerCheckAfterCopy(failure: CancellationException): () -> Unit =
        {
            if (document.length() == payload.size.toLong()) throw failure
        }

    private suspend fun save(beforePublish: () -> Unit = {}) =
        saveDocumentToChosenDestination(
            context = context,
            source = source,
            beforePublish = beforePublish,
            selectDestination = { destination },
        )

    /** The first stream writes one byte. The reopening records the partial size before it truncates. */
    private fun recordPartialWrite(afterWrite: () -> Unit): List<Long> {
        val sizesBeforeOpen = mutableListOf<Long>()
        var closed = false
        shadowOf(context.contentResolver).registerOutputStreamSupplier(destination) {
            sizesBeforeOpen += document.length()
            if (sizesBeforeOpen.size == 1) {
                object : FilterOutputStream(document.outputStream()) {
                    override fun write(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ) {
                        out.write(buffer, offset, minOf(length, 1))
                        afterWrite()
                    }

                    override fun close() {
                        super.close()
                        closed = true
                    }
                }
            } else {
                check(closed)
                document.outputStream()
            }
        }
        return sizesBeforeOpen
    }

    private companion object {
        const val FIXTURE_AUTHORITY = "dev.ipf.whitenoise.android.test.rollback"
    }
}
