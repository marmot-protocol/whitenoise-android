package dev.ipf.whitenoise.android.audio

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses a real Android pipe so producer completion cannot stand in for delivery to the reader. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class DictationPipeDrainDeviceTest {
    /** The service can return blank with all the PCM still waiting in the pipe. */
    @Test
    fun aBlankCannotCoverBytesStillWaitingInThePipe() = verifyConsumption(readBeforeTerminal = false)

    /** A service that drains the pipe and waits for EOF can cover the full request. */
    @Test
    fun aBlankCanCoverAudioReadBeforeWriterClosure() = verifyConsumption(readBeforeTerminal = true)

    /** A service can report its blank immediately after the final read, before the next feeder poll. */
    @Test
    fun aBlankAfterTheLastReadCanCoverAudioBeforeEof() {
        repeat(12) {
            verifyConsumption(readBeforeTerminal = true, waitForEof = false)
        }
    }

    /** A result can become a blank at the controller, after the reader finishes and before writer closure. */
    @Test
    fun aResultAfterTheLastReadCanCoverAudioBeforeEof() {
        repeat(12) {
            verifyConsumption(
                readBeforeTerminal = true,
                waitForEof = false,
                terminal = ConversationDictationCallerAudioStream.ProviderTerminal.Result,
            )
        }
    }

    /** A provider can take time to open its decoder after the last write fits into the pipe. */
    @Test
    fun aLateReaderCanCoverAudioReadBeforeWriterClosure() {
        verifyConsumption(readBeforeTerminal = true, readDelayMillis = 750L)
    }

    /** Drives a terminal through production pipe ownership and checks the exact PCM at the reader. */
    private fun verifyConsumption(
        readBeforeTerminal: Boolean,
        readDelayMillis: Long = 0L,
        waitForEof: Boolean = true,
        terminal: ConversationDictationCallerAudioStream.ProviderTerminal =
            ConversationDictationCallerAudioStream.ProviderTerminal.EmptyRecognition,
    ) {
        val pcm = byteArrayOf(40, 1, 50, 1)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = pcm.size)
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        val capture = ConversationDictationCallerAudio(SealedRecorder, buffer)
        capture.finish {}
        val stream =
            checkNotNull(
                capture.openProviderStream(
                    onFailure = { error("Unexpected caller audio failure: $it") },
                    contextEdges = null,
                ),
            )
        val feedClosed = CountDownLatch(1)
        stream.onFeedClosed(feedClosed::countDown)

        try {
            assertTrue(stream.start())
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(stream.providerEnd.dup())).use { provider ->
                val received = ByteArray(pcm.size)
                awaitFullWrite(stream)
                if (readBeforeTerminal) {
                    if (readDelayMillis > 0) SystemClock.sleep(readDelayMillis)
                    provider.readFully(received)
                    if (waitForEof) {
                        assertTrue("write descriptor did not close", feedClosed.await(5, TimeUnit.SECONDS))
                        assertEquals(-1, provider.read())
                    }
                }
                reportTerminal(stream, terminal)
                assertEquals(readBeforeTerminal, stream.consumedAllAudio())
                if (!readBeforeTerminal) provider.readFully(received)
                assertArrayEquals(pcm, received)
            }
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    /** Starts the test's read delay after the entire buffer is already in the pipe. */
    private fun awaitFullWrite(stream: ConversationDictationCallerAudioStream) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (!stream.fullyFed() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10L)
        assertTrue("the full request was not written", stream.fullyFed())
    }

    /** Waits for the feeder to stop before checking the delivery evidence. */
    private fun reportTerminal(
        stream: ConversationDictationCallerAudioStream,
        terminal: ConversationDictationCallerAudioStream.ProviderTerminal,
    ) {
        val delivered = CountDownLatch(1)
        stream.endFeedAfterProviderTerminal(terminal, delivered::countDown)
        assertTrue("terminal did not reach the consumer", delivered.await(5, TimeUnit.SECONDS))
    }

    private object SealedRecorder : ConversationDictationAudioCaptureDevice {
        override val initialized = true
        override val recording = false

        /** A sealed test capture must never start the microphone. */
        override fun start() = error("The sealed recorder must stay closed")

        /** The test provides exact audio directly to the buffer. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int = error("The recorder is sealed")

        /** The test recorder was never opened. */
        override fun stop() = Unit

        /** There is no recorder resource to release. */
        override fun release() = Unit
    }
}
