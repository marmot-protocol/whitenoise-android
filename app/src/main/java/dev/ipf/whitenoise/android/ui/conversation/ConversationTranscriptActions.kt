package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** The screen's own operations that the transcript rows and jump controls call from their event handlers. */
internal interface ConversationTranscriptActions {
    fun clearSelectedText()

    fun saveQuickReactions(choices: List<String>)

    fun timelineListIndex(messageId: String): Int?

    fun rowTopAligned(index: Int): Boolean

    fun mentionLayout(
        targetMessageId: String,
        index: Int,
    ): ConversationMentionJumpLayout
}

/**
 * Returns one instance for the life of the screen that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition, as it does for [ConversationBarActions].
 */
@Composable
internal fun rememberLatestTranscriptActions(latest: ConversationTranscriptActions): ConversationTranscriptActions {
    val current = rememberUpdatedState(latest)
    return remember(current) { LatestConversationTranscriptActions(current) }
}

private class LatestConversationTranscriptActions(
    private val current: State<ConversationTranscriptActions>,
) : ConversationTranscriptActions {
    override fun clearSelectedText() = current.value.clearSelectedText()

    override fun saveQuickReactions(choices: List<String>) = current.value.saveQuickReactions(choices)

    override fun timelineListIndex(messageId: String): Int? = current.value.timelineListIndex(messageId)

    override fun rowTopAligned(index: Int): Boolean = current.value.rowTopAligned(index)

    override fun mentionLayout(
        targetMessageId: String,
        index: Int,
    ): ConversationMentionJumpLayout = current.value.mentionLayout(targetMessageId, index)
}
