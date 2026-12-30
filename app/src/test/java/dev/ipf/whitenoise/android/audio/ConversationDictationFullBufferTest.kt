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

    /** Quiet speech cannot be told from noise, so at a full buffer it ends the recording instead of being dropped. */
    @Test
    fun quietSoundAtAFullBufferEndsTheRecordingInsteadOfBeingDropped() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 6L, chunkBytes = 4, maxBufferedBytes = 4)
        assertTrue(buffer.append(byteArrayOf(1, 2, 3, 4), 4, hasSpeech = true))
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
            assertEquals(4, buffer.bufferedBytes)
        } finally {
            allowWrite.countDown()
            capture.discard {}
        }
    }
}
