package dev.ipf.whitenoise.android.ui.conversation

import android.view.View
import kotlinx.coroutines.CompletableDeferred

/**
 * The popup and activity submit independent frames. Keep the inert popup picture until the
 * activity submits a frame containing the bubble. At entry, hold the clock until the popup draws.
 */
internal class BubbleFrameHandoff {
    private val released = CompletableDeferred<Unit>()
    private var submitted = false
    val isReleased: Boolean get() = released.isCompleted

    private var commitPending = false

    /** Register during layout, before ViewRoot takes the callbacks for the upcoming draw. */
    fun beforeDraw(view: View) {
        if (commitPending || isReleased || !view.isHardwareAccelerated) return
        val observer = view.viewTreeObserver
        if (!observer.isAlive) return
        commitPending = true
        observer.registerFrameCommitCallback {
            commitPending = false
            if (submitted) release()
        }
    }

    /** Only an actual bubble draw can hand the picture back. A layout alone never releases it. */
    fun drawn(view: View) {
        if (submitted || isReleased) return
        submitted = true
        if (commitPending) return
        beforeDraw(view)
        if (commitPending) {
            // A draw-only registration may miss this frame's callback collection.
            view.postInvalidateOnAnimation()
        } else {
            view.postOnAnimation { release() }
        }
    }

    /** Flight cancellation also releases its own waiting popup, even before the first draw. */
    fun release() {
        released.complete(Unit)
    }

    /** Only the flight owns the deadline. The popup waits for a real commit or explicit cancellation. */
    suspend fun awaitRelease() = released.await()
}
