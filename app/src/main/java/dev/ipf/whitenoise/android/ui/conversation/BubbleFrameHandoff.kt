package dev.ipf.whitenoise.android.ui.conversation

import android.view.View
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val PREVIEW_RELEASE_TIMEOUT_MILLIS = 250L

/**
 * The popup and activity submit independent frames. Keep the inert popup picture until the
 * activity submits a frame containing the bubble. At entry, hold the clock until the popup draws.
 */
internal class BubbleFrameHandoff {
    private val released = CompletableDeferred<Unit>()
    private var submitted = false
    val isReleased: Boolean get() = released.isCompleted

    /** Called at the end of a successful bubble draw, never for a layout-only frame. */
    fun drawn(view: View) {
        if (submitted || released.isCompleted) return
        submitted = true
        val observer = view.viewTreeObserver
        val committed = Runnable { release() }
        if (view.isHardwareAccelerated && observer.isAlive) {
            observer.registerFrameCommitCallback(committed)
            // ViewRoot may already have taken this frame's callbacks before child drawing started.
            view.postInvalidateOnAnimation()
        } else {
            view.postOnAnimation(committed)
        }
    }

    /** Flight cancellation also releases its own waiting popup, even before the first draw. */
    fun release() {
        released.complete(Unit)
    }

    /** Stops waiting if the window becomes unable to present frames. */
    suspend fun awaitRelease() {
        withTimeoutOrNull(PREVIEW_RELEASE_TIMEOUT_MILLIS) { released.await() }
    }
}
