package dev.ipf.whitenoise.android.audio.tts

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Marks a sentence whose voice changed during its check, so it checks again against the new voice. */
internal const val RECHECK_VOICE = Int.MIN_VALUE

/** How long an idle hand-off worker keeps its thread. */
private const val HAND_OFF_IDLE_SECONDS = 30L

/**
 * Outcome of one voice check plus any fresh post-read services snapshot to reuse immediately.
 * [lastWaitingSubmission] is set when the check read the playback connection: the newest sentence submitted before
 * that read.
 */
internal class VoiceCheckResult(
    val allowed: Boolean?,
    val postReadServices: TtsServicesSnapshot? = null,
    val lastWaitingSubmission: Long? = null,
)

/** One sentence awaiting hand-off, numbered in the order the queue submitted it. */
internal class PendingSentence(
    val text: String,
    val utteranceId: String,
    val params: Bundle?,
    val rate: Float?,
    val submission: Long,
)

/**
 * A voice check that read the silent playback connection, kept for the sentences already waiting behind it, so they
 * are handed over with it instead of each waiting for silence again. It covers submissions up to [lastSubmission],
 * none of them submitted after the voice was read. It holds while [queueIsCurrent] does, so a stop ends it, and while
 * the voice version is unchanged, so a language or voice change ends it.
 */
internal class PlaybackVoiceCheck(
    private val queueIsCurrent: () -> Boolean,
    private val voiceVersion: Long,
    private val lastSubmission: Long,
) {
    /** Whether this check still stands for [submission] under [currentVoiceVersion]. */
    fun covers(
        submission: Long,
        currentVoiceVersion: Long,
    ): Boolean = submission <= lastSubmission && voiceVersion == currentVoiceVersion && queueIsCurrent()
}

/** Callbacks used to verify offline voice identity on catalogue or playback-connection routes. */
internal data class OfflineVoiceChecks(
    val current: () -> Boolean,
    val awaitPlaybackSilent: () -> Boolean,
    val playbackVoice: () -> Voice?,
    val playbackVoices: () -> Set<Voice>?,
    val readCatalogue: () -> TtsVoiceRead?,
    val lastSubmission: () -> Long,
)

/** Checks the voice with the catalogue, or over the playback connection when the catalogue cannot vouch for it. */
internal fun stillListsOffline(
    applied: Voice?,
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): VoiceCheckResult =
    when (val read = checks.readCatalogue() ?: TtsVoiceRead.EngineUnverified) {
        is TtsVoiceRead.Listed -> VoiceCheckResult(read.voices.confirmsUniqueOffline(applied), read.postReadServices)
        TtsVoiceRead.EngineUnverified -> checkOverPlayback(applied, appliedKey, checks)
        TtsVoiceRead.Unreadable -> VoiceCheckResult(false)
    }

/** Waits for silence, notes which sentences are waiting by then, and reads the voice over the playback connection. */
private fun checkOverPlayback(
    applied: Voice?,
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): VoiceCheckResult {
    if (!checks.awaitPlaybackSilent()) return VoiceCheckResult(null)
    // Taken before the read, so a sentence submitted from here on gets a check of its own.
    val waiting = checks.lastSubmission()
    val allowed = verifyUnverifiedPlaybackVoice(applied, appliedKey, checks)
    return VoiceCheckResult(allowed, lastWaitingSubmission = waiting)
}

/**
 * Confirms the voice over the playback connection, loading its voice list once: Android answers a current-voice call by
 * loading that list too, so the current voice is asked for only when no applied voice is known. Null once stopped.
 */
@Suppress("ReturnCount")
private fun verifyUnverifiedPlaybackVoice(
    applied: Voice?,
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): Boolean? {
    if (!checks.current()) return null
    val expected = applied ?: currentOfflineVoice(appliedKey, checks) ?: return false
    if (!checks.current()) return null
    return checks.playbackVoices()?.confirmsUniqueOffline(expected) == true
}

/** The playback connection's current voice, when it is installed offline and matches any saved [appliedKey]. */
private fun currentOfflineVoice(
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): Voice? =
    checks.playbackVoice()?.takeIf { voice ->
        voice.isInstalledOffline() && (appliedKey == null || voice.matchesVoiceKey(appliedKey))
    }

/**
 * A worker of one engine's own that hands its sentences to the speech service in order, off the main thread, so a voice
 * lookup stuck on a replaced engine never holds up the next one. Its thread ends once idle.
 */
@Suppress("MissingUseCall") // Daemon worker thread auto-retires after idle timeout; returned to caller as Executor.
internal fun newHandOffWorker(): Executor =
    ThreadPoolExecutor(0, 1, HAND_OFF_IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "tts-hand-off").apply { isDaemon = true }
    }

@Suppress("MissingUseCall") // Shared daemon pool auto-retires idle threads after timeout.
private val frameworkStopExecutor: Executor =
    ThreadPoolExecutor(0, Int.MAX_VALUE, HAND_OFF_IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "tts-stop").apply { isDaemon = true }
    }

/** Runs framework [TextToSpeech.stop] with a bounded wait so a wedged binder IPC cannot deadlock the controller. */
@Suppress("SwallowedException")
internal fun runBoundedFrameworkStop(
    timeoutMs: Long,
    action: () -> Int,
): Int? =
    try {
        CompletableFuture.supplyAsync(action, frameworkStopExecutor).get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: ExecutionException) {
        TextToSpeech.ERROR
    }

/**
 * The utterances the playback connection accepted and has not yet finished, failed or stopped. They are known only
 * while the queue's listener reports their ends; until then any of them may be audible.
 */
internal class PlaybackActivity {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /** Optional hook invoked right as a waiter enters [awaitSilent]'s blocking wait (deterministic testing). */
    @Volatile
    var onAwaitEntered: (() -> Unit)? = null

    /** Guarded by [lock]. */
    private val active = mutableSetOf<String>()

    /** Guarded by [lock]. Whether a listener reports each utterance's end. */
    private var tracking = false

    /** Guarded by [lock]. The threads still reporting an ended utterance to the queue. */
    private val reporting = mutableListOf<Thread>()

    /** Starts or stops tracking with the queue's listener. Without it, no utterance can be known to have ended. */
    fun track(listening: Boolean) =
        lock.withLock {
            tracking = listening
            active.clear()
            changed.signalAll()
        }

    /** Records an utterance about to be handed to the playback connection. */
    fun started(utteranceId: String) =
        lock.withLock {
            if (tracking) active += utteranceId
        }

    /**
     * Records that the playback connection finished, failed or stopped [utteranceId], then runs [report]. The
     * utterance is silent before [report] runs, so a language change made from it does not wait for it.
     */
    fun finished(
        utteranceId: String?,
        report: () -> Unit = {},
    ) {
        val reporter = Thread.currentThread()
        lock.withLock {
            reporting += reporter
            if (active.remove(utteranceId)) changed.signalAll()
        }
        try {
            report()
        } finally {
            lock.withLock {
                reporting -= reporter
                changed.signalAll()
            }
        }
    }

    /** Whether an accepted utterance may still be audible. Without a listener reporting their ends, any may be. */
    fun mayBeAudible(): Boolean = lock.withLock { !tracking || active.isNotEmpty() }

    /**
     * Waits until no accepted utterance is audible, or until [current] reports its queue stopped. True when the
     * connection is silent and the queue still current. [afterReports] also waits for the reports of ended
     * utterances, as the queue submits its next sentence from them, except one this thread is itself inside.
     */
    fun awaitSilent(
        current: () -> Boolean,
        afterReports: Boolean = false,
    ): Boolean =
        lock.withLock {
            while (isBusy(afterReports) && current()) {
                onAwaitEntered?.invoke()
                changed.await()
            }
            current()
        }

    /** Whether an utterance may be audible or, with [afterReports], another thread is reporting one. Holds [lock]. */
    private fun isBusy(afterReports: Boolean): Boolean {
        val reportedElsewhere = afterReports && reporting.any { it !== Thread.currentThread() }
        return active.isNotEmpty() || reportedElsewhere
    }

    /** Forgets every utterance once a stop has silenced them, and wakes waiting checks and language changes. */
    fun clear() =
        lock.withLock {
            active.clear()
            changed.signalAll()
        }
}

/**
 * What one language change did on the playback connection. [applied] is false when Android kept its current language
 * and voice, and then nothing else is recorded. [refused] marks a language without an installed offline voice.
 */
internal class LanguageChange(
    val status: Int,
    val applied: Boolean = false,
    val locale: Locale? = null,
    val voice: Voice? = null,
    val voiceKey: TtsVoiceKey? = null,
    val enforceOfflineVoice: Boolean? = null,
    val refused: Boolean = false,
)

internal fun androidTtsProgressListener(
    onStart: (String?) -> Unit,
    onDone: (String?) -> Unit,
    onError: (String?, Int) -> Unit,
    onRangeStart: (String?, Int, Int, Int) -> Unit,
    onStop: (String?, Boolean) -> Unit,
): UtteranceProgressListener =
    object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            onStart(utteranceId)
        }

        override fun onDone(utteranceId: String?) {
            onDone(utteranceId)
        }

        override fun onStop(
            utteranceId: String?,
            interrupted: Boolean,
        ) {
            onStop(utteranceId, interrupted)
        }

        override fun onRangeStart(
            utteranceId: String?,
            start: Int,
            end: Int,
            frame: Int,
        ) {
            onRangeStart(utteranceId, start, end, frame)
        }

        @Deprecated("Framework fallback without a detailed error code")
        override fun onError(utteranceId: String?) {
            onError(utteranceId, TextToSpeech.ERROR)
        }

        override fun onError(
            utteranceId: String?,
            errorCode: Int,
        ) {
            onError(utteranceId, errorCode)
        }
    }
