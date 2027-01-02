package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A split request keeps every sample, its order and the space it takes. */
class ConversationDictationAudioPiecesTest {
    /** A cut in a pause cannot split a word. */
    @Test
    fun aMinuteBecomesThreePiecesCutInPauses() {
        val pcm = dictationSpeech(60)
        val buffer = continuousBuffer()
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        buffer.finish()
        val whole = checkNotNull(buffer.poll())
        val bytes = buffer.bufferedBytes

        assertEquals(ConversationDictationPauseEvidence.RequestBackground, buffer.retryInPieces(whole.chunkId))

        assertEquals(bytes, buffer.bufferedBytes)
        val pieces = buffer.hearAll()
        assertEquals(3, pieces.size)
        assertArrayEquals(pcm, pieces.map { it.pcm }.reduce(ByteArray::plus))
        assertEquals(whole.firstSample, pieces.first().firstSample)
        assertEquals(whole.lastSampleExclusive, pieces.last().lastSampleExclusive)
        pieces.zipWithNext { a, b -> assertEquals(a.lastSampleExclusive, b.firstSample) }
        pieces.dropLast(1).forEach { piece ->
            assertEquals(ROOM_AMPLITUDE, piece.pcm.lastSample())
            assertTrue(piece.pcm.size in 16 * BYTES_PER_SECOND..24 * BYTES_PER_SECOND)
        }
        assertFalse(buffer.hasPending)
        assertEquals(0, buffer.bufferedBytes)
    }

    /** Audio recorded in the meantime comes after the pieces. */
    @Test
    fun laterAudioStaysBehindThePieces() {
        val buffer = continuousBuffer()
        val first = dictationSpeech(60)
        assertTrue(buffer.append(first, first.size, hasSpeech = true))
        val whole = checkNotNull(buffer.poll())
        val later = dictationSpeech(5, voice = 1_234)
        assertTrue(buffer.append(later, later.size, hasSpeech = true))
        assertNotNull(buffer.retryInPieces(whole.chunkId))
        buffer.finish()

        val order = buffer.hearAll()

        assertArrayEquals(first + later, order.map { it.pcm }.reduce(ByteArray::plus))
        assertEquals(order.map { it.firstSample }.sorted(), order.map { it.firstSample })
    }

    /** A piece with nothing but the zeros of a silenced microphone can be let go as silence. */
    @Test
    fun aPieceOfPureSilenceIsNotMarkedAsSpeech() {
        val pcm = dictationSpeech(22) + ByteArray(22 * BYTES_PER_SECOND)
        val buffer = continuousBuffer()
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        buffer.finish()
        val whole = checkNotNull(buffer.poll())

        assertNotNull(buffer.retryInPieces(whole.chunkId))

        assertEquals(listOf(true, false), buffer.hearAll().map { it.hasSpeech })
    }

    /** Splitting audio no longer than a piece gains nothing. */
    @Test
    fun aShortRequestOrAnUnknownOneIsLeftAlone() {
        val buffer = continuousBuffer()
        val pcm = dictationSpeech(11)
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        buffer.finish()
        val chunk = checkNotNull(buffer.poll())

        assertNull(buffer.retryInPieces(chunk.chunkId))
        assertNull(buffer.retryInPieces(chunk.chunkId + 1L))

        assertArrayEquals(pcm, chunk.pcm)
        assertTrue(buffer.acknowledge(chunk.chunkId))
    }

    /** The heap can already refuse the plan of the pieces. The chunk then stays as it is. */
    @Test
    fun withoutMemoryForThePlanTheRequestStaysWhole() {
        var full = false
        val memory =
            ConversationDictationAudioMemory(
                MAX_DICTATION_BUFFER_BYTES,
                describing = { if (full) throw OutOfMemoryError() },
            )
        val buffer = continuousBuffer(memory)
        val pcm = dictationSpeech(60)
        assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
        buffer.finish()
        val chunk = checkNotNull(buffer.poll())
        full = true

        assertNull(buffer.retryInPieces(chunk.chunkId))

        assertArrayEquals(pcm, chunk.pcm)
        assertTrue(buffer.acknowledge(chunk.chunkId))
    }

    /** Every remaining request, one at a time. Accepting one wipes its audio, so each is copied first. */
    private fun ConversationDictationAudioChunkBuffer.hearAll(): List<ConversationDictationAudioChunk> =
        generateSequence {
            poll()?.let { chunk ->
                chunk.copy(pcm = chunk.pcm.copyOf()).also { assertTrue(acknowledge(chunk.chunkId)) }
            }
        }.toList()

    /** The last little-endian PCM16 sample, which marks where the audio was cut. */
    private fun ByteArray.lastSample(): Int = (this[size - 2].toInt() and 0xFF) or (this[size - 1].toInt() shl 8)
}

/** The buffer of a provider that is fed one long live request at a time. */
internal fun continuousBuffer(
    memory: ConversationDictationAudioMemory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES),
): ConversationDictationAudioChunkBuffer =
    ConversationDictationAudioChunkBuffer(
        sessionId = 1L,
        chunkBytes = 60 * BYTES_PER_SECOND,
        requestBytes = 60 * BYTES_PER_SECOND,
        retainAnchor = false,
        memory = memory,
    )

private const val BYTES_PER_SECOND = CALLER_AUDIO_SAMPLE_RATE_HZ * 2
