@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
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
import dev.ipf.whitenoise.android.ui.common.SecureSecretSurface
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoiceRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSecureTextField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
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
    val draft = actions.questionDraft ?: remember(item.rowId) { AgentQuestionDraft() }
    draft.reconcile(question, item.version)
    val selections = rememberQuestionSelections(item.rowId, question, draft)
    val selected = selections.selected
    val fields = rememberQuestionFields(item.rowId, question, draft)
    val typed = fields.mapValues { (_, field) -> field.text.toString() }
    val mode = agentQuestionCardMode(question, actions)
    if (mode.hasSecretTextInput) SecureSecretSurface()
    // Set when the roster stopped qualifying as a secret answer left; the typed answer stays for a later try.
    var secretRefused by remember(item.rowId) { mutableStateOf(false) }
    val words = rememberAnswerWords()
    val sendNow = { given: List<AgentQuestionAnswer> ->
        val sent = sendAnswers(question, given, words, actions, fields)
        val secretQuestion = question.questions.any { it.secret }
        secretRefused = secretQuestion && !sent && validQuestionAnswers(question.questions, given)
    }
    val owner = listOf(item.rowId, item.version, actions.viewerPubkeyHex, mode.answerable && actions.canSend)
    val send = confirmSecretKeyBeforeSend(owner, question, selections, fields, sendNow)
    AgentWaitingCard(modifier) {
        AgentCutNoteLines(item)
        question.questions.forEach { asked ->
            AgentAskedQuestion(
                asked = asked,
                prominent = question.questions.size == 1,
                answer = AgentAskedAnswer(selected[asked.id].orEmpty(), fields.getValue(asked.id)),
                controls =
                    AgentAskedControls(
                        enabled = mode.answerable && actions.canSend,
                        secretTyping = actions.secretAnswers,
                        pick = mode.pick,
                        onSelect = { optionId ->
                            val tap = AgentOptionTap(mode.pick, question, asked, optionId, typed)
                            tapOption(tap, send, mode.insertDraft) {
                                selections.update(asked, optionId)
                            }
                        },
                    ),
            )
        }
        AgentQuestionFootnote(question, mode, actions.groupChat)
        if (secretRefused) AgentQuestionNote(stringResource(R.string.agent_question_secret_refused))
        AgentRequestStatusLabel(actions)
        if (mode.showsSendButton) {
            val answers = agentQuestionAnswers(question.questions, selected, typed)
            AgentQuestionSendButton(enabled = actions.canSend && answers != null) { answers?.let(send) }
        }
    }
}

private class AgentQuestionCardMode(
    val hasSecretTextInput: Boolean,
    val secretBlocked: Boolean,
    val answerable: Boolean,
    val showsSendButton: Boolean,
    val insertDraft: ((String) -> Unit)?,
    val pick: AgentOptionPick,
)

private fun agentQuestionCardMode(
    question: AgentItemBody.Question,
    actions: AgentItemActions,
): AgentQuestionCardMode {
    val anySecret = question.questions.any { it.secret }
    val secretBlocked = anySecret && !actions.secretAnswers
    val answerable = !question.answerViaMessage && !secretBlocked && actions.enabled
    val quickPick = answerable && isSingleQuickPick(question)
    // A secret answer never goes into the composer, where every member reads it.
    val insertDraft = actions.onInsertDraft.takeIf { question.answerViaMessage && !anySecret && actions.enabled }
    return AgentQuestionCardMode(
        hasSecretTextInput = hasSecretTextInput(question, actions),
        secretBlocked = secretBlocked,
        answerable = answerable,
        showsSendButton = answerable && !quickPick,
        insertDraft = insertDraft,
        pick = AgentOptionPick.of(quickPick, insertDraft != null),
    )
}

private fun hasSecretTextInput(
    question: AgentItemBody.Question,
    actions: AgentItemActions,
): Boolean = actions.secretAnswers && question.questions.any { it.secret && it.allowText }

private class AgentAskedAnswer(
    val options: Set<String>,
    val text: TextFieldState,
)

private class AgentAskedControls(
    val enabled: Boolean,
    val secretTyping: Boolean,
    val pick: AgentOptionPick,
    val onSelect: (String) -> Unit,
)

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
                if (controls.pick != AgentOptionPick.Select) {
                    AgentQuestionPickRow(
                        option,
                        enabled = controls.pick == AgentOptionPick.InsertDraft || controls.enabled,
                        insertsDraft = controls.pick == AgentOptionPick.InsertDraft,
                    ) { controls.onSelect(option.id) }
                    return@forEach
                }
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
    mode: AgentQuestionCardMode,
    groupChat: Boolean,
) {
    val anySecret = question.questions.any { it.secret }
    val note =
        when {
            mode.secretBlocked || question.answerViaMessage && anySecret -> R.string.agent_question_secret
            groupChat && mode.insertDraft != null && question.questions.any { it.options.isNotEmpty() } ->
                R.string.agent_question_mention_inserted
            question.answerViaMessage && groupChat -> R.string.agent_question_reply_mention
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
            textObfuscationMode = TextObfuscationMode.Hidden,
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
        WhiteNoiseSelectionCheckbox(checked = selected, enabled = enabled)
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
