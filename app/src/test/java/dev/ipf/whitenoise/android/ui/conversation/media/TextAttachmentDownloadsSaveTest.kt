package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the text reader's Save through the real Downloads publisher while its copy is held part-way, so a change of
 * owner or a cancellation lands after the pending entry exists and before it is published.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextAttachmentDownloadsSaveTest {
    private lateinit var outputFile: File
    private lateinit var source: File
    private lateinit var provider: RecordingMediaProvider
    private val pickerCalls = AtomicInteger()

    @Before
    fun setUp() {
        outputFile = File.createTempFile("text-save", ".bin")
        source = File.createTempFile("materialized-text", ".txt").apply { writeBytes(PAYLOAD) }
        provider = RecordingMediaProvider(outputFile, context().contentResolver)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    @After
    fun tearDown() {
        ShadowContentResolver.reset()
        outputFile.delete()
        source.delete()
    }

    /** A reader closed while its file is being written removes the pending entry and never opens the picker. */
    @Test
    fun ownerLostDuringTheCopyDeletesThePendingEntryWithoutPicker() {
        var current = true

        val failure = saveWhileWriting(isCurrent = { current }) { current = false }

        assertTrue(failure is CancellationException)
        assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, provider.insertedCollection)
        assertEquals(1, provider.insertedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertNull("the entry must never be published", provider.updatedValues)
        assertEquals(1, provider.deleteCount)
        assertEquals(0, pickerCalls.get())
    }

    /** Cancelling the save while it writes removes the pending entry instead of publishing it. */
    @Test
    fun cancellationDuringTheCopyDeletesThePendingEntryWithoutPicker() {
        val failure = saveWhileWriting(isCurrent = { true }) { save -> save.cancel() }

        assertTrue(failure is CancellationException)
        assertNull("the entry must never be published", provider.updatedValues)
        assertEquals(1, provider.deleteCount)
        assertEquals(0, pickerCalls.get())
    }

    /** A save whose reader stays open publishes the whole file. */
    @Test
    fun currentOwnerPublishesTheWrittenEntry() {
        val failure = saveWhileWriting(isCurrent = { true }) {}

        assertNull(failure)
        assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deleteCount)
        assertEquals(0, pickerCalls.get())
        assertArrayEquals(PAYLOAD, outputFile.readBytes())
    }

    /** Starts the reader's Save, runs [whileWriting] once the copy is inside its first write, then lets it finish. */
    private fun saveWhileWriting(
        isCurrent: () -> Boolean,
        whileWriting: (Job) -> Unit,
    ): Throwable? =
        runBlocking {
            val barrier = MediaStoreWriteBarrier()
            provider.onWrite = barrier::hold
            var failure: Throwable? = null
            val save =
                launch(Dispatchers.Default) {
                    failure =
                        runCatching {
                            saveOwnedTextAttachment(
                                isCurrent = isCurrent,
                                materialize = { source },
                                publish = { file, beforePublish ->
                                    val saved =
                                        saveDocumentWithFallback(
                                            context = context(),
                                            source = file,
                                            fileName = "notes.txt",
                                            mediaType = "text/plain",
                                            fallback = { _, _, _, _ -> pickerCalls.incrementAndGet() },
                                            beforePublish = beforePublish,
                                        )
                                    check(saved) { "MediaStore save returned false" }
                                },
                            )
                        }.exceptionOrNull()
                }
            barrier.awaitWriting()
            whileWriting(save)
            barrier.release()
            save.join()
            failure
        }

    private fun context() = RuntimeEnvironment.getApplication()

    private companion object {
        val PAYLOAD = "reader document bytes".toByteArray()
    }
}
