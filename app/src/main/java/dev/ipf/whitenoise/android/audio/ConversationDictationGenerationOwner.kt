package dev.ipf.whitenoise.android.audio

/** Owns one recognizer generation and retires callbacks before Android session teardown. */
internal class ConversationDictationGenerationOwner(
    private val deadlines: ConversationDictationRecognitionDeadlines,
) {
    private var nextId = 0L
    var activeId: Long? = null
        private set
    var session: ConversationDictationRecognitionSession? = null
        private set
    var hasSpeech = false
        private set

    /** The live recorder and its opening timestamp persist across recognizer retries. */
    var callerAudioStartedAtMillis: Long? = null
        private set
    val callerAudioEndpointingActive: Boolean get() = callerAudioStartedAtMillis != null
    var readyAtElapsedMillis: Long? = null
        private set
    var providerEnded = false
        private set

    /** A request is open, or White Noise still records for the next one while no request is. */
    val inProgress: Boolean get() = activeId != null || callerAudioEndpointingActive

    fun begin(): Long {
        val id = ++nextId
        activeId = id
        hasSpeech = false
        readyAtElapsedMillis = null
        providerEnded = false
        return id
    }

    fun attach(created: ConversationDictationRecognitionSession) {
        check(activeId != null && session == null)
        session = created
    }

    /** Cancels the provider's start deadline and records when readiness was observed. */
    fun ready(now: Long): Long {
        deadlines.cancelStartup()
        readyAtElapsedMillis = now
        return now
    }

    fun markSpeech() {
        hasSpeech = true
    }

    /** Records that the provider itself delivered this generation's terminal result or error. */
    fun markProviderEnded() {
        providerEnded = true
    }

    /** Keep the first recording start until the capture policy resets. */
    fun markCallerAudioEndpointing(startedAtMillis: Long) {
        if (!callerAudioEndpointingActive) callerAudioStartedAtMillis = startedAtMillis
    }

    /** Cancels the generation deadline and detaches callbacks before returning the retired session. */
    fun retire(): ConversationDictationRecognitionSession? {
        deadlines.cancelGeneration()
        val retired = session
        session = null
        activeId = null
        hasSpeech = false
        readyAtElapsedMillis = null
        providerEnded = false
        return retired
    }

    fun resetPolicy() {
        hasSpeech = false
        callerAudioStartedAtMillis = null
        readyAtElapsedMillis = null
    }
}
