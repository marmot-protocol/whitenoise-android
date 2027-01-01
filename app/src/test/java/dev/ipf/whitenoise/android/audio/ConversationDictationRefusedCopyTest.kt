package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Joining and closing pieces of a recording replaces audio by copies. The heap can refuse every single object of that,
 * the PCM as well as the small chunk around it. Whichever one it refuses, no recorded byte may be missing afterwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRefusedCopyTest {
    /** Counts down to the object that the heap refuses. */
    private var possible = Int.MAX_VALUE
    private var made = 0

    /** While set, the heap refuses every object. */
    private var refusing = false

    /** A rejected request takes up all of the next chunk. */
    @Test
    fun aRejectedChunkThatJoinsTheWholeNextOne() =
        assertEveryRefusalKeepsTheAudio(
            recorded = 8,
            prepare = {
                record(4)
                assertTrue(sealCurrentIfAtLeast(4))
                val rejected = checkNotNull(poll())
                record(4)
                assertTrue(sealCurrentIfAtLeast(4))
                rejected
            },
        ) { retryWithFollowingAudio(it.chunkId) }

    /** A rejected request takes up the start of the next chunk, so both chunks are replaced. */
    @Test
    fun aRejectedChunkThatJoinsAPartOfTheNextOne() =
        assertEveryRefusalKeepsTheAudio(
            recorded = 12,
            prepare = {
                record(4)
                assertTrue(sealCurrentIfAtLeast(4))
                checkNotNull(poll()).also { record(8) }
            },
        ) { retryWithFollowingAudio(it.chunkId) }

    /** A rejected request takes up audio that is still being recorded. */
    @Test
    fun aRejectedChunkThatJoinsLiveAudio() =
        assertEveryRefusalKeepsTheAudio(
            recorded = 10,
            minimumTail = 2,
            live = true,
            prepare = {
                record(8)
                checkNotNull(poll()).also { record(2) }
            },
        ) { retryWithFollowingAudio(it.chunkId) }

    /** The last words are too short for a request of their own and fit into the chunk before them. */
    @Test
    fun aShortEndThatJoinsTheChunkBeforeIt() =
        assertEveryRefusalKeepsTheAudio(
            recorded = 8,
            minimumTail = 4,
            prepare = {
                record(6)
                assertTrue(sealCurrentIfAtLeast(6))
                record(2)
            },
        ) { finish() }

    /** The last words are too short for a request of their own, and the chunk before them is full. */
    @Test
    fun aShortEndThatTakesAudioFromTheChunkBeforeIt() {
        assertEveryRefusalKeepsTheAudio(recorded = 10, minimumTail = 4, prepare = { record(10) }) { finish() }
    }

    /** A pause closes a chunk. */
    @Test
    fun aPauseThatClosesAChunk() {
        assertEveryRefusalKeepsTheAudio(recorded = 6, prepare = { record(6) }) { sealCurrentIfAtLeast(4) }
    }

    /** The service already receives the audio when the recording ends. */
    @Test
    fun aRecordingThatEndsWhileTheServiceReceivesIt() =
        assertEveryRefusalKeepsTheAudio(
            recorded = 6,
            prepare = {
                record(6)
                checkNotNull(claimLiveFeed())
            },
        ) { feed ->
            finish()
            assertTrue(releaseLiveFeed(feed.chunkId, feed.feedToken, requeue = true))
        }

    /** The service is about to receive the audio that is being recorded, and then a pause closes the chunk. */
    @Test
    fun aServiceThatStartsToReceiveTheRecording() =
        assertEveryRefusalKeepsTheAudio(recorded = 6, prepare = { record(6) }) {
            claimLiveFeed()?.let { assertTrue(releaseLiveFeed(it.chunkId, it.feedToken, requeue = true)) }
            sealCurrentIfAtLeast(4)
        }

    /** The chunk before a short end waits for the end. Both leave as one request as soon as the copy succeeds. */
    @Test
    fun aRefusedEndHoldsTheChunkBeforeIt() {
        val buffer = finishWithoutMemory()
        repeat(MAX_REFUSED_FINAL_SEALS - 1) { assertNull("attempt $it", buffer.poll()) }

        refusing = false
        val request = checkNotNull(buffer.poll())

        assertEquals(List(8) { (it + 1).toByte() }, request.pcm.toList())
        assertTrue(buffer.acknowledge(request.chunkId))
        assertFalse(buffer.hasPending)
    }

    /** Memory that stays short must not hold the finished dictation for good. */
    @Test
    fun anEndRefusedTooOftenLetsTheChunkBeforeItGo() {
        val buffer = finishWithoutMemory()

        val previous = checkNotNull((0..MAX_REFUSED_FINAL_SEALS).firstNotNullOfOrNull { buffer.poll() })

        assertEquals(List(6) { (it + 1).toByte() }, previous.pcm.toList())
        assertTrue(buffer.acknowledge(previous.chunkId))
        refusing = false
        assertEquals(listOf<Byte>(7, 8), checkNotNull(buffer.poll()).pcm.toList())
    }

    /** A closed chunk of six bytes and an end of two, below the minimum of four, that the heap refuses to join. */
    private fun finishWithoutMemory(): ConversationDictationAudioChunkBuffer {
        refusing = false
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = 8,
                minimumTailBytes = 4,
                memory = memory(),
            )
        buffer.record(6)
        assertTrue(buffer.sealCurrentIfAtLeast(6))
        buffer.record(2)
        refusing = true
        buffer.finish()
        return buffer
    }

    /** Repeats [action], each time with another of its objects refused, until nothing is refused. */
    private fun <T> assertEveryRefusalKeepsTheAudio(
        recorded: Int,
        minimumTail: Int = 0,
        live: Boolean = false,
        prepare: ConversationDictationAudioChunkBuffer.() -> T,
        action: ConversationDictationAudioChunkBuffer.(T) -> Unit,
    ) {
        var refused = 0
        do {
            possible = Int.MAX_VALUE
            val buffer =
                ConversationDictationAudioChunkBuffer(
                    sessionId = 1L,
                    chunkBytes = 8,
                    minimumTailBytes = minimumTail,
                    retainAnchor = !live,
                    memory = memory(),
                )
            val prepared = buffer.prepare()
            made = 0
            possible = refused
            // Only a pause and a full segment pass the refusal on, to the thread that records.
            runCatching { buffer.action(prepared) }.exceptionOrNull()?.let { assertTrue("$it", it is OutOfMemoryError) }
            val complete = made <= refused
            possible = Int.MAX_VALUE

            assertEquals("object $refused", recorded, buffer.bufferedBytes)
            buffer.assertHolds("object $refused", recorded)
            refused += 1
        } while (!complete)
        assertTrue("the action made only ${refused - 1} objects", refused > 2)
    }

    /** Every byte is there once and in order, at the position where it was recorded. */
    private fun ConversationDictationAudioChunkBuffer.assertHolds(
        case: String,
        recorded: Int,
    ) {
        finish()
        val pcm = mutableListOf<Byte>()
        while (hasPending) {
            val chunk = checkNotNull(poll()) { "$case: a chunk is out of reach" }
            assertEquals(case, pcm.size / 2L, chunk.firstSample)
            pcm += chunk.pcm.toList()
            assertEquals(case, pcm.size / 2L, chunk.lastSampleExclusive)
            assertTrue(case, chunk.hasSpeech)
            assertTrue(case, acknowledge(chunk.chunkId))
        }
        assertEquals(case, List(recorded) { (it + 1).toByte() }, pcm)
        assertEquals(case, 0, bufferedBytes)
    }

    /** Records the next [bytes], which count up from one. */
    private fun ConversationDictationAudioChunkBuffer.record(bytes: Int) {
        val read = ByteArray(bytes) { (bufferedBytes + it + 1).toByte() }
        assertTrue(append(read, bytes, hasSpeech = true))
    }

    /** Refuses exactly one object, PCM or chunk, after [possible] others, or every one while [refusing]. */
    private fun memory(): ConversationDictationAudioMemory {
        /** Makes one object, or refuses it when its turn has come. */
        fun <T> next(make: () -> T): T {
            if (refusing || made++ == possible) throw OutOfMemoryError()
            return make()
        }
        return ConversationDictationAudioMemory(
            sharedBytes = MAX_DICTATION_BUFFER_BYTES,
            freeHeap = { Long.MAX_VALUE },
            describing = { next {} },
        ) { size -> next { ByteArray(size) } }
    }
}
