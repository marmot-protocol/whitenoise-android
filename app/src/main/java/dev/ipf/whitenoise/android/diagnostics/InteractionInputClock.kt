package dev.ipf.whitenoise.android.diagnostics

/**
 * Remembers the last ACTION_DOWN/ACTION_UP time of touch and key events so an interaction can start at the input
 * event instead of at its handler. Event times are uptime milliseconds (CLOCK_MONOTONIC), converted once to the
 * nanosecond clock shared with System.nanoTime, Choreographer and FrameMetrics; elapsedRealtime is never mixed in.
 * Recording is a volatile check and two field writes, with no allocation, and happens only while [isActive].
 */
internal class InteractionInputClock(
    private val isActive: () -> Boolean,
    private val onPointerUp: (Long) -> Unit = {},
) {
    @Volatile
    private var lastInputNanos = NONE

    /** Records a touch [actionMasked] at [eventTimeMillis]; an UP also reaches [onPointerUp]. */
    fun recordTouch(
        actionMasked: Int,
        eventTimeMillis: Long,
    ) {
        if (!record(actionMasked, eventTimeMillis)) return
        if (actionMasked == ACTION_UP) onPointerUp(lastInputNanos)
    }

    /** Records a key [action] at [eventTimeMillis]. */
    fun recordKey(
        action: Int,
        eventTimeMillis: Long,
    ) {
        record(action, eventTimeMillis)
    }

    /** Returns and forgets the last input time when it is at most [maxAgeNanos] before [nowNanos], else [NONE]. */
    fun consume(
        nowNanos: Long,
        maxAgeNanos: Long = MAX_INPUT_AGE_NANOS,
    ): Long {
        val input = lastInputNanos
        lastInputNanos = NONE
        return if (input != NONE && input <= nowNanos && nowNanos - input <= maxAgeNanos) input else NONE
    }

    private fun record(
        action: Int,
        eventTimeMillis: Long,
    ): Boolean {
        if (action != ACTION_DOWN && action != ACTION_UP) return false
        if (!isActive()) return false
        lastInputNanos = eventTimeMillis * NANOS_PER_MILLI
        return true
    }

    internal companion object {
        const val NONE = 0L

        // MotionEvent and KeyEvent share these action values.
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_INPUT_AGE_NANOS = 1_000L * NANOS_PER_MILLI
    }
}
