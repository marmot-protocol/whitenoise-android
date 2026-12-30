package dev.ipf.whitenoise.android.audio

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** A request can end just as its feeder takes audio out of the queue. The audio must stay available for a retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationStreamClaimTest {
    private val fed = CopyOnWriteArrayList<Byte>()
    private val buffer = ConversationDictationAudioChunkBuffer(4L, CHUNK_BYTES, maxBufferedBytes = PCM.size)
    private val capture =
        ConversationDictationCallerAudio(
            device = SealedDevice,
            buffer = buffer,
            pipeWriter = { _, pcm, offset, length ->
                fed += pcm.slice(offset until offset + length)
                length
            },
            elapsedRealtime = { 0L },
        )

    /** Ends the threads. */
    @After
    fun tearDown() = capture.discard {}

    /** The next request gets the exact audio of the ended one, and the one after it gets the rest. */
    @Test
    fun audioTakenWhileTheRequestEndsReachesTheNextRequest() {
        assertTrue(buffer.append(PCM, PCM.size, hasSpeech = true))
        capture.finish {}
        val taken = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val claim =
            object : ConversationDictationStreamClaim() {
                /** The audio has left the queue. It waits here until the request has ended. */
                override fun take(next: ConversationDictationAudioRequest): Boolean {
                    taken.countDown()
                    ended.awaitSignal()
                    return super.take(next)
                }
            }
        val pipe = checkNotNull(ConversationDictationAudioPipe.open())
        val stream =
            ConversationDictationCallerAudioStream(capture, pipe, buffer, { _, _, _, _ -> 0 }, {}, claim = claim)
        val closed = CountDownLatch(1)
        assertTrue(stream.start())
        taken.awaitSignal()
        stream.onFeedClosed(closed::countDown)
        stream.cancel()
        ended.countDown()
        closed.awaitSignal()
        assertEquals(PCM.size, buffer.bufferedBytes)

        for (part in PCM.toList().chunked(CHUNK_BYTES)) {
            fed.clear()
            val next = checkNotNull(capture.openProviderStream({}, contextEdges = null))
            assertTrue(next.start())
            awaitCondition { next.fullyFed() }
            assertArrayEquals(part.toByteArray(), fed.toByteArray())
            assertNotNull(next.acknowledge("words"))
            next.closeProviderEnd()
        }
        assertFalse(buffer.hasPending)
    }

    /** A capture that has already ended, so that only the queued audio is left. */
    private object SealedDevice : ConversationDictationAudioCaptureDevice {
        override val initialized = true
        override val recording = false

        override fun start() = error("The recording has ended")

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int = error("The recording has ended")

        override fun stop() = Unit

        override fun release() = Unit
    }

    private companion object {
        const val CHUNK_BYTES = 4
        val PCM = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    }
}
