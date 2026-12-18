package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

private val DragAhead = 96.dp
private val RetainedDistance = 480.dp

/**
 * When the list reverses, Compose treats the rows behind the drag as the new ahead window.
 * Keep those rows composed through an animated return to newest. A smaller ahead window
 * would discard them just before the spring needs them again.
 */
internal class ConversationListCacheWindow : LazyLayoutCacheWindow {
    private var tailJumps = 0

    override val isNonScrollCachingEnabled = false

    override fun Density.calculateAheadWindow(viewport: Int): Int {
        val budget = if (tailJumps > 0) RetainedDistance else DragAhead
        return budget.roundToPx()
    }

    override fun Density.calculateBehindWindow(viewport: Int): Int = RetainedDistance.roundToPx()

    /** Commands run on the UI thread. A replacement can start while its predecessor is cancelling. */
    suspend fun retainTail(jump: suspend () -> Unit) {
        tailJumps++
        try {
            jump()
        } finally {
            tailJumps--
        }
    }
}
