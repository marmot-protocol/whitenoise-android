package dev.ipf.whitenoise.android.diagnostics

import android.view.View
import android.view.ViewTreeObserver
import dev.ipf.whitenoise.android.BuildConfig

/**
 * Hooks for `op=interaction` probes. Each hook is a build flag and a volatile read unless a diagnostics session
 * is open, and none of them changes what the user sees. Begins start at the last touch or key event recorded by
 * [inputClock] when it is recent, else at the hook itself.
 */
internal object InteractionPerformance {
    private const val MIN_FLING_NANOS = 50_000_000L

    val inputClock = InteractionInputClock(::sessionOpen, ::beginFling)

    @Volatile
    private var flingCandidate: PerformanceInteraction? = null

    /** True while a local diagnostics session is open; a build flag and a volatile read. */
    val sessionOpen: Boolean
        get() = BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS && PerformanceDiagnostics.isSessionOpen()

    /** True only while an interaction window collects frames. */
    val collecting: Boolean
        get() = BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS && InteractionSession.window != null

    /** The list key of the row whose first draw ends the open interaction, if it waits for one. */
    val awaitedRowKey: Any?
        get() = if (BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) InteractionSession.window?.awaitedRowKey else null

    /** Begins [kind]; when [fromInput] it starts at the input that caused it. [rowKey] names the row to wait for. */
    fun begin(
        kind: PerformanceInteraction,
        fromInput: Boolean = true,
        rowKey: Any? = null,
    ) {
        if (!sessionOpen || (kind.coalesces && matching(kind) != null)) return
        val now = System.nanoTime()
        val input = inputClock.consume(now)
        val useInput = fromInput && input != InteractionInputClock.NONE
        InteractionSession.open(
            InteractionFrameWindow(kind, if (useInput) input else now, now, useInput, rowKey),
        )
    }

    /**
     * Marks the frame being drawn as [kind]'s useful frame. A hook that runs after its frame passes
     * [previousFrame], so the useful frame is the last one presented before the current frame.
     */
    fun usefulFrame(
        kind: PerformanceInteraction,
        previousFrame: Boolean = false,
    ) {
        val window = matching(kind) ?: return
        val frame = InteractionSession.frameNanos
        if (previousFrame) window.markUseful(frame - 1L, exact = false) else window.markUseful(frame)
    }

    /**
     * Marks the next frame the popup window holding [view] draws as [kind]'s useful frame. Call it before that
     * frame's draw, from composition or attach: the probe runs at pre-draw, because a frame commit callback
     * registered during a draw only fires after the following one.
     */
    fun armPopupFrame(
        kind: PerformanceInteraction,
        view: View,
    ) {
        val window = matching(kind) ?: return
        view.viewTreeObserver.addOnPreDrawListener(PopupUsefulFrameProbe(window, view))
    }

    /** Marks [kind] settled at [frameNanos], the frame time at which its route or scroll came to rest. */
    fun settled(
        kind: PerformanceInteraction,
        frameNanos: Long = InteractionSession.frameNanos,
    ) {
        matching(kind)?.markSettled(frameNanos)
    }

    /** Whether the open interaction waits for a conversation route to settle. */
    fun awaitsRouteSettle(): Boolean {
        val chat = matching(PerformanceInteraction.CHAT_OPEN) ?: matching(PerformanceInteraction.BACK_TO_LIST)
        return chat != null
    }

    /** A drag started on [kind]'s list; releasing it while it still scrolls begins a fling. */
    fun armFling(kind: PerformanceInteraction) {
        if (sessionOpen) flingCandidate = kind
    }

    /** [kind]'s list stopped scrolling; a release that stops at once was a drag, not a fling, and is dropped. */
    fun flingStopped(kind: PerformanceInteraction) {
        flingCandidate = null
        val window = matching(kind) ?: return
        val frame = InteractionSession.frameNanos
        if (frame - window.startNanos < MIN_FLING_NANOS) {
            InteractionSession.discard(window)
        } else {
            window.markSettled(frame)
        }
    }

    private fun beginFling(upNanos: Long) {
        val kind = flingCandidate ?: return
        flingCandidate = null
        InteractionSession.open(InteractionFrameWindow(kind, upNanos, System.nanoTime(), fromInput = true))
    }

    private fun matching(kind: PerformanceInteraction): InteractionFrameWindow? =
        if (BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS) {
            InteractionSession.window?.takeIf { it.interaction == kind }
        } else {
            null
        }
}

/**
 * One-shot pre-draw probe for a popup window, which the activity's frame metrics never see. It marks the frame
 * about to draw as useful and registers a frame commit callback before the draw collects them, so the synthetic
 * frame completes when this frame, not the next one, is committed.
 */
internal class PopupUsefulFrameProbe(
    private val window: InteractionFrameWindow,
    private val view: View,
    private val frameNanos: () -> Long = { InteractionSession.frameNanos },
    private val nowNanos: () -> Long = System::nanoTime,
) : ViewTreeObserver.OnPreDrawListener {
    override fun onPreDraw(): Boolean {
        val observer = view.viewTreeObserver
        observer.removeOnPreDrawListener(this)
        val frame = frameNanos()
        if (window.markUseful(frame)) {
            observer.registerFrameCommitCallback {
                window.addFrame(frame, frame, nowNanos() - frame, InteractionSession.deadlineNanos)
            }
        }
        return true
    }
}
