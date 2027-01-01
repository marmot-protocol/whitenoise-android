package dev.ipf.whitenoise.android.audio

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCaptureOwnerTest {
    /** Opening the device can be slow. Neither stream setup nor a repeat start may move the captured timestamp. */
    @Test
    fun recorderTimeStartsAfterTheDeviceConfirmsRecording() {
        var now = 100L
        val device =
            object : ConversationDictationAudioCaptureDevice by FakeCaptureDevice(shortArrayOf(1, 2)) {
                override fun start() {
                    now += 200L
                }

                override val recording: Boolean
                    get() {
                        now += 10L
                        return true
                    }
            }
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 17L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture = ConversationDictationCallerAudio(device, buffer, elapsedRealtime = { now })
        assertNull(capture.recorderStartedAtMillis)
        try {
            assertTrue(capture.start())
            await { capture.closed }
            assertEquals(310L, capture.recorderStartedAtMillis)
            now += 1_000L
            assertTrue(capture.start())
            assertEquals(310L, capture.recorderStartedAtMillis)
        } finally {
            capture.discard {}
        }
    }

    /** A parked recording releases the active slot without losing or duplicating its sealed sample bytes. */
    @Test
    fun parkedCaptureRequiresNativeClosureAndRestoresItsExactBuffer() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 17L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture = ConversationDictationCallerAudio(FakeCaptureDevice(shortArrayOf(1, 2)), buffer)
        val replacement =
            ConversationDictationCallerAudio(FakeCaptureDevice(), ConversationDictationAudioChunkBuffer(18L))
        var creates = 0
        val owner = ConversationDictationCaptureOwner { if (creates++ == 0) capture else replacement }
        assertTrue(owner.acquire() === capture)
        assertNull(owner.park())
        assertTrue(capture.start())
        await { capture.closed }
        val kept = checkNotNull(owner.park())
        assertFalse(owner.hasPending())
        assertTrue(buffer.hasPending)
        assertTrue(owner.acquire() === replacement)
        assertFalse(kept.restore())
        var replacementReleased = false
        owner.discard { replacementReleased = true }
        await {
            shadowOf(Looper.getMainLooper()).idle()
            replacementReleased
        }
        assertTrue(kept.restore())
        assertTrue(owner.acquire() === capture)
        assertFalse(kept.restore())
        val chunk = checkNotNull(buffer.poll())
        assertTrue(chunk.pcm.contentEquals(byteArrayOf(1, 0, 2, 0)))
        assertTrue(buffer.retry(chunk.chunkId))
        owner.discard {}
        assertFalse(buffer.hasPending)
    }

    /** A parked recording holds unrecognized speech only, not the audio that was context for the next request. */
    @Test
    fun parkedCaptureDropsRecognizedAudio() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 20L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture = ConversationDictationCallerAudio(FakeCaptureDevice(shortArrayOf(1, 2, 3, 4)), buffer)
        val owner = ConversationDictationCaptureOwner { capture }
        assertTrue(owner.acquire() === capture)
        assertTrue(capture.start())
        await { capture.closed }
        val request = checkNotNull(buffer.requests.pollRequest())
        checkNotNull(buffer.requests.acknowledge(request, "text"))
        assertEquals("recognized audio is context until the recording is parked", 8, buffer.bufferedBytes)

        checkNotNull(owner.park())

        assertEquals(4, buffer.bufferedBytes)
        assertTrue(buffer.hasPending)
    }

    /** A waiting recording can end by itself, which its owner has to hear before anybody finishes it. */
    @Test
    fun followUpRecorderThatStopsByItselfIsReported() {
        val capture =
            ConversationDictationCallerAudio(
                FakeCaptureDevice(shortArrayOf(1, 2, 3, 4)),
                ConversationDictationAudioChunkBuffer(sessionId = 21L, chunkBytes = 4, maxBufferedBytes = 4),
            )
        val owner = ConversationDictationCaptureOwner { capture }
        assertTrue(owner.beginFollowUp(21L))
        var closed = 0
        owner.onFollowUpClosed(21L) { closed += 1 }
        await {
            shadowOf(Looper.getMainLooper()).idle()
            closed == 1
        }
        owner.discardFollowUp(21L) {}
    }

    @Test
    fun laterLookupFailureCannotReplaceRetainedAudioWithProviderMicrophone() {
        val capture = ConversationDictationCallerAudio(FakeCaptureDevice(), ConversationDictationAudioChunkBuffer(19L))
        var creates = 0
        val owner =
            ConversationDictationCaptureOwner {
                creates += 1
                capture
            }
        assertNull(owner.acquire(allowCreate = false))
        assertTrue(creates == 0)
        assertTrue(owner.acquire() === capture)
        assertTrue(owner.acquire(allowCreate = false) === capture)
        assertTrue(creates == 1)
        val released = owner.discard {}
        assertTrue(released)
        assertNull(owner.acquire(allowCreate = false))
    }

    private fun await(predicate: () -> Boolean) = awaitCondition(predicate = predicate)

    private class FakeCaptureDevice(
        private var samples: ShortArray? = null,
    ) : ConversationDictationAudioCaptureDevice {
        override val initialized = true
        override val recording = true

        override fun start() = Unit

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            val next = samples ?: return 0
            samples = null
            next.copyInto(target)
            return next.size
        }

        override fun stop() = Unit

        override fun release() = Unit
    }
}
