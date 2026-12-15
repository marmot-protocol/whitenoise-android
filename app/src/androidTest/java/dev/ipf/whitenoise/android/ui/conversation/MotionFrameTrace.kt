package dev.ipf.whitenoise.android.ui.conversation

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Correlate a recording with the activity window's actual frame durations. IME and popup windows
 * render separately, so a gap in the video alone is insufficient to identify a missed deadline.
 * Collect off the UI thread and emit once after the interaction to avoid pausing mid-gesture.
 */
internal fun <A : Activity> ActivityScenario<A>.traceMotionFrames(
    name: String,
    exercise: (mark: (String) -> Unit) -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val thread = HandlerThread("motion-frame-trace").apply { start() }
    val samples = StringBuilder()
    val actions = StringBuilder()
    val listener =
        Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val start = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
            samples.append("$start:$duration:$deadline:$lost,")
        }
    lateinit var window: Window
    try {
        onActivity {
            window = it.window
            window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        }
        try {
            exercise { action -> actions.append("$action:${System.nanoTime()},") }
        } finally {
            instrumentation.runOnMainSync { window.removeOnFrameMetricsAvailableListener(listener) }
        }
    } finally {
        thread.quitSafely()
        thread.join(2_000L)
    }
    check(!thread.isAlive) { "Frame listener failed to drain" }
    instrumentation.addResults(
        Bundle().apply {
            putString("motion_actions_$name", actions.toString())
            putString("motion_frames_$name", samples.toString())
        },
    )
}
