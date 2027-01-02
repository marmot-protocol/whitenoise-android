package dev.ipf.whitenoise.android.audio

/** A feeder asks about every 50 ms, so memory gets at least a second to come back before its request fails. */
internal const val MAX_REFUSED_FINAL_SEALS = 20

/** One immutable, non-overlapping caller-audio segment owned by a logical dictation session. */
internal data class ConversationDictationAudioChunk(
    val sessionId: Long,
    val chunkId: Long,
    val firstSample: Long,
    val lastSampleExclusive: Long,
    val hasSpeech: Boolean,
    val pcm: ByteArray,
)

/** Active handle for streaming unsealed PCM directly from the capture buffer. */
internal data class ConversationDictationLiveFeedHandle(
    val chunkId: Long,
    val feedToken: Long,
    val firstSample: Long,
)

/** Next incremental read from an active live-streamed capture segment. */
internal sealed interface ConversationDictationLiveFeedSlice {
    data class Available(
        val pcm: ByteArray,
        val nextOffset: Int,
    ) : ConversationDictationLiveFeedSlice

    data class Sealed(
        val request: ConversationDictationAudioRequest,
        val remainingPcm: ByteArray,
    ) : ConversationDictationLiveFeedSlice

    data object Cancelled : ConversationDictationLiveFeedSlice
}
