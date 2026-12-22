@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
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

/** Ids asked as secret. An id asked both ways counts as secret, so its answer is never kept outside the card. */
private fun AgentItemBody.Question.secretIds(): Set<String> = questions.filter { it.secret }.mapTo(HashSet()) { it.id }

/**
 * One field per question; a later version may add questions. An ordinary field belongs to [draft], which outlives the
 * row. A secret one belongs to this card alone. A field starts over when its question turns secret or ordinary, so a
 * masked answer never lands in a plain one that every member reads. Secret field buffers are overwritten and cleared
 * on backgrounding (`ON_STOP`), on disposal, and when replaced.
 */
@Composable
internal fun rememberQuestionFields(
    rowId: String,
    question: AgentItemBody.Question,
    draft: AgentQuestionDraft,
): Map<String, TextFieldState> {
    val secrets = remember(rowId) { HashMap<String, TextFieldState>() }
    val secretIds = question.secretIds()
    val removed = secrets.keys - secretIds
    removed.forEach { secrets.remove(it)?.clearSecretText() }
    draft.retainFields(question.questions.mapTo(HashSet()) { it.id } - secretIds)
    if (secretIds.isNotEmpty()) {
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
            secrets.values.forEach { it.clearSecretText() }
        }
    }
    DisposableEffect(rowId, secrets) {
        onDispose { secrets.values.forEach { it.clearSecretText() } }
    }
    return question.questions.associate { asked ->
        val id = asked.id
        id to if (id in secretIds) secrets.getOrPut(id) { TextFieldState() } else draft.field(id)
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

/** Selection metadata for one asked question, used to reset choices when privacy or selection mode changes. */
private data class QuestionSelectionKey(
    val secret: Boolean,
    val multiple: Boolean,
)

/** Reconciled option selections for one question card, keyed by question id. */
internal class QuestionSelectionState {
    private val keys = HashMap<String, QuestionSelectionKey>()
    private var current: Map<String, Set<String>> = emptyMap()

    /** The current option selections reconciled against the latest question definition. */
    var selected: Map<String, Set<String>> by mutableStateOf(emptyMap())
        private set

    /**
     * Reconciles stored selections against [questions], clearing any question whose secrecy or selection mode
     * changed, dropping removed questions, and pruning obsolete option ids.
     */
    fun reconcile(questions: List<AgentQuestion>) {
        val activeIds = questions.mapTo(HashSet()) { it.id }
        keys.keys.retainAll(activeIds)
        val next = LinkedHashMap<String, Set<String>>()
        questions.forEach { asked ->
            val expected = QuestionSelectionKey(secret = asked.secret, multiple = asked.multiple)
            val previous = keys.put(asked.id, expected)
            if (previous == expected) {
                val validIds = asked.options.mapTo(HashSet()) { it.id }
                val kept = current[asked.id].orEmpty().filterTo(LinkedHashSet()) { it in validIds }
                if (kept.isNotEmpty() && (asked.multiple || kept.size <= 1)) {
                    next[asked.id] = kept
                }
            }
        }
        if (next != current) {
            current = next
            selected = next
        }
    }

    /**
     * Toggles [optionId] for [asked] against the latest stored selection, replacing it for single-choice questions
     * and toggling it for multiple-choice ones so rapid taps before recomposition never overwrite each other.
     */
    fun update(
        asked: AgentQuestion,
        optionId: String,
    ) {
        val chosen = current[asked.id].orEmpty()
        val updated =
            when {
                !asked.multiple -> setOf(optionId)
                optionId in chosen -> chosen - optionId
                else -> chosen + optionId
            }
        val next = if (updated.isEmpty()) current - asked.id else current + (asked.id to updated)
        current = next
        selected = next
    }

    /** Unticks everything but remembers each question's mode, so the next tap counts. */
    fun clear() {
        current = emptyMap()
        selected = emptyMap()
    }
}

/** A card's ticked options: [ordinary] ones outlive the card, those of [secretIds] do not. */
internal class QuestionSelections(
    private val ordinary: QuestionSelectionState,
    private val secret: QuestionSelectionState,
    private val secretIds: Set<String>,
) {
    /** Every ticked option by question id. */
    val selected: Map<String, Set<String>> get() = ordinary.selected + secret.selected

    /** Toggles [optionId] for [asked] where that question's answer is held. */
    fun update(
        asked: AgentQuestion,
        optionId: String,
    ) = (if (asked.id in secretIds) secret else ordinary).update(asked, optionId)
}

/**
 * Keeps option selections for [rowId] aligned with [question]: clears selections when secrecy or single/multiple
 * selection mode changes, drops removed questions, and prunes option ids no longer offered. Ordinary selections belong
 * to [draft], which outlives the row. Secret ones belong to this card and are cleared on backgrounding (`ON_STOP`).
 */
@Composable
internal fun rememberQuestionSelections(
    rowId: String,
    question: AgentItemBody.Question,
    draft: AgentQuestionDraft,
): QuestionSelections {
    val secrets = remember(rowId) { QuestionSelectionState() }
    val secretIds = question.secretIds()
    val (secret, ordinary) = question.questions.partition { it.id in secretIds }
    secrets.reconcile(secret)
    draft.selections.reconcile(ordinary)
    if (secretIds.isNotEmpty()) LifecycleEventEffect(Lifecycle.Event.ON_STOP) { secrets.clear() }
    return QuestionSelections(draft.selections, secrets, secretIds)
}

/** Builds and sends the answer to [question], with its plain words unless secret. See [sendQuestionAnswers]. */
internal fun sendAnswers(
    question: AgentItemBody.Question,
    given: List<AgentQuestionAnswer>,
    words: (AgentItemBody.Question, List<AgentQuestionAnswer>) -> String,
    actions: AgentItemActions,
    typing: Map<String, TextFieldState>,
): Boolean {
    if (!validQuestionAnswers(question.questions, given)) return false
    val secret = question.questions.any { it.secret }
    val request = AgentRequest.Questions(given, words = words(question, given), secret = secret)
    return sendQuestionAnswers(question, request, actions, typing)
}

/** Verifies every asked question has a valid answer matching its offered options and single/multiple cardinality. */
internal fun validQuestionAnswers(
    questions: List<AgentQuestion>,
    given: List<AgentQuestionAnswer>,
): Boolean {
    val byId = given.associateBy { it.questionId }
    val complete = questions.isNotEmpty() && given.size == questions.size && byId.size == questions.size
    return complete &&
        questions.all { asked ->
            val answer = byId[asked.id] ?: return@all false
            val validIds = asked.options.mapTo(HashSet()) { it.id }
            val uniqueIds = answer.optionIds.toSet()
            val optionsValid = uniqueIds.size == answer.optionIds.size && uniqueIds.all { it in validIds }
            val cardinalityValid = asked.multiple || answer.optionIds.size <= 1
            val textValid = answer.text == null || (asked.allowText && answer.text.isNotBlank())
            val hasAnswer = answer.optionIds.isNotEmpty() || (asked.allowText && !answer.text.isNullOrBlank())
            val shapeValid = optionsValid && cardinalityValid && textValid
            shapeValid && hasAnswer
        }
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
