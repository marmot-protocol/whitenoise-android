package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Presentation-only scheduling; native rows and published lists remain owned by ChatsController. */
internal class ChatListPresentationLifetime(
    private val scope: CoroutineScope,
    private val inputs: () -> List<Any?> = { emptyList() },
    private val publish: () -> Unit,
) {
    private var visible = true
    private var hostStarted = true
    private var pending = false
    private var scheduled: Job? = null
    private var cleared = false

    /** The [inputs] of the published list, or null once a folded update waits for the next publication. */
    private var publishedInputs: List<Any?>? = null

    /**
     * Whether the published list still holds every folded update, so it needn't be projected again to be read.
     * Some updates replace an input without scheduling a publication, so the inputs must be the same instances too.
     */
    val isPublicationCurrent: Boolean
        get() {
            val published = publishedInputs ?: return false
            val current = inputs()
            return published.size == current.size && published.indices.all { published[it] === current[it] }
        }

    /** Coalesces folded updates without taking ownership of the controller's other scope jobs. */
    fun schedule() {
        publishedInputs = null
        if (cleared || scheduled != null) return
        scheduled =
            scope.launch {
                delay(RECOMPUTE_DEBOUNCE_MS)
                scheduled = null
                publish()
            }
    }

    /** Records that the backing rows changed ahead of their own publication, as a new binding does while it loads. */
    fun outdatePublication() {
        publishedInputs = null
    }

    /** Returning must publish synchronously before navigation compares its head snapshot. */
    fun setVisible(value: Boolean) {
        if (cleared || visible == value) return
        visible = value
        flushIfShown()
    }

    /**
     * A stopped or destroyed host Activity hides the list like navigation does, so background updates skip
     * visible publication and enrichment. Starting again publishes before the first resumed frame.
     */
    fun setHostStarted(value: Boolean) {
        if (cleared || hostStarted == value) return
        hostStarted = value
        flushIfShown()
    }

    /** Called after account unread publication, which must continue while the list is hidden. */
    fun beginVisiblePublication(): Boolean {
        if (cleared) return false
        scheduled?.cancel()
        scheduled = null
        pending = !shown
        publishedInputs = if (shown) inputs() else null
        return shown
    }

    /** Retires queued work from an old binding while preserving whether the screen is visible. */
    fun reset() {
        scheduled?.cancel()
        scheduled = null
        pending = false
        publishedInputs = null
    }

    /** Cancels only this lifetime's job; the controller separately disposes its shared scope. */
    fun clear() {
        cleared = true
        reset()
    }

    internal val isHostStarted: Boolean
        get() = hostStarted

    internal val isShown: Boolean
        get() = shown

    private val shown: Boolean
        get() = visible && hostStarted

    /** Publishes once on becoming shown when updates were folded or queued while hidden. */
    private fun flushIfShown() {
        if (shown && (pending || scheduled != null)) publish()
    }

    private companion object {
        const val RECOMPUTE_DEBOUNCE_MS = 16L
    }
}
