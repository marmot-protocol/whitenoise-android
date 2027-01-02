package dev.ipf.whitenoise.android.audio

/** Owns restart reservation, timeout cancellation and provider-specific retry pacing. */
internal class ConversationDictationRestartOwner {
    private var restartId = 0L
    private var reserved = false
    private var timeout: ConversationDictationTimeoutHandle? = null
    var lastTeardownAtElapsedMillis: Long? = null
        private set

    /** The failure to keep if a fresh reply capture loses its target before the first generation. */
    var freshReplyRetryFailure: ConversationDictationFailure? = null
    private var consecutiveNoSpeech = 0
    private var disconnectRetries = 0
    private var permissionRetryUsed = false

    val shortSettle = ConversationDictationShortSettle()
    val recordingRetries = ConversationDictationRecordingRetryBudget()

    val pending: Boolean get() = reserved

    fun reserve(): Long {
        reserved = true
        return ++restartId
    }

    fun install(
        id: Long,
        handle: ConversationDictationTimeoutHandle,
    ) {
        if (id == restartId && reserved) timeout = handle else handle.cancel()
    }

    fun consume(id: Long): Boolean {
        if (id != restartId || !reserved) return false
        reserved = false
        timeout = null
        return true
    }

    fun cancel() {
        timeout?.cancel()
        timeout = null
        reserved = false
        restartId += 1L
    }

    fun noteTeardown(
        now: Long,
        providerEndedSession: Long?,
    ) {
        lastTeardownAtElapsedMillis = now
        shortSettle.noteTeardown(providerEndedSession)
    }

    fun noteNoSpeech(
        rapid: Boolean,
        limit: Int,
    ): Boolean {
        consecutiveNoSpeech = if (rapid) consecutiveNoSpeech + 1 else 0
        return consecutiveNoSpeech >= limit
    }

    fun resetRapidNoSpeech() {
        consecutiveNoSpeech = 0
    }

    fun takePermissionRetry(): Boolean {
        if (permissionRetryUsed) return false
        permissionRetryUsed = true
        return true
    }

    fun nextDisconnectDelay(delays: LongArray): Long? {
        val delay = delays.getOrNull(disconnectRetries)
        if (delay != null) disconnectRetries += 1
        return delay
    }

    /** Restores every retry budget. A pending restart is not cancelled here. */
    fun resetPolicy() {
        recordingRetries.reset()
        freshReplyRetryFailure = null
        consecutiveNoSpeech = 0
        disconnectRetries = 0
        permissionRetryUsed = false
    }
}

/** Counts the repeated requests beside a running recording since the provider last recognized audio. */
internal class ConversationDictationRecordingRetryBudget {
    private var retries = 0
    private var timeouts = 0

    /** The next wait before asking a provider again beside a running recording, or null when the budget is used up. */
    fun nextDelay(
        delays: LongArray,
        maxTimeouts: Int,
        timedOut: Boolean,
    ): Long? {
        val delay = delays.getOrNull(retries)?.takeUnless { timedOut && timeouts >= maxTimeouts } ?: return null
        retries += 1
        if (timedOut) timeouts += 1
        return delay
    }

    /** Recognized audio proves that the provider works again. */
    fun reset() {
        retries = 0
        timeouts = 0
    }
}
