package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS

/** Owns restart reservation, timeout cancellation and provider-specific retry pacing. */
internal class ConversationDictationRestartOwner {
    private var restartId = 0L
    private var reserved = false
    private var timeout: ConversationDictationTimeoutHandle? = null
    var lastTeardownAtElapsedMillis: Long? = null
        private set
    private var consecutiveNoSpeech = 0
    private var disconnectRetries = 0
    private var permissionRetryUsed = false

    val shortSettle = ConversationDictationShortSettle()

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

    fun resetPolicy() {
        consecutiveNoSpeech = 0
        disconnectRetries = 0
        permissionRetryUsed = false
    }
}

/** Unbind settle after a caller-audio generation ended with its provider's own result or error. */
internal const val PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS = 50L

/**
 * Returns how long a replacement recognizer waits after a teardown.
 *
 * Only a finish drain after a caller-audio generation whose provider already delivered its terminal
 * callback gets the short settle. Listening restarts, cancel, timeout, idle recycle, pipe failure and
 * microphone-mode providers keep the full restart delay.
 */
internal fun conversationDictationTeardownSettleMillis(providerEnded: Boolean): Long =
    if (providerEnded) PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS else GENERATION_RESTART_DELAY_MILLIS

/** Owns when a replacement recognizer may use the short settle, and the fallback after it fails. */
internal class ConversationDictationShortSettle {
    /** Logical session whose recognizer ended on its own at the last teardown, or null. */
    private var providerEndedSession: Long? = null
    private var disabled = false
    private var generationStartedEarly = false

    fun noteTeardown(providerEndedSession: Long?) {
        this.providerEndedSession = providerEndedSession
    }

    /** Settle before replacing the last torn-down recognizer; another take's provider terminal never shortens it. */
    fun teardownSettleMillis(
        sessionId: Long,
        finishing: Boolean,
    ): Long = settleMillis(providerEnded = providerEndedSession == sessionId, finishing = finishing)

    /** The short settle applies only to a finish drain after a provider terminal, until a short-settle disconnect. */
    fun settleMillis(
        providerEnded: Boolean,
        finishing: Boolean,
    ): Long = conversationDictationTeardownSettleMillis(providerEnded && finishing && !disabled)

    /** Marks a generation that started before the full restart delay had passed since the last teardown. */
    fun noteGenerationStart(
        now: Long,
        releasedAt: Long?,
    ) {
        generationStartedEarly = releasedAt != null && now - releasedAt < GENERATION_RESTART_DELAY_MILLIS
    }

    /**
     * Returns true when a generation started after the short settle reports a provider disconnect.
     *
     * That provider needs longer to unbind, so this controller keeps the full delay from then on.
     */
    fun takeShortSettleDisconnect(failure: ConversationDictationFailure): Boolean {
        if (!generationStartedEarly || failure != ConversationDictationFailure.ProviderDisconnected) return false
        generationStartedEarly = false
        disabled = true
        return true
    }
}
