package dev.ipf.whitenoise.android.ui.conversation.media

import java.util.concurrent.TimeUnit

/** The idle limit for a started stream, [idleMs], and the longer wait for opens and first bytes, [firstByteMs]. */
internal class WatchdogLimits(
    val idleMs: Long,
    val firstByteMs: Long,
) {
    /**
     * The idle limit in nanoseconds. While [waiting] for a first byte it is what [waitedNanos] of earlier waits in the
     * same read left of the first-byte wait, and never less than the idle limit.
     */
    fun idleNanos(
        waiting: Boolean,
        waitedNanos: Long,
    ): Long {
        val idleNanos = TimeUnit.MILLISECONDS.toNanos(idleMs)
        if (!waiting) return idleNanos
        return (TimeUnit.MILLISECONDS.toNanos(firstByteMs) - waitedNanos).coerceAtLeast(idleNanos)
    }
}

/**
 * When one bounded provider read last moved, and how long it has waited for first bytes over all of its opens. One read
 * can open the same pick several times, so the opens share a single first-byte wait — otherwise a provider that blocks
 * every open would hold Send for that wait each time (#6471).
 */
internal class ProviderReadProgress(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var lastNanos = nanoTime()
    private var awaitingFirstByte = false
    private var waitedNanos = 0L

    /** Starts an open, which waits for its first byte until [byteRead]. */
    @Synchronized
    fun opened() = advance(awaiting = true)

    /** Records progress that is not a byte from the provider, so an open still waits for its first byte. */
    @Synchronized
    fun touched() = advance(awaiting = awaitingFirstByte)

    /** Records bytes from the provider, which ends any first-byte wait. */
    @Synchronized
    fun byteRead() = advance(awaiting = false)

    /** How long the read may still go without progress under [limits]. Zero or less means that it has stalled. */
    @Synchronized
    fun remainingNanos(limits: WatchdogLimits): Long {
        val sinceProgress = nanoTime() - lastNanos
        return limits.idleNanos(awaitingFirstByte, waitedNanos) - sinceProgress
    }

    /** Moves the last progress to now, adding the time since then to the wait if a first byte was still missing. */
    private fun advance(awaiting: Boolean) {
        val now = nanoTime()
        if (awaitingFirstByte) waitedNanos += now - lastNanos
        lastNanos = now
        awaitingFirstByte = awaiting
    }
}
