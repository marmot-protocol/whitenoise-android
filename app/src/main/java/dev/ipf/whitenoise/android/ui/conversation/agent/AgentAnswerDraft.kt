package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.agent.prependAgentMention
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.readAgentPromptMentions
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The composer text after adding [text] to [current], or null when there is nothing to add. Text goes on its own
 * line after existing words, or straight after trailing whitespace.
 */
internal suspend fun agentDraftInserted(
    text: String,
    current: String,
    recipient: AgentAnswerRecipient? = null,
): String? {
    val npub = if (text.isBlank()) null else recipient?.resolveNpub()?.takeIf(String::isNotBlank)
    if (text.isBlank() || (recipient != null && npub == null)) return null
    val draft =
        when {
            current.isBlank() -> text
            current.last().isWhitespace() -> current + text
            else -> current + "\n" + text
        }
    return if (recipient == null || recipient.isMentioned(draft.trim())) {
        draft
    } else {
        prependAgentMention(draft, requireNotNull(npub))
    }
}

/** Only a profile reference recognized by Send addresses the agent. Code examples are literal text. */
internal class AgentAnswerRecipient(
    val npub: String,
    val resolveNpub: suspend () -> String = { npub },
    val isMentioned: suspend (String) -> Boolean,
)

/** Default to an explicit recipient if the native parser cannot confirm the existing mention. */
internal fun ConversationController.answerRecipient(agent: String): AgentAnswerRecipient =
    AgentAnswerRecipient(
        npub = appState.npubForDisplay(agent),
        resolveNpub = { appState.resolveNpubForDisplay(agent) },
    ) { draft ->
        appState.readAgentPromptMentions(draft)?.contains(agent) == true
    }

/**
 * Serializes taps made on the same draft. Only an insert in this batch advances its expected generation.
 * A send, edit or restored draft starts a different batch, invalidating even taps waiting for a native read.
 */
internal class AgentAnswerDraft(
    private val state: ComposerTextState,
    private val saveDraft: (TextFieldValue, Boolean) -> Unit,
) {
    private class Batch(
        var generation: Long,
        var ownsText: () -> Boolean,
    ) {
        val taps = Mutex()
    }

    private var batch: Batch? = null

    /** Capture ownership on the UI thread before suspension so a queued tap cannot adopt another draft. */
    suspend fun insert(
        text: String,
        recipient: AgentAnswerRecipient?,
    ) {
        if (state.preEditState.value != null) return
        val owner =
            batch?.takeIf { it.isCurrent() }
                ?: Batch(state.contentGeneration, state.captureAnswerDraft(state.valueState.value.text))
                    .also { batch = it }
        state.answerWrites.track {
            owner.taps.withLock {
                if (owner.isCurrent()) owner.append(text, recipient)
            }
        }
    }

    /** Commit only to the draft read before parsing, then let the next tap append to our change. */
    private suspend fun Batch.append(
        text: String,
        recipient: AgentAnswerRecipient?,
    ) {
        val updated = agentDraftInserted(text, state.valueState.value.text, recipient) ?: return
        currentCoroutineContext().ensureActive()
        if (isCurrent()) {
            val value = TextFieldValue(updated, TextRange(updated.length))
            val changed = state.updateValueFromUser(value)
            generation = state.contentGeneration
            saveDraft(value, changed)
            ownsText = state.captureAnswerDraft(updated)
        }
    }

    /** Check before reading text and again after the native parser returns. */
    private fun Batch.isCurrent(): Boolean {
        val sameEditor = generation == state.contentGeneration && state.preEditState.value == null
        return sameEditor && ownsText()
    }
}
