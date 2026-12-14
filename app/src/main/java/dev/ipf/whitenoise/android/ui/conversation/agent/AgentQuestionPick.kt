@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * True for a question that one tap answers: the only question, exclusive options, no typed text and nothing secret.
 * Any other shape keeps the selection and Send answer flow.
 */
internal fun isSingleQuickPick(question: AgentItemBody.Question): Boolean =
    question.questions.singleOrNull()?.let { asked ->
        !asked.multiple && !asked.allowText && !asked.secret && asked.options.isNotEmpty()
    } == true

/**
 * True in any chat that is not a direct conversation. There the agent hears only messages that mention it or reply
 * to it (D-075); the connector treats every named chat as a group, whatever its roster size.
 */
internal fun ConversationController.isAgentGroupChat(): Boolean = !isDirectConversation

/**
 * The composer text after adding [text] to [current], or null when there is nothing to add. Text goes on its own
 * line after existing words, or straight after trailing whitespace. When [agentNpub] is given (a group chat), the
 * result starts with that agent's mention unless the draft already mentions it.
 */
internal fun agentDraftInserted(
    text: String,
    current: String,
    agentNpub: String? = null,
): String? {
    if (text.isBlank()) return null
    val joined =
        when {
            current.isBlank() -> text
            current.last().isWhitespace() -> current + text
            else -> current + "\n" + text
        }
    return addressedToAgent(joined, agentNpub)
}

/** Inserts [text] into the conversation composer, optionally addressing [agentNpub] in a group chat. */
internal typealias AgentDraftInsert = (text: String, agentNpub: String?) -> Unit

/** Puts text in the conversation composer without sending it; null where no composer takes it. */
internal val LocalAgentDraftInsert = compositionLocalOf<AgentDraftInsert?> { null }

/** An option tapped on [asked], with the answers typed so far and the agent's npub when a group draft needs it. */
internal class AgentOptionTap(
    val pick: AgentOptionPick,
    val question: AgentItemBody.Question,
    val asked: AgentQuestion,
    val optionId: String,
    val typed: Map<String, String>,
    val mentionNpub: String? = null,
)

/**
 * Acts on a tapped option: drops its label in the composer through [insertDraft], sends it as the whole answer
 * through [send], or calls [select] to mark it for Send answer.
 */
internal fun tapOption(
    tap: AgentOptionTap,
    send: (List<AgentQuestionAnswer>) -> Unit,
    insertDraft: AgentDraftInsert?,
    select: () -> Unit,
) {
    when (tap.pick) {
        AgentOptionPick.InsertDraft ->
            insertDraft?.let { insert -> labelOfTap(tap)?.let { insert(it, tap.mentionNpub) } }
        AgentOptionPick.Send ->
            agentQuestionAnswers(tap.question.questions, mapOf(tap.asked.id to setOf(tap.optionId)), tap.typed)
                ?.let(send)
        AgentOptionPick.Select -> select()
    }
}

private fun labelOfTap(tap: AgentOptionTap): String? {
    val option = tap.asked.options.firstOrNull { it.id == tap.optionId }
    return option?.label
}

/** Resolves the asking agent's npub off the main thread only for group answer-by-message questions. */
@Composable
internal fun rememberAgentDraftNpub(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    agentItem: AgentItem,
): String? {
    val question = agentItem.body as? AgentItemBody.Question
    val needsMention =
        controller.isAgentGroupChat() &&
            question?.answerViaMessage == true &&
            agentItem.agentPubkeyHex.isNotBlank()
    if (!needsMention) return null
    val pubkeyHex = agentItem.agentPubkeyHex
    val cached = appState.profiles.cachedNpub(pubkeyHex)
    return produceState(initialValue = cached, key1 = appState, key2 = pubkeyHex) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { appState.npubForDisplay(pubkeyHex).takeIf(String::isNotBlank) }
        }
    }.value
}

/** These actions with the chat facts the question card needs: whether it is a group, and where a draft goes. */
@Composable
internal fun AgentItemActions.withDraftContext(
    controller: ConversationController,
    agentNpub: String? = null,
): AgentItemActions {
    val groupChat = controller.isAgentGroupChat()
    return copy(
        groupChat = groupChat,
        agentNpub = agentNpub.takeIf { groupChat },
        onInsertDraft = LocalAgentDraftInsert.current,
    )
}

/** [insert] followed by [close], or null where there is no composer to fill. */
internal fun closingAfterInsert(
    insert: AgentDraftInsert?,
    close: () -> Unit,
): AgentDraftInsert? =
    insert?.let { put ->
        { text, agentNpub ->
            put(text, agentNpub)
            close()
        }
    }

/**
 * An insert into [state] that leaves a message being edited alone and puts the cursor after the new text. It is
 * saved through [saveDraft], the writer typing uses, so the text survives leaving the chat.
 */
@Composable
internal fun rememberAgentDraftInsert(
    state: ComposerTextState,
    saveDraft: (TextFieldValue, Boolean) -> Unit,
): AgentDraftInsert =
    remember(state, saveDraft) {
        { text, agentNpub ->
            val current = state.valueState.value.text
            val updated =
                if (state.preEditState.value != null) null else agentDraftInserted(text, current, agentNpub)
            if (updated != null) {
                val value = TextFieldValue(updated, TextRange(updated.length))
                saveDraft(value, state.updateValueFromUser(value))
            }
        }
    }

/**
 * An option that acts on tap instead of selecting: it answers at once, or with [insertsDraft] drops its label into
 * the composer, marked by a reply glyph.
 */
@Composable
internal fun AgentQuestionPickRow(
    option: AgentQuestionOption,
    enabled: Boolean,
    insertsDraft: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Radii.md)
    val action =
        stringResource(
            if (insertsDraft) R.string.agent_question_pick_insert else R.string.agent_question_pick_send,
        )
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .clickable(enabled = enabled, onClickLabel = action, role = Role.Button, onClick = onClick)
                .heightIn(min = 48.dp)
                .padding(horizontal = WhiteNoiseSpacing.FormField, vertical = WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                color = pickColor(enabled, MaterialTheme.colorScheme.onSurface),
            )
            option.description?.let { description ->
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (insertsDraft) {
            Icon(
                painter = painterResource(R.drawable.ic_reply),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = WhiteNoiseSpacing.Related).size(18.dp),
            )
        }
    }
}

private fun pickColor(
    enabled: Boolean,
    color: Color,
): Color = if (enabled) color else color.copy(alpha = 0.6f)
