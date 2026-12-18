package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsSentenceProjectionSegment
import kotlin.math.max
import kotlin.math.min

/** Measured window-space bounds and projection coverage reported by one rendered leaf. */
internal data class ConversationTtsSentenceLayoutReport(
    val target: ConversationTtsFollowTarget,
    val rowInstance: Any,
    val renderedLeafId: String,
    val boundsInWindow: Rect,
    val coverage: Set<TtsSentenceProjectionSegment>,
    val expectedCoverage: Set<TtsSentenceProjectionSegment>,
)

/** Row-facing sink used by mounted transcript bubbles to publish and clear measured sentence geometry. */
internal interface ConversationTtsSentenceLayoutSink {
    /** Registers [rowInstance] as the active composed owner for [messageIdHex]. */
    fun mountRow(
        messageIdHex: String,
        rowInstance: Any,
    )

    /** Unregisters [rowInstance] when it leaves composition and discards its reports. */
    fun unmountRow(
        messageIdHex: String,
        rowInstance: Any,
    )

    /** Publishes measured window-space bounds for one rendered leaf of a sentence. */
    fun report(report: ConversationTtsSentenceLayoutReport)

    /** Removes a single leaf's report without disturbing sibling leaves in the same sentence. */
    fun clear(
        target: ConversationTtsFollowTarget,
        rowInstance: Any,
        renderedLeafId: String,
    )
}

/**
 * Aggregates per-leaf window bounds for active TTS sentences across mounted rows and tracks
 * the clear speech viewport so follow-along only scrolls once every leaf of a sentence has reported.
 */
internal class ConversationTtsSentenceLayoutRegistry : ConversationTtsSentenceLayoutSink {
    private data class ReportKey(
        val target: ConversationTtsFollowTarget,
        val rowInstance: Any,
        val renderedLeafId: String,
    )

    private val activeRows = mutableStateMapOf<String, Any>()
    private val recentTargetsByMessage = mutableMapOf<String, ArrayDeque<ConversationTtsFollowTarget>>()
    private val reports = mutableStateMapOf<ReportKey, ConversationTtsSentenceLayoutReport>()

    var viewportBoundsInWindow by mutableStateOf<Rect?>(null)
        private set

    // staleness-exempt: observable registry version that triggers Compose remeasurement.
    var revision by mutableLongStateOf(0L)
        private set

    /** Registers [rowInstance] as the active composed owner for [messageIdHex], clearing stale reports. */
    override fun mountRow(
        messageIdHex: String,
        rowInstance: Any,
    ) {
        if (activeRows[messageIdHex] === rowInstance) return
        activeRows[messageIdHex] = rowInstance
        recentTargetsByMessage.remove(messageIdHex)
        reports.keys.removeAll { it.target.messageIdHex == messageIdHex }
        revision++
    }

    /** Removes geometry owned by the exact row instance leaving composition. */
    override fun unmountRow(
        messageIdHex: String,
        rowInstance: Any,
    ) {
        if (activeRows[messageIdHex] !== rowInstance) return
        activeRows.remove(messageIdHex)
        recentTargetsByMessage.remove(messageIdHex)
        reports.keys.removeAll { it.target.messageIdHex == messageIdHex }
        revision++
    }

    /** Window coordinates belong to the rendered row, independently of overlay occlusion. */
    override fun report(report: ConversationTtsSentenceLayoutReport) {
        val messageId = report.target.messageIdHex
        if (activeRows[messageId] !== report.rowInstance) return
        val recent = recentTargetsByMessage.getOrPut(messageId) { ArrayDeque() }
        val newestSession = recent.lastOrNull()?.sessionId
        val key = ReportKey(report.target, report.rowInstance, report.renderedLeafId)
        val staleSession = newestSession != null && report.target.sessionId < newestSession
        // Reading exposure observes the registry. Identical placement callbacks must not
        // invalidate that observer and schedule another composition/layout indefinitely.
        if (staleSession || reports[key] == report) return
        if (recent.lastOrNull() != report.target) {
            recent.remove(report.target)
            recent.addLast(report.target)
            // Keep at most two targets per message so late out-of-order leaf callbacks from the
            // prior sentence cannot wipe the active sentence while long sessions stay O(1) bounded.
            while (recent.size > MAX_RETAINED_TARGETS_PER_MESSAGE) {
                val evicted = recent.removeFirst()
                reports.keys.removeAll { it.target == evicted }
            }
        }
        reports[key] = report
        revision++
    }

    /** Removes one rendered-leaf report without disturbing sibling Markdown leaves. */
    override fun clear(
        target: ConversationTtsFollowTarget,
        rowInstance: Any,
        renderedLeafId: String,
    ) {
        if (reports.remove(ReportKey(target, rowInstance, renderedLeafId)) != null) revision++
    }

    /** An overlay changes the clear viewport, not the text's absolute window coordinates. */
    fun updateViewportBounds(boundsInWindow: Rect) {
        if (viewportBoundsInWindow == boundsInWindow) return
        viewportBoundsInWindow = boundsInWindow
        revision++
    }

    /** Returns complete current-viewport bounds after every rendered leaf reports. */
    @Suppress("ReturnCount")
    fun completeSentenceBounds(target: ConversationTtsFollowTarget): Rect? {
        val activeRow = activeRows[target.messageIdHex] ?: return null
        val matching =
            reports.values
                .filter { report -> report.target == target && report.rowInstance === activeRow }
        val expected = matching.firstOrNull()?.expectedCoverage.orEmpty()
        if (expected.isEmpty() || matching.any { it.expectedCoverage != expected }) return null
        if (matching.flatMapTo(mutableSetOf()) { it.coverage } != expected) return null
        return matching.map(ConversationTtsSentenceLayoutReport::boundsInWindow).reduceOrNull { first, second ->
            Rect(
                left = min(first.left, second.left),
                top = min(first.top, second.top),
                right = max(first.right, second.right),
                bottom = max(first.bottom, second.bottom),
            )
        }
    }

    /**
     * True when the active row for [target]'s message has already reported geometry for a different
     * sentence in the same session, indicating the row is already mounted and past initial expansion.
     */
    fun hasPriorReportedTargetInSession(target: ConversationTtsFollowTarget): Boolean =
        activeRows.containsKey(target.messageIdHex) &&
            recentTargetsByMessage[target.messageIdHex]?.any {
                it.sessionId == target.sessionId && it != target
            } == true

    /** Missing, clipped and recycled geometry always leaves an explicit recovery action. */
    fun needsReveal(target: ConversationTtsFollowTarget?): Boolean {
        // Without a target nothing can need revealing, so rows mounting while nothing is read aloud must not
        // recompose the readers of this answer.
        if (target == null) return false
        revision
        return ttsSentenceNeedsReveal(completeSentenceBounds(target), viewportBoundsInWindow)
    }
}

/** True when [sentence] is missing, empty, or clipped by [viewport] and therefore needs explicit recovery. */
internal fun ttsSentenceNeedsReveal(
    sentence: Rect?,
    viewport: Rect?,
): Boolean =
    sentence == null ||
        viewport == null ||
        viewport.height <= 0f ||
        sentence.height <= 0f ||
        sentence.top < viewport.top ||
        sentence.bottom > viewport.bottom

/** Oversized sentences can expose their beginning, but cannot fit entirely in one viewport. */
internal fun ttsSentenceWasRevealed(
    sentence: Rect?,
    viewport: Rect?,
): Boolean =
    sentence != null &&
        viewport != null &&
        viewport.height > 0f &&
        sentence.height > 0f &&
        sentence.top >= viewport.top - 1f &&
        (
            if (sentence.height > viewport.height) {
                sentence.top < viewport.bottom
            } else {
                sentence.bottom <= viewport.bottom + 1f
            }
        )

private const val MAX_RETAINED_TARGETS_PER_MESSAGE = 2
