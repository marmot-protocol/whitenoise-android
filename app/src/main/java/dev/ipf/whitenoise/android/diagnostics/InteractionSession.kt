package dev.ipf.whitenoise.android.diagnostics

import android.os.Handler
import android.os.Looper
import android.view.Choreographer

/**
 * Owns the single open interaction window on the main thread. Opening another interaction flushes the previous
 * one with whatever it resolved so far. While a window is open, a Choreographer callback keeps [frameNanos] at the
 * current frame's time so draw hooks can name their frame, and a short tick resolves the window until it settles
 * or reaches the two-second cap.
 */
internal object InteractionSession {
    const val CAP_NANOS = 2_000_000_000L
    const val QUIET_NANOS = 100_000_000L
    private const val TICK_MILLIS = 50L
    private const val DEFAULT_FRAME_INTERVAL_NANOS = 16_666_667L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    var window: InteractionFrameWindow? = null
        private set
    private var trace: PerformanceTrace? = null

    /** Choreographer frame time of the frame being produced, valid only while a window is open. */
    @Volatile
    var frameNanos = 0L
        private set

    /** Latest frame deadline reported by the frame-metrics thread, used for synthetic popup frames. */
    @Volatile
    var deadlineNanos = DEFAULT_FRAME_INTERVAL_NANOS
        private set
    private var clockPosted = false
    private val frameClock =
        Choreographer.FrameCallback { nanos ->
            frameNanos = nanos
            clockPosted = false
            if (window != null) postClock()
        }
    private val tick = Runnable { evaluate(final = false) }

    /** Monotonic clock for the cap and quiet checks; tests drive it past the cap. */
    var nanoClock: () -> Long = System::nanoTime

    /** Opens [next] on the main thread, ending the open interaction first. */
    fun open(next: InteractionFrameWindow) {
        if (Looper.myLooper() == Looper.getMainLooper()) openOnMain(next) else mainHandler.post { openOnMain(next) }
    }

    /** Drops [stale] without output, for example a drag released without a fling. */
    fun discard(stale: InteractionFrameWindow) {
        if (window !== stale) return
        mainHandler.removeCallbacks(tick)
        window = null
        trace = null
    }

    /** Adds one frame-metrics frame to the open window; runs on the frame-metrics thread. */
    fun onFrame(
        intendedVsync: Long,
        vsyncNanos: Long,
        totalNanos: Long,
        deadline: Long,
    ) {
        deadlineNanos = deadline
        window?.addFrame(intendedVsync, vsyncNanos, totalNanos, deadline)
    }

    private fun openOnMain(next: InteractionFrameWindow) {
        evaluate(final = true)
        val started = PerformanceDiagnostics.begin(PerformanceOperation.INTERACTION, interaction = next.interaction)
        if (started != null) {
            trace = started
            window = next
            postClock()
            mainHandler.postDelayed(tick, TICK_MILLIS)
        }
    }

    /** Resolves the open window at [nanoClock], emitting it once done or capped; the tick calls it every 50 ms. */
    fun evaluate(final: Boolean) {
        val current = window ?: return
        val now = nanoClock()
        mainHandler.removeCallbacks(tick)
        val summary = current.resolve(now, QUIET_NANOS, final || now - current.startNanos >= CAP_NANOS)
        if (summary == null) {
            mainHandler.postDelayed(tick, TICK_MILLIS)
        } else {
            val finished = trace
            window = null
            trace = null
            InteractionReport.emit(finished, current, summary)
        }
    }

    private fun postClock() {
        if (clockPosted) return
        clockPosted = true
        Choreographer.getInstance().postFrameCallback(frameClock)
    }
}
