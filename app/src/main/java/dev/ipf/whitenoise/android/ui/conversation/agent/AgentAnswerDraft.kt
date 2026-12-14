package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.agent.prependAgentMention
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.readAgentPromptMentions
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The composer text after adding [text] to [current], or null when there is nothing to add. Text goes on its own
 * line after existing words, or straight after trailing whitespace.
 */
internal suspend fun agentDraftInserted(
    text: String,
    current: String,
    recipient: AgentAnswerRecipient? = null,
): String? {
    if (text.isBlank() || recipient?.npub?.isBlank() == true) return null
    val draft =
        when {
            current.isBlank() -> text
            current.last().isWhitespace() -> current + text
            else -> current + "\n" + text
        }
    return if (recipient == null || recipient.isMentioned(draft.trim())) {
        draft
    } else {
        prependAgentMention(draft, recipient.npub)
    }
}

/** Only a profile reference recognized by Send addresses the agent. Code examples are literal text. */
internal class AgentAnswerRecipient(
    val npub: String,
    val isMentioned: suspend (String) -> Boolean,
)

/** Default to an explicit recipient if the native parser cannot confirm the existing mention. */
internal fun ConversationController.answerRecipient(agent: String): AgentAnswerRecipient =
    AgentAnswerRecipient(appState.npubForDisplay(agent)) { draft ->
        appState.readAgentPromptMentions(draft)?.contains(agent) == true
    }

/** A parse can finish after the user has edited or sent the draft. Never replace the newer content. */
internal suspend fun ComposerTextState.insertAgentAnswer(
    text: String,
    recipient: AgentAnswerRecipient?,
    saveDraft: (TextFieldValue, Boolean) -> Unit,
) {
    if (preEditState.value != null) return
    val generation = contentGeneration
    val updated = agentDraftInserted(text, valueState.value.text, recipient) ?: return
    currentCoroutineContext().ensureActive()
    if (generation == contentGeneration && preEditState.value == null) {
        val value = TextFieldValue(updated, TextRange(updated.length))
        saveDraft(value, updateValueFromUser(value))
    }
}
