package dev.ipf.whitenoise.android.audio.tts

import android.os.SystemClock

/** Tracks calls and stalls that can strand a connection while leaving it safe to stop or replace. */
internal class TtsConnectionHealth(
    clock: () -> Long = SystemClock::elapsedRealtime,
) {
    val voiceRead = TtsTrackedCall(clock)
    val languageChange = TtsTrackedCall(clock)

    @Volatile
    private var playbackStalled = false

    @Volatile
    private var catalogueOpenAbandoned: () -> Boolean = { false }

    val stalled: Boolean
        get() {
            val callOverdue = voiceRead.overdue || languageChange.overdue
            return playbackStalled || callOverdue || catalogueOpenAbandoned()
        }

    /** Marks this connection unhealthy after a confirmed silent playback stall so refresh replaces it. */
    fun markPlaybackStalled() {
        playbackStalled = true
    }

    /** Reports a permanently abandoned catalogue open into connection health so refresh/retry replaces the handle. */
    fun observeCatalogueAbandoned(isAbandoned: () -> Boolean) {
        catalogueOpenAbandoned = isAbandoned
    }
}

/** One call lane, with a single writer at a time and a lock-free health check for Refresh. */
internal class TtsTrackedCall(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile
    private var startedAtMs: Long? = null

    val overdue: Boolean
        get() = startedAtMs?.let { clock() - it >= STALLED_CALL_MS } ?: false

    /** Keeps waiting for audio to end outside the measured call. */
    fun <T> measure(block: () -> T): T {
        startedAtMs = clock()
        return try {
            block()
        } finally {
            startedAtMs = null
        }
    }

    private companion object {
        /** Allows the catalogue's five-second startup window and time for the voice read that follows. */
        const val STALLED_CALL_MS = 10_000L
    }
}
