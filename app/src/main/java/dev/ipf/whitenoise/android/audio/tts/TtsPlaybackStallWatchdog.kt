package dev.ipf.whitenoise.android.audio.tts

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Cancellable handle for one armed stall timer. */
internal fun interface TtsStallTimerHandle {
    fun cancel()
}

/** Schedules delayed stall checks; production uses a daemon executor and tests inject a fake clock. */
internal fun interface TtsStallScheduler {
    fun schedule(
        delayMs: Long,
        action: () -> Unit,
    ): TtsStallTimerHandle
}

/**
 * Conservative, generation-scoped stall watchdog for active speech playback.
 *
 * Never infers spoken words from elapsed time: missing native word ranges are a supported engine
 * capability difference. This watchdog only detects an engine that stops delivering lifecycle
 * progress altogether, transitioning it to recoverable pause.
 *
 * Lock order: callers always hold [TtsController]'s monitor before calling [consumeIfCurrent] or
 * any arm/cancel method. Timer callbacks deliver [token] without pre-consuming it so the
 * controller revalidates ownership atomically under its own monitor.
 */
@Suppress("LongParameterList")
internal class TtsPlaybackStallWatchdog(
    private val scheduler: TtsStallScheduler = DefaultTtsStallScheduler,
    private val handOffTimeoutMs: Long = DEFAULT_HANDOFF_TIMEOUT_MS,
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
    private val minTerminalTimeoutMs: Long = DEFAULT_MIN_TERMINAL_TIMEOUT_MS,
    private val msPerCharAt1x: Long = DEFAULT_MS_PER_CHAR_AT_1X,
    private val rangeInactivityTimeoutMs: Long = DEFAULT_RANGE_INACTIVITY_TIMEOUT_MS,
    private val onStall: (token: Long, generation: Long, chunkIndex: Int) -> Unit,
) {
    private val lock = Any()
    private var activeGeneration: Long = -1L
    private var activeChunkIndex: Int = -1
    private var token: Long = 0L
    private var handle: TtsStallTimerHandle? = null

    /** Arms the bounded handoff deadline before async framework `speak()` acceptance is confirmed. */
    fun armHandOff(
        generation: Long,
        chunkIndex: Int,
    ) {
        arm(generation, chunkIndex, handOffTimeoutMs)
    }

    /** Arms the startup deadline after framework `speak()` acceptance while awaiting `onStart`. */
    fun armStartup(
        generation: Long,
        chunkIndex: Int,
    ) {
        arm(generation, chunkIndex, startupTimeoutMs)
    }

    /** Arms the conservative terminal deadline after `onStart`, scaled by chunk length and speed. */
    fun armTerminal(
        generation: Long,
        chunkIndex: Int,
        chunkCharCount: Int,
        speechRate: Float,
    ) {
        arm(generation, chunkIndex, terminalTimeoutMs(chunkCharCount, speechRate))
    }

    /** Renews a conservative deadline after forward `onRangeStart`, preserving remaining slow-rate allowance. */
    fun armRangeActivity(
        generation: Long,
        chunkIndex: Int,
        remainingChars: Int,
        speechRate: Float,
    ) {
        val remainingAllowance = terminalTimeoutMs(remainingChars, speechRate)
        arm(generation, chunkIndex, maxOf(rangeInactivityTimeoutMs, remainingAllowance))
    }

    /**
     * Atomically validates and consumes [firedToken] under the controller monitor. Returns false if
     * any newer arm/cancel superseded the timer before the controller lock was acquired.
     */
    fun consumeIfCurrent(
        firedToken: Long,
        generation: Long,
        chunkIndex: Int,
    ): Boolean =
        synchronized(lock) {
            val current =
                token == firedToken &&
                    activeGeneration == generation &&
                    activeChunkIndex == chunkIndex
            if (current) {
                token += 1L
                activeGeneration = -1L
                activeChunkIndex = -1
                handle = null
            }
            current
        }

    /** Cancels any armed stall check when playback pauses, stops, parks, or completes. */
    fun cancel() {
        val previous =
            synchronized(lock) {
                token += 1L
                activeGeneration = -1L
                activeChunkIndex = -1
                handle.also { handle = null }
            }
        previous?.cancel()
    }

    /** Computes a generous uncapped upper bound covering supported chunk lengths and 0.1x speeds. */
    internal fun terminalTimeoutMs(
        chunkCharCount: Int,
        speechRate: Float,
    ): Long {
        val safeRate = speechRate.takeIf { it.isFinite() && it > 0f }?.coerceIn(MIN_RATE, MAX_RATE) ?: 1f
        val scaled = ((chunkCharCount.coerceAtLeast(1).toDouble() * msPerCharAt1x) / safeRate).toLong()
        return maxOf(minTerminalTimeoutMs, scaled)
    }

    private fun arm(
        generation: Long,
        chunkIndex: Int,
        delayMs: Long,
    ) {
        val armedToken: Long
        val previous: TtsStallTimerHandle?
        synchronized(lock) {
            token += 1L
            armedToken = token
            activeGeneration = generation
            activeChunkIndex = chunkIndex
            previous = handle
            handle = null
        }
        previous?.cancel()
        val scheduled =
            scheduler.schedule(delayMs) {
                onStall(armedToken, generation, chunkIndex)
            }
        val cancelLate =
            synchronized(lock) {
                if (token == armedToken) {
                    handle = scheduled
                    false
                } else {
                    true
                }
            }
        if (cancelLate) scheduled.cancel()
    }

    internal companion object {
        /** Generous ceiling covering catalogue open + read + voice check before framework speak(). */
        const val DEFAULT_HANDOFF_TIMEOUT_MS = 25_000L
        const val DEFAULT_STARTUP_TIMEOUT_MS = 10_000L
        const val DEFAULT_MIN_TERMINAL_TIMEOUT_MS = 15_000L
        const val DEFAULT_MS_PER_CHAR_AT_1X = 250L
        const val DEFAULT_RANGE_INACTIVITY_TIMEOUT_MS = 30_000L
        private const val MIN_RATE = 0.1f
        private const val MAX_RATE = 10f
    }
}

private object DefaultTtsStallScheduler : TtsStallScheduler {
    private const val IDLE_SECONDS = 30L

    @Suppress("MissingUseCall") // Process-wide daemon watchdog executor with idle thread timeout.
    private val executor: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "tts-stall-watchdog").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(IDLE_SECONDS, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    override fun schedule(
        delayMs: Long,
        action: () -> Unit,
    ): TtsStallTimerHandle {
        val future = executor.schedule(action, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return TtsStallTimerHandle { future.cancel(false) }
    }
}
