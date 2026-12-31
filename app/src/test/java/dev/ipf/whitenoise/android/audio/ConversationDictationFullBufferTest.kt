package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** A buffer without room must never lose sound unnoticed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationFullBufferTest {
    /** Records two quiet samples and then waits, as a microphone does between words. */
    private class QuietRecorder : ConversationDictationAudioCaptureDevice {
        private var delivered = false

        @Volatile override var recording = true
        override val initialized = true

        override fun start() = Unit

        /** Delivers the two samples once and returns nothing afterwards, so exactly one read meets the full buffer. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (delivered) {
                Thread.sleep(1L)
                return 0
            }
            delivered = true
            target.fill(80, 0, 2)
            return 2
        }

        /** Ends the capture loop, which would otherwise outlive the test. */
        override fun stop() {
            recording = false
        }

        override fun release() = Unit
    }

    /** Closing the recording at the limit copies its end. Even without memory for that, the stop must be shown. */
    @Test
    fun fullBufferIsReportedAlsoWhenItsEndCannotBeCopied() {
        var full = false
        val memory =
            ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES) { size ->
                if (full) throw OutOfMemoryError()
                ByteArray(size)
            }
        val buffer = ConversationDictationAudioChunkBuffer(1L, chunkBytes = 4, maxBufferedBytes = 6, memory = memory)
        assertTrue(buffer.append(byteArrayOf(1, 2, 3, 4, 5, 6), 6, hasSpeech = true))
        full = true
        assertOneReadReportsTheFullBuffer(buffer)
    }

    /** Quiet speech cannot be told from noise, so at a full buffer it ends the recording instead of being dropped. */
    @Test
    fun quietSoundAtAFullBufferEndsTheRecordingInsteadOfBeingDropped() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 6L, chunkBytes = 4, maxBufferedBytes = 4)
        assertTrue(buffer.append(byteArrayOf(1, 2, 3, 4), 4, hasSpeech = true))
        assertOneReadReportsTheFullBuffer(buffer)
    }

    /** Records into the full [buffer] until the stop is reported, and checks that nothing in it was lost. */
    private fun assertOneReadReportsTheFullBuffer(buffer: ConversationDictationAudioChunkBuffer) {
        val held = buffer.bufferedBytes
        val allowWrite = CountDownLatch(1)
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val capture =
            ConversationDictationCallerAudio(
                device = QuietRecorder(),
                buffer = buffer,
                pipeWriter =
                    ConversationDictationAudioPipeWriter { _, _, _, length ->
                        allowWrite.awaitSignal()
                        length
                    },
            )
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        try {
            assertTrue(stream.start())
            awaitCondition { failures.isNotEmpty() }
            assertEquals(listOf(ConversationDictationCallerAudioFailure.BufferFull), failures.toList())
            assertEquals(held, buffer.bufferedBytes)
            assertTrue(buffer.hasPending)
        } finally {
            allowWrite.countDown()
            capture.discard {}
        }
    }
}
