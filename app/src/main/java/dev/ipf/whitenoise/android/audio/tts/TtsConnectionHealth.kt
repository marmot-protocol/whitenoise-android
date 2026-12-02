package dev.ipf.whitenoise.android.audio.tts

import android.os.SystemClock

/** Tracks calls that can strand a connection while leaving it safe to stop or replace. */
internal class TtsConnectionHealth {
    val voiceRead = TtsTrackedCall()
    val languageChange = TtsTrackedCall()

    val stalled: Boolean
        get() = voiceRead.overdue || languageChange.overdue
}

/** One call lane, with a single writer at a time and a lock-free health check for Refresh. */
internal class TtsTrackedCall {
    @Volatile
    private var startedAtMs: Long? = null

    val overdue: Boolean
        get() = startedAtMs?.let { SystemClock.elapsedRealtime() - it >= STALLED_CALL_MS } ?: false

    /** Keeps waiting for audio to end outside the measured call. */
    fun <T> measure(block: () -> T): T {
        startedAtMs = SystemClock.elapsedRealtime()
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
