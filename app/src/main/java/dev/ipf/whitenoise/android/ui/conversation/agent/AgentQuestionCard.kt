@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoiceRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSecureTextField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * An open question from the agent. Options look and behave like poll options; Send answer stays
 * disabled until every question has an answer, so a half-filled form is never sent.
 */
@Composable
internal fun AgentQuestionCard(
    item: AgentItem,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
) {
    val question = item.body as? AgentItemBody.Question ?: return
    var selected by remember(item.rowId) { mutableStateOf(mapOf<String, Set<String>>()) }
    // A later version may add questions; each keeps its own field for as long as the row lives. A field starts
    // over when its question turns secret or ordinary, so a masked answer never lands in a plain one that every
    // member reads.
    val typing = remember(item.rowId) { HashMap<String, Pair<Boolean, TextFieldState>>() }
    question.questions.forEach { asked ->
        if (typing[asked.id]?.first != asked.secret) typing[asked.id] = asked.secret to TextFieldState()
    }
    val typed = question.questions.associate { it.id to typing.getValue(it.id).second.text.toString() }
    val anySecret = question.questions.any { it.secret }
    val secretBlocked = anySecret && !actions.secretAnswers
    // Set when the roster stopped qualifying as a secret answer left; the typed answer stays for a later try.
    var secretRefused by remember(item.rowId) { mutableStateOf(false) }
    val secretWords = stringResource(R.string.agent_question_answered_secret)
    // A secret answer never reaches the plain rendering every member reads (D-041).
    val words = { asked: AgentItemBody.Question, given: List<AgentQuestionAnswer> ->
        if (asked.questions.any { it.secret }) secretWords else agentAnswerSummary(asked.questions, given)
    }
    val answerable = !question.answerViaMessage && !secretBlocked && actions.enabled
    AgentWaitingCard(modifier) {
        question.questions.forEach { asked ->
            AgentAskedQuestion(
                asked = asked,
                prominent = question.questions.size == 1,
                answer = AgentAskedAnswer(selected[asked.id].orEmpty(), typing.getValue(asked.id).second),
                controls =
                    AgentAskedControls(
                        enabled = answerable && actions.canSend,
                        secretTyping = actions.secretAnswers,
                        onSelect = { optionId ->
                            selected = selected + (asked.id to toggled(asked, selected[asked.id], optionId))
                        },
                    ),
            )
        }
        AgentQuestionFootnote(question, secretBlocked)
        if (secretRefused) AgentQuestionNote(stringResource(R.string.agent_question_secret_refused))
        AgentRequestStatusLabel(actions)
        if (answerable) {
            val answers = agentQuestionAnswers(question.questions, selected, typed)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                AgentChoiceButton(
                    label = stringResource(R.string.agent_question_send),
                    primary = true,
                    enabled = actions.canSend && answers != null,
                    onClick = {
                        answers?.let {
                            val request = AgentRequest.Questions(it, words = words(question, it), secret = anySecret)
                            val fields = typing.mapValues { (_, field) -> field.second }
                            secretRefused = !sendQuestionAnswers(question, request, actions, fields)
                        }
                    },
                )
            }
        }
    }
}

/**
 * Sends [request] for [question]. A secret answer goes through [AgentItemActions.onSendSecret], and its typed text is
 * cleared only once MDK admitted it, so a refusal under the commit lock or a failed send keeps it. Returns false,
 * keeping the text, when the chat no longer qualifies as Send is tapped.
 */
private fun sendQuestionAnswers(
    question: AgentItemBody.Question,
    request: AgentRequest.Questions,
    actions: AgentItemActions,
    typing: Map<String, TextFieldState>,
): Boolean {
    if (!request.secret) {
        actions.onSend(request)
        return true
    }
    return actions.onSendSecret(request) { admitted ->
        if (admitted) question.questions.filter { it.secret }.forEach { typing.getValue(it.id).clearText() }
    }
}

private class AgentAskedAnswer(
    val options: Set<String>,
    val text: TextFieldState,
)

private class AgentAskedControls(
    val enabled: Boolean,
    val secretTyping: Boolean,
    val onSelect: (String) -> Unit,
)

/**
 * Returns the selection after tapping `optionId`, replacing it for single-choice questions and toggling it for
 * multiple-choice ones.
 */
private fun toggled(
    asked: AgentQuestion,
    current: Set<String>?,
    optionId: String,
): Set<String> {
    val chosen = current.orEmpty()
    return when {
        !asked.multiple -> setOf(optionId)
        optionId in chosen -> chosen - optionId
        else -> chosen + optionId
    }
}

/**
 * Renders one asked question with its header, choice hint, option pills and a free-text field, obscured when the
 * answer is secret.
 */
@Composable
private fun AgentAskedQuestion(
    asked: AgentQuestion,
    prominent: Boolean,
    answer: AgentAskedAnswer,
    controls: AgentAskedControls,
) {
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        asked.header?.let { header ->
            Text(
                text = header,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = asked.text,
            style =
                (if (prominent) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge)
                    .copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        if (asked.options.isNotEmpty()) {
            Text(
                text =
                    stringResource(
                        if (asked.multiple) {
                            R.string.agent_question_multiple_choice
                        } else {
                            R.string.agent_question_single_choice
                        },
                    ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Exclusive options are one radio group; independent ones are separate checkboxes.
        Column(if (asked.multiple) Modifier else Modifier.selectableGroup()) {
            asked.options.forEach { option ->
                AgentQuestionOptionRow(option, option.id in answer.options, asked.multiple, controls.enabled) {
                    controls.onSelect(option.id)
                }
            }
        }
        if (asked.allowText) AgentAskedTextField(asked.secret, answer.text, controls)
    }
}

/** The note under the questions: why one cannot be answered here, or that a secret answer stays in this chat. */
@Composable
private fun AgentQuestionFootnote(
    question: AgentItemBody.Question,
    secretBlocked: Boolean,
) {
    val anySecret = question.questions.any { it.secret }
    val note =
        when {
            secretBlocked || question.answerViaMessage && anySecret -> R.string.agent_question_secret
            question.answerViaMessage -> R.string.agent_question_reply_in_chat
            anySecret -> R.string.agent_question_secret_kept
            else -> return
        }
    AgentQuestionNote(stringResource(note))
}

/** The free-text field; a secret one is obscured, kept from suggestions and shown only where the policy allows. */
@Composable
private fun AgentAskedTextField(
    secret: Boolean,
    state: TextFieldState,
    controls: AgentAskedControls,
) {
    if (!secret) {
        WhiteNoiseTextField(
            state = state,
            enabled = controls.enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agent_question_text_hint)) },
            textStyle = MaterialTheme.typography.bodyMedium,
        )
    } else if (controls.secretTyping) {
        WhiteNoiseSecureTextField(
            state = state,
            enabled = controls.enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agent_question_secret_hint)) },
            textStyle = MaterialTheme.typography.bodyMedium,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
        )
    }
}

/**
 * One answer option: a radio row for an exclusive choice, or a checkbox row when several options can be chosen,
 * with the option's description beneath its label.
 */
@Composable
private fun AgentQuestionOptionRow(
    option: AgentQuestionOption,
    selected: Boolean,
    multiple: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    if (!multiple) {
        WhiteNoiseChoiceRow(
            title = option.label,
            selected = selected,
            onClick = onClick,
            subtitle = option.description,
            enabled = enabled,
        )
        return
    }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = AgentOptionRowMinHeight)
                .toggleable(value = selected, enabled = enabled, role = Role.Checkbox) { onClick() }
                .padding(horizontal = WhiteNoiseSpacing.FormField),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = selected,
            onCheckedChange = null,
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Column(
            Modifier
                .weight(1f)
                .padding(start = WhiteNoiseSpacing.FormField)
                .padding(vertical = WhiteNoiseSpacing.Related),
        ) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                color = optionLabelColor(enabled),
            )
            option.description?.let { description ->
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Readable label colour, dimmed while the option cannot be chosen. */
@Composable
private fun optionLabelColor(enabled: Boolean): Color =
    when {
        enabled -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

/** Material's two-line list row height, matching the radio rows of exclusive options. */
private val AgentOptionRowMinHeight = 56.dp

/** Small secondary note shown beneath a question card. */
@Composable
private fun AgentQuestionNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Dimens.spaceXxs),
    )
}
