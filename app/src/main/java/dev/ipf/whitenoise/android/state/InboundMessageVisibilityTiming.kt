package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

/** Owns one inbound visibility sample on the main thread while settings can cover the transcript. */
internal class InboundMessageVisibilityTiming(
    private val nowMs: () -> Long,
) {
    private val attempt = HostPerformanceAttemptSlot()
    private var transcriptCovered = true
    private var lastUncoveredAtMs = Long.MIN_VALUE

    /** Identifies the admitted attempt a Compose frame is allowed to settle. */
    var generation by mutableLongStateOf(0L)
        private set

    /** Tracks the committed route and drops its pending sample when the transcript stops being shown. */
    fun setTranscriptCovered(covered: Boolean) {
        if (transcriptCovered == covered) return
        transcriptCovered = covered
        if (covered) {
            cancel()
        } else {
            lastUncoveredAtMs = nowMs()
        }
    }

    /** Starts timing only when the whole batch arrived during the current visible interval. */
    fun begin(
        receiptTimes: LongRange,
        beginAttempt: (Long) -> HostPerformanceAttempt,
    ) {
        // A coalesced window can carry a row from an earlier receipt. Exclude batches that
        // cross the uncovering edge, including receipts in the same clock tick as that edge.
        if (transcriptCovered || receiptTimes.first <= lastUncoveredAtMs) return
        attempt.replace(beginAttempt(receiptTimes.last))
        generation += 1
    }

    /** Settles only the attempt captured before Compose waited for its visible frame. */
    fun visible(expectedGeneration: Long) {
        if (!transcriptCovered && generation == expectedGeneration) attempt.success()
    }

    /** Retires a pending sample when its conversation or transcript leaves. */
    fun cancel() {
        attempt.cancel()
    }
}
