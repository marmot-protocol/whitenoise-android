@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.ui.common.clearSecretText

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
        if (admitted) question.questions.filter { it.secret }.forEach { typing[it.id]?.clearSecretText() }
    }
}

/**
 * One field per question for as long as the row lives; a later version may add questions. A field starts over when
 * its question turns secret or ordinary, so a masked answer never lands in a plain one that every member reads.
 * Secret field buffers are overwritten and cleared on backgrounding (`ON_STOP`), on disposal, and when replaced.
 */
@Composable
internal fun rememberQuestionFields(
    rowId: String,
    question: AgentItemBody.Question,
): Map<String, TextFieldState> {
    val typing = remember(rowId) { HashMap<String, Pair<Boolean, TextFieldState>>() }
    val activeIds = question.questions.mapTo(HashSet()) { it.id }
    val removedIterator = typing.entries.iterator()
    while (removedIterator.hasNext()) {
        val (id, entry) = removedIterator.next()
        if (id !in activeIds) {
            if (entry.first) entry.second.clearSecretText()
            removedIterator.remove()
        }
    }
    question.questions.forEach { asked ->
        val existing = typing[asked.id]
        if (existing?.first != asked.secret) {
            if (existing?.first == true) existing.second.clearSecretText()
            typing[asked.id] = asked.secret to TextFieldState()
        }
    }
    if (question.questions.any { it.secret }) {
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
            clearSecretQuestionFields(typing)
        }
    }
    DisposableEffect(rowId, typing) {
        onDispose { clearSecretQuestionFields(typing) }
    }
    return question.questions.associate { it.id to typing.getValue(it.id).second }
}

/** Overwrites and clears every secret [TextFieldState] currently tracked for a question card. */
private fun clearSecretQuestionFields(typing: Map<String, Pair<Boolean, TextFieldState>>) {
    typing.values.forEach { (secret, state) ->
        if (secret) state.clearSecretText()
    }
}

/** The primary Send answer button at the card's end. */
@Composable
internal fun AgentQuestionSendButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        AgentChoiceButton(
            label = stringResource(R.string.agent_question_send),
            primary = true,
            enabled = enabled,
            onClick = onClick,
        )
    }
}

/** Builds and sends the answer to [question], with its plain words unless secret. See [sendQuestionAnswers]. */
internal fun sendAnswers(
    question: AgentItemBody.Question,
    given: List<AgentQuestionAnswer>,
    words: (AgentItemBody.Question, List<AgentQuestionAnswer>) -> String,
    actions: AgentItemActions,
    typing: Map<String, TextFieldState>,
): Boolean {
    val secret = question.questions.any { it.secret }
    val request = AgentRequest.Questions(given, words = words(question, given), secret = secret)
    return sendQuestionAnswers(question, request, actions, typing)
}

/**
 * The words that stand for an answer in the plain rendering every member reads. A secret answer never reaches it
 * (D-041).
 */
@Composable
internal fun rememberAnswerWords(): (AgentItemBody.Question, List<AgentQuestionAnswer>) -> String {
    val secretWords = stringResource(R.string.agent_question_answered_secret)
    return { asked, given ->
        if (asked.questions.any { it.secret }) secretWords else agentAnswerSummary(asked.questions, given)
    }
}
