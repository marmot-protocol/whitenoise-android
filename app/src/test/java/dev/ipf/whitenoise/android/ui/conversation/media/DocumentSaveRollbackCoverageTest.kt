package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException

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
            val failure = runCatching { save(ownerCheckAfterOpen(ownerRetired)) }.exceptionOrNull()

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

            val failure = runCatching { save(ownerCheckAfterOpen(ownerRetired)) }.exceptionOrNull()

            assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
            val cleanup = ownerRetired.suppressed.single()
            assertSame(truncateFailure, generateSequence(cleanup) { it.cause }.last())
            assertEquals(listOf("w", "wt"), provider.openModes)
        }

    @Test
    fun cancellationDuringCopyRestoresTheEmptyOutput() =
        runBlocking {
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
            assertArrayEquals(payload, source.readBytes())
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
            document.writeBytes(byteArrayOf(32, 33))
            val ownerRetired = CancellationException("synthetic owner retirement")
            for (reportSize in listOf(true, false)) {
                provider.reportSize = reportSize
                provider.openModes.clear()

                val failure = runCatching { save(ownerCheckAfterOpen(ownerRetired)) }.exceptionOrNull()

                assertSame(ownerRetired, generateSequence(failure) { it.cause }.last())
                // The normal write is all the provider saw. No rollback operation reopened or deleted the URI.
                assertEquals(listOf("w"), provider.openModes)
                assertArrayEquals(payload, document.readBytes())
            }
        }

    private fun ownerCheckAfterOpen(failure: CancellationException): () -> Unit =
        { if (provider.openModes.isNotEmpty()) throw failure }

    private suspend fun save(beforePublish: () -> Unit = {}) =
        saveDocumentToChosenDestination(context, source, beforePublish) { destination }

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
