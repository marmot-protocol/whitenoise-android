package dev.ipf.whitenoise.android.ui.common

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Lets a shared native gate tell [SearchTypingPause.measure] when a queued search actually acquires the gate, so time
 * spent waiting behind another operation is not recorded as native read time.
 */
internal class SearchWorkClock(
    private val onWait: () -> Unit,
    private val onStart: () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** Notes that the coroutine has started waiting on an external gate. */
    fun markWaiting() = onWait()

    /** Notes that the coroutine acquired the external gate and started native work. */
    fun markStarted() = onStart()

    companion object Key : CoroutineContext.Key<SearchWorkClock>
}

/**
 * How long a search of on-device data waits after a keystroke, so a fast typist does not start one per letter.
 * The wait is as long as the field's last representative read took, or a slower one since: short where reads are
 * quick, and up to the caller's longest wait where they are slow, so typing starts few reads that nobody needs.
 * One instance belongs to one search field; its reads may run on any thread.
 *
 * Only the read that can show a result starts this early. Whatever a search reads beyond it waits for [untilSettled],
 * so letters typed on the way to a word do not page through the history.
 *
 * @param firstTextSettles whether the first text after an empty field counts as settled at once. Otherwise it settles
 *   after the longest wait like any other, and also waits that long before its first read where reads are slow.
 */
internal class SearchTypingPause(
    private val clock: TimeSource = TimeSource.Monotonic,
    private val firstTextSettles: Boolean = true,
) {
    /** The text the last search was asked for. */
    var lastText: String = ""
        private set

    private val reading = Mutex()

    @Volatile
    private var lastReadMillis: Long? = null

    /** Whether a read has set the wait yet. Until then every text but the first waits the longest. */
    val knowsReadTime: Boolean get() = lastReadMillis != null

    /** The last text's keystroke: when it was, whether the field was empty before, and the caller's longest wait. */
    private class Keystroke(
        val at: TimeMark,
        val startsTyping: Boolean,
        val longestMillis: Long,
    )

    @Volatile
    private var lastKeystroke = Keystroke(clock.markNow(), startsTyping = true, longestMillis = 0L)

    /**
     * The wait before searching for [text], at most [longestMillis]. The first text after an empty field does not
     * wait, unless it settles late and reads are known to be slow. Until a read has finished, a later text waits
     * [longestMillis].
     */
    fun millisBefore(
        text: String,
        longestMillis: Long,
    ): Long {
        lastKeystroke = Keystroke(clock.markNow(), startsTyping = lastText.isBlank(), longestMillis)
        lastText = text
        return lastKeystroke.waitMillis()
    }

    /** The wait after this keystroke, judged by the reads that have ended so far. */
    private fun Keystroke.waitMillis(): Long {
        val slow = (lastReadMillis ?: 0L) >= longestMillis
        if (startsTyping && (firstTextSettles || !slow)) return 0L
        return (lastReadMillis ?: longestMillis).coerceAtLeast(SHORTEST_MILLIS).coerceAtMost(longestMillis)
    }

    /** Waits until the last text has stood for the longest wait, which is when a fixed pause would have ended. */
    suspend fun untilSettled() {
        with(lastKeystroke) { delayUntil(at, if (startsTyping && firstTextSettles) 0L else longestMillis) }
    }

    /** Waits until [millis] after [from], or not at all if that has passed. */
    private suspend fun delayUntil(
        from: TimeMark,
        millis: Long,
    ) = delay(millis.milliseconds - from.elapsedNow())

    /** Treats the next text as the first one again, after the search was closed. */
    fun forgetText() {
        lastText = ""
    }

    /**
     * Runs the part of a search that a newer keystroke cannot interrupt and remembers its time. One read runs at a
     * time: the next one waits for a replaced one to end, and never starts if it is replaced too. Its text chose a
     * wait before that read had ended, so it first waits out what is now left of it. The replaced search ends here.
     *
     * A read that was replaced or failed would have taken at least that long, so it can lengthen the next wait but
     * never shorten it. The same goes for a result that is not [representative] of how long the next text may take.
     */
    suspend fun <T> measure(
        representative: (T) -> Boolean = { true },
        read: suspend () -> T,
    ): T {
        val result =
            reading.withLock {
                with(lastKeystroke) { delayUntil(at, waitMillis()) }
                var started = clock.markNow()
                var waitingForGate = false
                var workStarted = false
                var counts = false
                try {
                    withContext(
                        SearchWorkClock(
                            onWait = { waitingForGate = true },
                            onStart = {
                                workStarted = true
                                started = clock.markNow()
                            },
                        ),
                    ) {
                        read().also { counts = representative(it) }
                    }
                } finally {
                    if (!waitingForGate || workStarted) {
                        val took = started.elapsedNow().inWholeMilliseconds
                        lastReadMillis = if (counts) took else lastReadMillis?.coerceAtLeast(took)
                    }
                }
            }
        currentCoroutineContext().ensureActive()
        return result
    }

    private companion object {
        // Shorter than the gap between two letters of most typists, long enough to skip a burst.
        const val SHORTEST_MILLIS = 80L
    }
}
