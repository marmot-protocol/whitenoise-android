package dev.ipf.whitenoise.android.diagnostics

/**
 * One interaction's resolved phases, as nanoseconds from its start to a presented frame's completion. A null
 * phase was not observed; nothing is imputed. [complete] is false when the interaction was replaced or capped.
 */
internal data class InteractionFrameSummary(
    val complete: Boolean,
    val firstFrameNanos: Long? = null,
    val usefulFrameNanos: Long? = null,
    val blankFrames: Int? = null,
    val settledNanos: Long? = null,
    val jankFrames: Int = 0,
    val longestFrameNanos: Long = 0L,
    val jankThroughNanos: Long = 0L,
)

/**
 * Bounded record of the frames presented after one interaction's input, all on the monotonic nanosecond clock.
 * A frame completes at its intended vsync plus its total duration. Hooks mark the Choreographer frame time of the
 * useful draw and of the settle point; the useful frame is the frame with that vsync, so it is never off by one.
 * Frames are stored in primitive arrays and the window is allocated once per interaction. Frames arrive on the
 * frame-metrics thread and marks on the main thread, so every access is synchronized.
 */
internal class InteractionFrameWindow(
    val interaction: PerformanceInteraction,
    val startNanos: Long,
    val beginNanos: Long,
    val fromInput: Boolean,
    val awaitedRowKey: Any? = null,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val intended = LongArray(capacity)
    private val vsync = LongArray(capacity)
    private val total = LongArray(capacity)
    private val deadline = LongArray(capacity)
    private var size = 0
    private var overflowed = false
    private var usefulMark = NONE
    private var usefulExact = true
    private var settledMark = NONE

    /** Adds one presented frame; frames intended before the input belong to earlier work and are ignored. */
    @Synchronized
    fun addFrame(
        intendedVsync: Long,
        vsyncNanos: Long,
        totalNanos: Long,
        deadlineNanos: Long,
    ) {
        val existing = (0 until size).firstOrNull { vsync[it] == vsyncNanos } ?: -1
        when {
            intendedVsync < startNanos -> Unit
            // Two windows can present on one vsync; the frame completes when the later one does.
            existing >= 0 -> total[existing] = maxOf(total[existing], intendedVsync + totalNanos - intended[existing])
            size == capacity -> overflowed = true
            else -> insert(intendedVsync, vsyncNanos, totalNanos, deadlineNanos)
        }
    }

    /**
     * Marks the frame whose vsync is [frameNanos] as the first useful one. When not [exact], the useful frame is the
     * latest one presented at or before [frameNanos]. Returns whether this call set the mark.
     */
    @Synchronized
    fun markUseful(
        frameNanos: Long,
        exact: Boolean = true,
    ): Boolean {
        val first = usefulMark == NONE && frameNanos > NONE
        if (first) {
            usefulMark = frameNanos
            usefulExact = exact
        }
        return first
    }

    /** Marks the frame time an explicit settle hook fired at; the settled frame is the last one presented by then. */
    @Synchronized
    fun markSettled(frameNanos: Long) {
        if (settledMark == NONE && frameNanos > NONE) settledMark = frameNanos
    }

    /**
     * Resolves the phases at [nowNanos], or returns null while one still waits for its frame. A [final] call ends
     * the interaction now: it keeps the phases already resolved and reports incomplete unless it settled.
     * Without an explicit settle hook, the interaction settles once [quietNanos] pass without a new frame.
     */
    @Synchronized
    fun resolve(
        nowNanos: Long,
        quietNanos: Long,
        final: Boolean,
    ): InteractionFrameSummary? {
        val useful = usefulIndex(nowNanos, quietNanos)
        val settled = settledIndex(nowNanos, quietNanos, useful)
        val done = !overflowed && settled >= 0 && (interaction.fling || useful >= 0)
        return if (done || final) summarize(useful, if (done) settled else -1, done) else null
    }

    private fun summarize(
        useful: Int,
        settledAt: Int,
        complete: Boolean,
    ): InteractionFrameSummary {
        // A useful frame after the settle hook means the interaction settled no earlier than that frame.
        val settled = if (settledAt >= 0) maxOf(settledAt, useful) else -1
        val through = if (settled >= 0) settled else size - 1
        var jank = 0
        var longest = 0L
        for (index in 0..through) {
            if (total[index] > deadline[index]) jank += 1
            longest = maxOf(longest, total[index])
        }
        val reportsFrames = !interaction.fling
        return InteractionFrameSummary(
            complete = complete,
            firstFrameNanos = if (reportsFrames && size > 0) sinceStart(0) else null,
            usefulFrameNanos = if (reportsFrames && useful >= 0) sinceStart(useful) else null,
            blankFrames = if (reportsFrames && useful >= 0) maxOf(useful - 1, 0) else null,
            settledNanos = if (settled >= 0) sinceStart(settled) else null,
            jankFrames = jank,
            longestFrameNanos = longest,
            jankThroughNanos = if (through >= 0) sinceStart(through) else 0L,
        )
    }

    private fun usefulIndex(
        nowNanos: Long,
        quietNanos: Long,
    ): Int =
        when {
            usefulMark == NONE -> -1
            usefulExact -> indexOfFrame(usefulMark)
            // A later frame, or a quiet period, proves that every frame up to the mark was delivered.
            (size > 0 && vsync[size - 1] > usefulMark) || nowNanos - usefulMark >= quietNanos ->
                lastIndexAtOrBefore(usefulMark)
            else -> -1
        }

    private fun settledIndex(
        nowNanos: Long,
        quietNanos: Long,
        useful: Int,
    ): Int {
        val mark = settledMark
        val quiet = size > 0 && nowNanos - (intended[size - 1] + total[size - 1]) >= quietNanos
        val markDelivered = (size > 0 && vsync[size - 1] > mark) || nowNanos - mark >= quietNanos
        return when {
            interaction.explicitSettle && mark == NONE -> -1
            interaction.explicitSettle -> if (markDelivered) lastIndexAtOrBefore(mark) else -1
            useful >= 0 && quiet -> size - 1
            else -> -1
        }
    }

    private fun insert(
        intendedVsync: Long,
        vsyncNanos: Long,
        totalNanos: Long,
        deadlineNanos: Long,
    ) {
        var at = size
        while (at > 0 && intended[at - 1] > intendedVsync) {
            intended[at] = intended[at - 1]
            vsync[at] = vsync[at - 1]
            total[at] = total[at - 1]
            deadline[at] = deadline[at - 1]
            at -= 1
        }
        intended[at] = intendedVsync
        vsync[at] = vsyncNanos
        total[at] = totalNanos
        deadline[at] = deadlineNanos
        size += 1
    }

    private fun indexOfFrame(frameNanos: Long): Int =
        (0 until size).firstOrNull { vsync[it] == frameNanos || intended[it] == frameNanos } ?: -1

    private fun lastIndexAtOrBefore(frameNanos: Long): Int =
        (size - 1 downTo 0).firstOrNull { vsync[it] <= frameNanos } ?: -1

    private fun sinceStart(index: Int): Long = (intended[index] + total[index] - startNanos).coerceAtLeast(0L)

    internal companion object {
        const val NONE = 0L

        // Two seconds at 240 Hz.
        const val DEFAULT_CAPACITY = 480
    }
}
