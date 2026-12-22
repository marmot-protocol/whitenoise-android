package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalPageFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Whether a bounded pass reached the journal's end or must yield and continue from its committed checkpoint. */
internal enum class AttachmentRemovalDrainResult { CAUGHT_UP, MORE }

/**
 * Drains only host derivatives; callbacks must never acquire attachment bodies. Each checkpoint acknowledges
 * successful checked eviction. Exceptions and cancellation propagate, leaving the last completed page replayable.
 */
internal class AttachmentRemovalJournalDrain(
    private val loadCursor: () -> String?,
    private val readPage: suspend (String?, UInt) -> AttachmentBodyRemovalPageFfi,
    private val reconcile: suspend () -> Unit,
    private val evict: suspend (List<AttachmentBodyRemovalFfi>) -> Unit,
    private val commit: (String) -> Unit,
    private val current: () -> Boolean = { true },
    private val maxPages: Int = 64,
    private val visited: MutableSet<String> = mutableSetOf(),
) {
    init {
        require(maxPages > 0)
    }

    /** Captures reset high water before reconciliation and always reads again after committing that watermark. */
    suspend fun drain(): AttachmentRemovalDrainResult {
        ensureCurrent()
        var cursor = loadCursor()
        cursor?.let(visited::add)
        repeat(maxPages) {
            ensureCurrent()
            val page = readPage(cursor, 256u)
            ensureCurrent()
            val reset = cursor == null || page.resetRequired
            val unchangedTerminal = !reset && !page.hasMore && page.removals.isEmpty() && page.nextCursor == cursor
            validateProgress(page, reset, visited, unchangedTerminal)
            if (!unchangedTerminal) {
                if (reset) reconcile() else evict(page.removals)
                ensureCurrent()
                commit(page.nextCursor)
                cursor = page.nextCursor
                visited += page.nextCursor
            }
            if (unchangedTerminal || (!reset && !page.hasMore)) return AttachmentRemovalDrainResult.CAUGHT_UP
        }
        return AttachmentRemovalDrainResult.MORE
    }

    /** Rejects cycles/nonprogress before eviction or acknowledgement, allowing only an empty terminal repeat. */
    private fun validateProgress(
        page: AttachmentBodyRemovalPageFfi,
        reset: Boolean,
        visited: Set<String>,
        unchangedTerminal: Boolean,
    ) {
        check(unchangedTerminal || page.nextCursor !in visited) { "attachment removal journal did not progress" }
        check(reset || !page.hasMore || page.removals.isNotEmpty()) {
            "attachment removal journal returned an empty continuation"
        }
    }

    /** Checks both coroutine cancellation and the lifecycle fence, including after non-cooperative callbacks. */
    private suspend fun ensureCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("attachment removal session retired")
    }
}
