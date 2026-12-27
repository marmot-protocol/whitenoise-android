package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext

/** Long plain-text files, and what the reader has laid out of one, shared by the text reader tests. */
internal object LongPlainTextFixtures {
    val candidate = TextAttachmentCandidate("app.log", "text/plain", TextAttachmentFormat.PlainText)

    /** A diagnostic log with lines of uneven length, just under [bytes] long and in ASCII so bytes are characters. */
    fun diagnosticLog(bytes: Int): String =
        buildString {
            var line = 0
            while (true) {
                val message = "sync round ${line * 7} finished; relays=${line % 5} ".repeat(1 + line % 3)
                val next = "2026-12-27T10:${line / 60 % 60}:${line % 60}Z D/Relay($line): $message\n"
                if (length + next.length > bytes) break
                append(next)
                line++
            }
        }

    /** The reader state showing [text] as a plain-text file. */
    fun ready(text: String): TextAttachmentReaderState.Ready {
        val preview = TextAttachmentPreview(candidate, text, byteCount = text.length.toLong())
        return TextAttachmentReaderState.Ready(preview)
    }

    /** The body's text nodes from top to bottom. Every one of them has been measured. */
    fun ComposeContentTestRule.bodyTextNodes(): List<SemanticsNode> =
        onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
                hasAnyAncestor(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG)),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().sortedBy { it.positionInRoot.y }

    /** The text one node shows. */
    fun SemanticsNode.shownText(): String {
        val parts = config.getOrNull(SemanticsProperties.Text).orEmpty()
        return parts.joinToString("") { it.text }
    }

    /** Holds dispatched work until [runAll], so "preparation pending" is deterministic. */
    class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        /** Queues [block] instead of running it. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.addLast(block)
        }

        /** Runs everything queued so far, and what that queues. */
        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }
}
