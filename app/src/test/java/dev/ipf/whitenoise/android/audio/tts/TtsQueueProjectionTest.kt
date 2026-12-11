package dev.ipf.whitenoise.android.audio.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsQueueProjectionTest {
    @Test
    fun equivalentMessagesProduceEqualQueueProjections() {
        val message =
            TtsQueuedMessage(
                senderKey = "alice",
                senderDisplayName = "Alice",
                preview = "One.",
                chunks = listOf(TtsChunk(text = "One.", index = 0)),
                messageIdHex = "m1",
            )

        assertEquals(
            TtsQueueProjection.from(listOf(message)),
            TtsQueueProjection.from(listOf(message)),
        )
    }

    /** Verifies precomputed chunk offsets, message lengths, and lazily cached weights match source chunks. */
    @Test
    fun precomputedOffsetsSpeakableLengthsAndCachedWeightsMatchChunks() {
        val first =
            TtsQueuedMessage(
                senderKey = "alice",
                senderDisplayName = "Alice",
                preview = "Alpha. Beta.",
                chunks =
                    listOf(
                        TtsChunk(text = "Alpha.", index = 0, sentenceIndex = 0),
                        TtsChunk(text = "Beta world.", index = 1, sentenceIndex = 1),
                    ),
                messageIdHex = "m1",
            )
        val second =
            TtsQueuedMessage(
                senderKey = "bob",
                senderDisplayName = "Bob",
                preview = "Gamma.",
                chunks = listOf(TtsChunk(text = "Gamma.", index = 0, sentenceIndex = 0)),
                messageIdHex = "m2",
            )
        val projection = TtsQueueProjection.from(listOf(first, second))

        assertEquals(0, projection.chunkOffsetInMessage(0))
        assertEquals("Alpha.".length, projection.chunkOffsetInMessage(1))
        assertEquals(0, projection.chunkOffsetInMessage(2))
        assertEquals("Alpha.".length + "Beta world.".length, projection.messageSpeakableLength(0))
        assertEquals("Gamma.".length, projection.messageSpeakableLength(1))
        val expectedWeight0 =
            TtsWordTimingEstimate.weightedLengthOf("Alpha.") +
                TtsWordTimingEstimate.weightedLengthOf("Beta world.")
        assertEquals(expectedWeight0, projection.messageWeightedLength(0))
        assertEquals(expectedWeight0, projection.messageWeightedLength(0))
    }
}
