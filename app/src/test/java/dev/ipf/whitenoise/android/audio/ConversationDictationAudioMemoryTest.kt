package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The ten-minute PCM bound of one recording and the shared bound of all of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationAudioMemoryTest {
    private val second = ByteArray(PCM_BYTES_PER_SECOND) { 1 }

    /** Uses the default chunk sizes, so that only the memory bound differs between the tests. */
    private fun buffer(memory: ConversationDictationAudioMemory): ConversationDictationAudioChunkBuffer =
        ConversationDictationAudioChunkBuffer(sessionId = 1L, memory = memory)

    /** Appends one second at a time and returns how many seconds were accepted before the first refusal. */
    private fun ConversationDictationAudioChunkBuffer.fill(seconds: Int): Int =
        (0 until seconds).takeWhile { append(second, second.size, hasSpeech = true) }.count()

    /** A refused read must leave the kept ten minutes intact, and discarding must return all of the shared memory. */
    @Test
    fun oneRecordingHoldsTenMinutesAndRejectsTheNextRead() {
        val memory = ConversationDictationAudioMemory.shared
        val buffer = buffer(memory)
        assertEquals(600, buffer.fill(700))
        assertEquals(MAX_DICTATION_BUFFER_BYTES, buffer.bufferedBytes)
        assertTrue(buffer.hasPending)
        buffer.discard()
        assertEquals(0, buffer.bufferedBytes)
        // Discard returned the memory, so the next recording is as long.
        val next = buffer(memory)
        assertEquals(600, next.fill(700))
        next.discard()
    }

    /** Without a guaranteed 90 seconds, a long first recording would make the next one end as soon as it starts. */
    @Test
    fun secondRecordingKeepsItsGuaranteedPartWhenTheFirstUsedTheSharedPart() {
        val memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES - 90 * PCM_BYTES_PER_SECOND)
        val first = buffer(memory)
        val second = buffer(memory)
        assertEquals(600, first.fill(600))
        assertEquals(90, second.fill(600))
        first.discard()
        assertEquals(510, second.fill(600))
    }

    /** When the rest of the app fills the heap, a long recording ends visibly instead of ending the app. */
    @Test
    fun lowHeapStopsGrowthButKeepsTheGuaranteedPartAndTheAudio() {
        var freeHeap = Long.MAX_VALUE
        val memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES, freeHeap = { freeHeap })
        val parked = buffer(memory)
        val active = buffer(memory)
        val waiting = buffer(memory)
        assertEquals(100, parked.fill(100))
        assertEquals(100, active.fill(100))

        freeHeap = DICTATION_HEAP_RESERVE_BYTES
        assertEquals(0, active.fill(1))
        assertEquals(0, parked.fill(1))
        assertEquals(90, waiting.fill(100))
        assertEquals(100 * PCM_BYTES_PER_SECOND, active.bufferedBytes)
        active.finish()
        assertTrue(active.hasPending)

        // A refusal borrows nothing, so growth continues as soon as there is room again for the read and its copy.
        freeHeap += 2 * PCM_BYTES_PER_SECOND
        assertTrue(waiting.append(second, second.size, hasSpeech = true))
    }

    /** Completing a one-minute segment copies it, so the free heap must hold that copy beside the reserve. */
    @Test
    fun readThatCompletesASegmentAlsoNeedsRoomForItsCopy() {
        var freeHeap = Long.MAX_VALUE
        val segment = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND
        val memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES, freeHeap = { freeHeap })
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = segment,
                requestBytes = segment,
                minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                retainAnchor = false,
                memory = memory,
            )
        assertEquals(117, buffer.fill(117))

        freeHeap = DICTATION_HEAP_RESERVE_BYTES + PCM_BYTES_PER_SECOND
        assertEquals("only the second that completes the segment is refused", 1, buffer.fill(2))
        freeHeap += segment
        assertEquals(1, buffer.fill(1))
    }

    /** The ordinary mode can close a chunk at a pause after any read, so every read needs room for that copy too. */
    @Test
    fun readThatAPauseCanCloseNeedsRoomForItsCopy() {
        var freeHeap = Long.MAX_VALUE
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = 10 * PCM_BYTES_PER_SECOND,
                memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES, freeHeap = { freeHeap }),
            )
        assertEquals(95, buffer.fill(95))

        // The open chunk holds five seconds, and a sixth makes the copy six seconds long.
        freeHeap = DICTATION_HEAP_RESERVE_BYTES + 6 * PCM_BYTES_PER_SECOND
        assertEquals(0, buffer.fill(1))
        freeHeap += PCM_BYTES_PER_SECOND
        assertEquals(1, buffer.fill(1))
    }

    /** A full heap at the end of a recording may delay its last words but must not lose them or end the app. */
    @Test
    fun finalAudioThatCannotBeCopiedIsKeptAndSealedLater() {
        // Without a minimum tail the end is sealed alone; otherwise it is first joined to the chunk before it.
        for (minimumTail in listOf(0, 4)) {
            var allocations = Int.MAX_VALUE
            val memory =
                ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES) { size ->
                    if (allocations-- <= 0) throw OutOfMemoryError()
                    ByteArray(size)
                }
            val recorded = ByteArray(10) { (it + 1).toByte() }
            for (possible in 0..2) {
                allocations = Int.MAX_VALUE
                val buffer =
                    ConversationDictationAudioChunkBuffer(
                        sessionId = 1L,
                        chunkBytes = 8,
                        minimumTailBytes = minimumTail,
                        memory = memory,
                    )
                assertTrue(buffer.append(recorded, recorded.size, hasSpeech = true))
                allocations = possible
                buffer.finish()
                assertTrue(buffer.hasPending)
                assertEquals(recorded.size, buffer.bufferedBytes)

                allocations = Int.MAX_VALUE
                val chunks = generateSequence { buffer.poll()?.also { buffer.inFlight.clear() } }.toList()
                assertEquals(recorded.toList(), chunks.flatMap { it.pcm.toList() })
                assertEquals(listOf(0L, chunks.first().lastSampleExclusive), chunks.map { it.firstSample })
            }
        }
    }

    /** Speech must not stay in memory after its text is accepted, and a full recording must then have room again. */
    @Test
    fun acknowledgedAudioIsWipedAndItsMemoryReturned() {
        val memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES - 90 * PCM_BYTES_PER_SECOND)
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
                requestBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
                minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                retainAnchor = false,
                memory = memory,
            )
        assertEquals(600, buffer.fill(600))
        assertFalse(buffer.append(second, second.size, hasSpeech = true))
        val request = checkNotNull(buffer.requests.pollRequest())
        val pcm = request.chunk.pcm
        assertTrue(pcm.any { it != 0.toByte() })
        checkNotNull(buffer.requests.acknowledge(request, "text"))
        assertTrue(pcm.all { it == 0.toByte() })
        assertTrue(buffer.append(second, second.size, hasSpeech = true))
    }

    /** Recognized audio that is only context for the next request goes; audio that still waits stays. */
    @Test
    fun forgettingTheRecognizedPartWipesItAndKeepsTheWaitingPart() {
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = 10 * PCM_BYTES_PER_SECOND,
                memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES),
            )
        assertEquals(15, buffer.fill(15))
        val request = checkNotNull(buffer.requests.pollRequest())
        checkNotNull(buffer.requests.acknowledge(request, "text"))
        val withContext = buffer.bufferedBytes
        val waiting = 15 * PCM_BYTES_PER_SECOND - request.chunk.pcm.size
        assertTrue("$withContext", withContext > waiting)

        buffer.requests.forgetRecognized()

        assertEquals(waiting, buffer.bufferedBytes)
        assertTrue(buffer.hasPending)
        buffer.finish()
        val next = checkNotNull(buffer.requests.pollRequest())
        assertEquals(request.chunk.lastSampleExclusive, next.chunk.firstSample)
        assertEquals(waiting, next.chunk.pcm.size)
    }
}
