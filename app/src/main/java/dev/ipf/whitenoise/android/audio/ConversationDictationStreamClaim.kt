package dev.ipf.whitenoise.android.audio

/**
 * The audio that one provider request holds: nothing, a complete [request], or a [live] segment that still records.
 *
 * The feeder thread takes audio while the main thread may end the request. Both go through this one lock, so audio
 * that left the queue is either held here until [release] hands it out once, or refused and put back by the feeder.
 */
internal open class ConversationDictationStreamClaim {
    /** What the claim held when it ended. */
    data class Held(
        val request: ConversationDictationAudioRequest?,
        val live: ConversationDictationLiveFeedHandle?,
    )

    /** Once true, the claim holds nothing and takes nothing. */
    @Volatile
    var released = false
        private set

    @Volatile
    var request: ConversationDictationAudioRequest? = null
        private set

    @Volatile
    var live: ConversationDictationLiveFeedHandle? = null
        private set

    /** Holds [next], also in place of the live segment it was sealed from. False leaves [next] to the caller. */
    @Synchronized
    open fun take(next: ConversationDictationAudioRequest): Boolean {
        if (released) return false
        request = next
        live = null
        return true
    }

    /** Holds the live segment [next]. False leaves [next] to the caller. */
    @Synchronized
    fun takeLive(next: ConversationDictationLiveFeedHandle): Boolean {
        if (released) return false
        live = next
        return true
    }

    /** Ends the claim. Only the first caller gets what it held; every later one gets null. */
    @Synchronized
    fun release(): Held? {
        if (released) return null
        // Without memory for the answer, the claim still holds its audio and the next caller gets it.
        val held = Held(request, live)
        released = true
        request = null
        live = null
        return held
    }
}
