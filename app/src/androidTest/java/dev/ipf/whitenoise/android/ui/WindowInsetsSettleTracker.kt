package dev.ipf.whitenoise.android.ui

import android.app.Activity
import android.graphics.Rect
import android.view.Choreographer
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat

/** Consecutive drawn frames with no insets movement before the window counts as settled. */
private const val QUIET_FRAMES = 2L

/**
 * Tells a device test when an activity window has stopped moving, so a tap lands on settled geometry. The window
 * settles after it keeps focus and its root insets and on-screen bounds stay unchanged for [QUIET_FRAMES] frames.
 * The IME must also be hidden with a zero inset, and no insets animation can be running.
 *
 * Animation callbacks cover transitions that start after [install]. The frame comparison covers one already running
 * then, which the platform may drive off the main thread without callbacks. Create, query and [close] it on the main
 * thread.
 */
internal class WindowInsetsSettleTracker private constructor(
    private val activity: Activity,
) : Choreographer.FrameCallback {
    private val decor = activity.window.decorView
    private var running = 0
    private var frames = 0L
    private var lastChangeFrame = 0L
    private var lastFocused = false
    private var lastInsets: WindowInsetsCompat? = null
    private val lastBounds = Rect()
    private val bounds = Rect()
    private val location = IntArray(2)
    private var closed = false

    private val callback =
        object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            /** Counts an animation from the moment the platform prepares it. */
            override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                running += 1
                lastChangeFrame = frames
            }

            /** Also counts animations that were prepared before installation; insets pass through unchanged. */
            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: List<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat {
                running = maxOf(running, runningAnimations.size)
                lastChangeFrame = frames
                return insets
            }

            /** Ends one counted animation; an uncounted one cannot drive the count below zero. */
            override fun onEnd(animation: WindowInsetsAnimationCompat) {
                running = (running - 1).coerceAtLeast(0)
                lastChangeFrame = frames
            }
        }

    /** Restarts the quiet period when window focus, insets, or bounds change. */
    override fun doFrame(frameTimeNanos: Long) {
        if (closed) return
        frames += 1
        val focused = activity.hasWindowFocus()
        val insets = ViewCompat.getRootWindowInsets(decor)
        decor.getLocationOnScreen(location)
        bounds.set(location[0], location[1], location[0] + decor.width, location[1] + decor.height)
        if (focused != lastFocused || insets != lastInsets || bounds != lastBounds) lastChangeFrame = frames
        lastFocused = focused
        lastInsets = insets
        lastBounds.set(bounds)
        Choreographer.getInstance().postFrameCallback(this)
    }

    /** True once the window has focus, a hidden IME and no insets movement for [QUIET_FRAMES] frames. */
    fun settled(): Boolean {
        val insets = lastInsets ?: return false
        return lastFocused &&
            activity.hasWindowFocus() &&
            !insets.isVisible(WindowInsetsCompat.Type.ime()) &&
            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom == 0 &&
            running == 0 &&
            frames - lastChangeFrame >= QUIET_FRAMES
    }

    /** Stops observing and removes the decor view's insets animation callback. */
    fun close() {
        if (closed) return
        closed = true
        Choreographer.getInstance().removeFrameCallback(this)
        ViewCompat.setWindowInsetsAnimationCallback(decor, null)
    }

    companion object {
        /** Starts observing [activity]'s window. Install before setting content so early transitions are counted. */
        fun install(activity: Activity): WindowInsetsSettleTracker =
            WindowInsetsSettleTracker(activity).also { tracker ->
                ViewCompat.setWindowInsetsAnimationCallback(tracker.decor, tracker.callback)
                Choreographer.getInstance().postFrameCallback(tracker)
            }
    }
}
