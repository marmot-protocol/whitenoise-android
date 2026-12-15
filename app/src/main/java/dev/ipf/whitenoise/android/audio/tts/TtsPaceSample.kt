package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** One utterance's audible length, measured from the gap between two utterance starts. */
internal data class TtsPaceSample(
    val units: Int,
    val elapsedMs: Long,
    val rate: Float,
)

/** Why a gap measured nothing. The single most useful field in a trace of this lane. */
internal enum class TtsPaceRefusal {
    NO_OPENER,
    OPENER_NEVER_COMPLETED,
    ENGINE_QUEUE_REPLACED,
    NOT_THE_NEXT_CHUNK,
    OPENER_WAS_FIRST_SPOKEN,
    SUCCESSOR_QUEUED_AFTER_OPENER_DONE,
    SEAM_WOULD_DOMINATE,
}

/** Either the sample a gap yielded, or the reason it yielded none. */
internal sealed interface TtsPaceOutcome {
    data class Measured(
        val sample: TtsPaceSample,
    ) : TtsPaceOutcome

    data class Refused(
        val reason: TtsPaceRefusal,
    ) : TtsPaceOutcome
}

/** What the controller knows about the utterance that opened a gap. */
internal data class TtsPaceGapOpener(
    /** Which engine queue it was submitted to; see [ttsPaceOutcomeOf]. */
    val epoch: Long,
    val chunkIndex: Int,
    val startedAtMs: Long,
    val rate: Float,
    /** Weighted length of the exact payload handed to the engine. */
    val units: Int,
    /** Whether the payload ends a sentence, which decides the seam. */
    val endsSentence: Boolean,
    /** Whether this was the first thing the engine spoke since it was attached. */
    val wasFirstSpokenByEngine: Boolean,
    /** Set when the engine reported this utterance done. */
    val completed: Boolean = false,
    /** Chunks the queue held at that moment; see [TtsPaceRefusal.SUCCESSOR_QUEUED_AFTER_OPENER_DONE]. */
    val chunkCountAtCompletion: Int = 0,
)

/**
 * How fast the voice actually speaks, measured between two utterance starts.
 *
 * The approximate remaining-time display uses a learned rate. Android defines
 * onStart as soon before playback, not synthesis start. Nevertheless this
 * controller has no audio playback clock: a start-to-done interval can include
 * buffering, engine stalls and callback scheduling offsets.
 *
 * For consecutive starts, writing L for the callback-to-audio offset:
 *
 *     start(k+1) − start(k) = audible(k) + seam + (L(k) − L(k+1))
 *
 * A stable offset approximately cancels for a warmed engine. This remains an
 * ETA heuristic, not measured word timing. The first engine utterance is
 * excluded because startup behavior can differ from later queued utterances.
 *
 * A gap only measures the opener when the opener really played whole and the
 * utterance now starting is the one that was queued behind it. Everything below
 * is a way for that to be false. Each has a named reason, because the useful
 * question when this lane goes quiet is never "did it measure" but "which rule
 * refused, and could it ever have been satisfied".
 *
 * **[ENGINE_QUEUE_REPLACED]** covers most of them at once. `TtsPlaybackQueue`
 * stops and re-enqueues the engine on every disruptive path — starting,
 * pausing, stopping, failing, and every requeue, which is also how a speech
 * rate change lands. The controller stamps each opener with the epoch of the
 * engine queue it was submitted to, and that one equality rejects a gap
 * straddling a pause, a stop, a skip, a rate change or a window replacement.
 * (The queue's own generation counter advances on exactly those paths plus
 * `finishPlayback`, which ends the session, so no `onStart` follows it before a
 * fresh start bumps the epoch too.)
 *
 * **[OPENER_NEVER_COMPLETED]** — a cut-short utterance's audio was discarded
 * while its weights still describe all of it, so the rate comes out
 * proportionally too fast.
 *
 * **[SUCCESSOR_QUEUED_AFTER_OPENER_DONE]** is the one contaminated case the
 * epoch cannot see. `TtsPlaybackQueue.append` adds an utterance without
 * replacing the queue, and that is normally exactly right: an auto-read message
 * arriving mid-playback really does follow the opener through the engine. But
 * when a deferred history request is in flight, the last chunk's completion
 * parks instead of ending the session, and an append arriving later lands on
 * `openerIndex + 1` after an unbounded wait. The two are separated by whether
 * the successor already existed when the opener completed.
 *
 * **[SEAM_WOULD_DOMINATE]** is the error budget. What remains in the gap after
 * the opener's audio is the seam: the engine's handover, plus the breath it
 * takes after sentence-final punctuation. That breath must be subtracted
 * because [TtsWordTimingEstimate.pauseWeightOf] deliberately does not charge
 * for it — the queue splits utterances at sentence boundaries precisely so that
 * pause falls between them — but it must NOT be subtracted when the chunker
 * split inside one long sentence, where the opener ends mid-clause and no such
 * breath exists. Modelling the seam wrong is the residual error of this whole
 * approach, and it is bounded by refusing gaps in which the seam would be a
 * large share: requiring the raw gap to be at least [MIN_SEAM_SIGNIFICANCE]
 * times the seam holds the sample's error under a quarter even for a seam that
 * is wrong by 100%, and [TtsPaceCalibrator] then blends in only a quarter of
 * each sample. The bias it replaces is ~160 ms of every utterance, with no way
 * to refuse it and no convergence.
 *
 * That floor costs something at speed, and it is worth naming: the handover
 * does not shrink with the playback rate while the speech does, so a listener
 * at 3x measures only from longer sentences. That is the right answer rather
 * than a gap to close — through a constant handover, a very short gap genuinely
 * cannot say how fast a voice is — and the bootstrap in the controller is what
 * keeps such a listener from having no rate at all.
 *
 * Fail-closed is the right bias, but only if the measurement still ARRIVES,
 * and it is worth being exact about when it first does. Every condition but the
 * cold-voice one is satisfied by construction on a straight read: the queue
 * submits the whole remainder up front, so each successor is queued behind its
 * opener, nothing is replaced, and nothing was cut short. The cold-voice rule
 * costs one utterance per ATTACHMENT, not per session - so the first
 * measurement lands on the THIRD utterance the engine speaks after it was
 * attached. In a three-sentence message that is the same message; in a chat of
 * one- and two-sentence messages it is the second or third message, because
 * the engine stays attached across them. A reader who opens the app, plays one
 * two-sentence message and stops has no gap sample, and keeps the in-process
 * bootstrap - which is what the bootstrap is for.
 */
internal fun ttsPaceOutcomeOf(
    opener: TtsPaceGapOpener?,
    startingEpoch: Long,
    startingChunkIndex: Int,
    startingAtMs: Long,
): TtsPaceOutcome {
    val refusal = opener.refusalFor(startingEpoch, startingChunkIndex, startingAtMs)
    if (refusal != null) return TtsPaceOutcome.Refused(refusal)
    val measured = requireNotNull(opener)
    return TtsPaceOutcome.Measured(
        TtsPaceSample(
            units = measured.units,
            elapsedMs = startingAtMs - measured.startedAtMs - seamMsFor(measured.endsSentence, measured.rate),
            rate = measured.rate,
        ),
    )
}

@Suppress("ReturnCount")
private fun TtsPaceGapOpener?.refusalFor(
    startingEpoch: Long,
    startingChunkIndex: Int,
    startingAtMs: Long,
): TtsPaceRefusal? {
    if (this == null || units <= 0) return TtsPaceRefusal.NO_OPENER
    if (!completed) return TtsPaceRefusal.OPENER_NEVER_COMPLETED
    if (startingEpoch != epoch) return TtsPaceRefusal.ENGINE_QUEUE_REPLACED
    if (startingChunkIndex != chunkIndex + 1) return TtsPaceRefusal.NOT_THE_NEXT_CHUNK
    if (wasFirstSpokenByEngine) return TtsPaceRefusal.OPENER_WAS_FIRST_SPOKEN
    if (chunkCountAtCompletion <= chunkIndex + 1) return TtsPaceRefusal.SUCCESSOR_QUEUED_AFTER_OPENER_DONE
    val rawGapMs = startingAtMs - startedAtMs
    if (rawGapMs < seamMsFor(endsSentence, rate) * MIN_SEAM_SIGNIFICANCE) {
        return TtsPaceRefusal.SEAM_WOULD_DOMINATE
    }
    return null
}

/**
 * The silence between two utterances, at [rate].
 *
 * The breath is only there when the opener actually ended a sentence: a chunk
 * split inside one long sentence ends mid-clause and is followed by no breath
 * at all. And it is audio, so it shortens with the speaking rate exactly as the
 * speech around it does. The handover is the engine's own machinery between two
 * utterances and does not, which is why the two are separate constants rather
 * than one number: subtracting a fixed 220 ms at 3x removes more than the
 * silence that was actually there, and over-subtracting teaches a rate that is
 * too fast.
 */
private fun seamMsFor(
    endsSentence: Boolean,
    rate: Float,
): Long {
    if (!endsSentence) return TTS_UTTERANCE_HANDOVER_MS
    val breathMs = TTS_SENTENCE_BREATH_MS / TtsWordTimingEstimate.clampRate(rate)
    return TTS_UTTERANCE_HANDOVER_MS + breathMs.toLong()
}

/**
 * Whether [text] ends a sentence, ignoring the closing punctuation that can
 * trail the character actually carrying the pause.
 */
internal fun ttsUtteranceEndsSentence(text: String): Boolean {
    val bare = text.trimEnd { it.isWhitespace() || it in SENTENCE_TRAILING_WRAPPERS }
    val last = bare.lastOrNull() ?: return false
    return last in SENTENCE_TERMINALS
}

/**
 * The engine's own gap between finishing one utterance and starting the next.
 * A seed, not a measurement: it comes from a reader that submits one utterance
 * at a time, while this queue pre-buffers the whole window, and a pre-buffered
 * handover should be the smaller of the two.
 */
internal const val TTS_UTTERANCE_HANDOVER_MS = 120L

/** The breath an engine takes after sentence-final punctuation. */
internal const val TTS_SENTENCE_BREATH_MS = 100L

/** How much larger than the seam a gap must be before the seam's error is tolerable. */
internal const val MIN_SEAM_SIGNIFICANCE = 4

private const val SENTENCE_TERMINALS = ".?!…"
private const val SENTENCE_TRAILING_WRAPPERS = ")]}\"'”’"

internal data class TtsSpeakableSource(
    val text: String,
    val useStoredContentTokens: Boolean,
)

internal fun resolveTtsSpeakableSource(
    message: AppMessageRecordFfi,
    editedText: String?,
): TtsSpeakableSource? {
    val text = MessageProjector.copyableText(message, editedText) ?: return null
    val hasActiveEdit = message.kind == 9uL && !editedText.isNullOrBlank()
    return TtsSpeakableSource(
        text = text,
        useStoredContentTokens = !hasActiveEdit && message.contentTokens.blocks.isNotEmpty(),
    )
}

/** What one call to [TtsPaceCalibrator.observe] did with the sample it was given. */
internal enum class TtsPaceObservation {
    /** Too short, or outside the plausible band: nothing was learned. */
    Rejected,

    /** Believed and blended in, but the estimate did not move enough to notice. */
    Accepted,

    /** Believed, blended in, and the estimate moved. */
    Moved,
}

/**
 * Learns how fast the installed voice actually speaks.
 *
 * The estimated word highlight is only as good as its idea of the speaking
 * rate, and a fixed constant cannot be right for every voice. What a sample is
 * — and why an utterance's own start-to-done duration is not a good one — lives
 * in [ttsPaceOutcomeOf]; this class only decides how much of a sample to
 * believe. Callback scheduling can add slack, so short samples are rejected and
 * each accepted sample is damped and clamped rather than trusted outright.
 *
 * [observe] distinguishes "rejected" from "accepted but unmoved" because the
 * caller needs both answers for different questions: whether the estimate
 * changed, and whether this voice has been measured at all. Collapsing them
 * into one Boolean means a voice whose true pace is within a hair of the value
 * already held is never recorded as measured, and re-measures from nothing in
 * every future process.
 *
 * UNITS: everything here is milliseconds per SPEECH UNIT — a tenth of a
 * syllable, the unit [TtsWordTimingEstimate] weighs words in. The rate must be
 * learned per the same unit it is spent in: a rate learned per raw character
 * while the plan spends per weighted unit runs systematically slow on every
 * digit- or acronym-carrying sentence, compounding toward the end.
 */
internal class TtsPaceCalibrator(
    initialMsPerUnitAt1x: Double = TtsWordTimingEstimate.DEFAULT_MS_PER_UNIT_AT_1X,
) {
    var msPerUnitAt1x: Double = initialMsPerUnitAt1x.coerceIn(MIN_MS_PER_UNIT, MAX_MS_PER_UNIT)
        private set

    /**
     * Feeds in one measured utterance. [unitCount] is the payload's weighted
     * length from [TtsWordTimingEstimate.weightedLengthOf] — never a character
     * count — and [elapsedMs] is the audible time that payload took at [rate].
     */
    @Suppress("ReturnCount")
    fun observe(
        unitCount: Int,
        elapsedMs: Long,
        rate: Float,
    ): TtsPaceObservation {
        if (unitCount < MIN_SAMPLE_UNITS || elapsedMs < MIN_SAMPLE_MS) return TtsPaceObservation.Rejected
        val at1x = elapsedMs * TtsWordTimingEstimate.clampRate(rate) / unitCount
        if (at1x < MIN_MS_PER_UNIT || at1x > MAX_MS_PER_UNIT) return TtsPaceObservation.Rejected
        val blended = msPerUnitAt1x * (1 - WEIGHT) + at1x * WEIGHT
        val next = blended.coerceIn(MIN_MS_PER_UNIT, MAX_MS_PER_UNIT)
        val moved = abs(next - msPerUnitAt1x) > MOVE_THRESHOLD
        msPerUnitAt1x = next
        return if (moved) TtsPaceObservation.Moved else TtsPaceObservation.Accepted
    }

    /** A different engine is a different voice; forget what the old one taught. */
    fun reset(msPerUnitAt1x: Double = TtsWordTimingEstimate.DEFAULT_MS_PER_UNIT_AT_1X) {
        this.msPerUnitAt1x = msPerUnitAt1x.coerceIn(MIN_MS_PER_UNIT, MAX_MS_PER_UNIT)
    }

    private companion object {
        /**
         * How much of one measurement to believe. Low, because a single
         * utterance's sample can be stretched by anything the device happens
         * to be doing.
         */
        const val WEIGHT = 0.25

        /** Below ~6 syllables an utterance is too short for its duration to say much. */
        const val MIN_SAMPLE_UNITS = 60

        /**
         * A wall-clock floor against callback jitter. It is deliberately NOT
         * rate-normalised: it guards against scheduling slack, which is real
         * time and does not shrink because the voice is speaking faster. Each
         * caller states its own accuracy budget on top of this.
         */
        const val MIN_SAMPLE_MS = 400L

        /**
         * The band the learned rate may occupy, around the 17.5 default: ~90 ms
         * to ~400 ms per syllable at 1x covers every plausible system voice,
         * while a measurement outside it is a corrupted sample, not a discovery.
         */
        const val MIN_MS_PER_UNIT = 9.0
        const val MAX_MS_PER_UNIT = 40.0

        const val MOVE_THRESHOLD = 0.1
    }
}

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
