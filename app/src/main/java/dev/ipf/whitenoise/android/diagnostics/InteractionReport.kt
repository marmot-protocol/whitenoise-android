package dev.ipf.whitenoise.android.diagnostics

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * Writes one resolved interaction as WNPerf phases. Every frame phase is measured from the input to that frame's
 * completion, so `elapsed_ms` and `duration_ms` agree; a phase that was not observed is not written.
 */
internal object InteractionReport {
    fun emit(
        trace: PerformanceTrace?,
        window: InteractionFrameWindow,
        summary: InteractionFrameSummary,
    ) {
        if (!window.interaction.fling) {
            val dispatch = if (window.fromInput) millis(window.beginNanos - window.startNanos) else 0L
            val count = if (window.fromInput) 1 else 0
            PerformanceDiagnostics.record(trace, PerformancePhase.INPUT_DISPATCH, dispatch, dispatch, count = count)
        }
        summary.firstFrameNanos?.let { frame(trace, PerformancePhase.FIRST_FRAME, it) }
        summary.usefulFrameNanos?.let { frame(trace, PerformancePhase.USEFUL_FRAME, it) }
        summary.blankFrames?.let {
            val useful = millis(summary.usefulFrameNanos ?: 0L)
            PerformanceDiagnostics.record(trace, PerformancePhase.BLANK_FRAMES, useful, count = it)
        }
        summary.settledNanos?.let { frame(trace, PerformancePhase.SETTLED, it) }
        PerformanceDiagnostics.record(
            trace = trace,
            phase = PerformancePhase.JANK_SUMMARY,
            elapsedMs = millis(summary.settledNanos ?: summary.jankThroughNanos),
            durationMs = millis(summary.longestFrameNanos),
            result = if (summary.complete) PerformanceResult.SUCCESS else PerformanceResult.DROPPED,
            count = summary.jankFrames,
        )
    }

    /** Reports how long one loading indicator stayed on screen, under the open interaction when there is one. */
    fun loadingVisible(
        kind: PerformancePerceivedLoading,
        visibleNanos: Long,
    ) {
        val trace =
            PerformanceDiagnostics.begin(
                PerformanceOperation.INTERACTION,
                interaction = InteractionSession.window?.interaction,
            )
        val visible = millis(visibleNanos)
        PerformanceDiagnostics.record(
            trace = trace,
            phase = PerformancePhase.LOADING_VISIBLE,
            elapsedMs = visible,
            durationMs = visible,
            count = 1,
            perceivedLoading = kind,
        )
    }

    private fun frame(
        trace: PerformanceTrace?,
        phase: PerformancePhase,
        nanos: Long,
    ) = PerformanceDiagnostics.record(trace, phase, millis(nanos), millis(nanos))

    private fun millis(nanos: Long): Long = nanos.coerceAtLeast(0L) / NANOS_PER_MILLI
}
