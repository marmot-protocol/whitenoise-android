package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.OutgoingSecretKind
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.containsAccidentalSecret
import dev.ipf.whitenoise.android.ui.common.clearSecretText
import dev.ipf.whitenoise.android.ui.conversation.composer.PendingSecretSend
import dev.ipf.whitenoise.android.ui.conversation.composer.SecretSendConfirmation
import dev.ipf.whitenoise.android.ui.conversation.composer.SecretSendConfirmationDialog

/**
 * The key a secret answer in [given] would hand to the agent, or null when there is nothing to confirm. An answer that
 * also holds a key outside its secret questions is refused as it is sent, so nobody is asked about it first.
 */
internal fun secretAnswerKeyKind(
    question: AgentItemBody.Question,
    given: List<AgentQuestionAnswer>,
): OutgoingSecretKind? {
    val secretIds = question.secretIds()
    val secretTexts = given.filter { it.questionId in secretIds }.mapNotNull { it.text }
    val kind = OutgoingSecretDetector.detect(secretTexts.joinToString("\n")) ?: return null
    val request = AgentRequest.Questions(given, words = "", secret = true, secretQuestionIds = secretIds)
    return kind.takeUnless { request.containsAccidentalSecret() }
}

/**
 * Wraps [send] so a private key typed for a secret question goes out only after the composer's confirmation. The held
 * send keeps no copy of the key: confirming reads [selections] and [fields] again, so a cleared card sends nothing. The
 * dialog is withdrawn in the background and when [owner] changes, such as another account or a revised question.
 */
@Composable
internal fun confirmSecretKeyBeforeSend(
    owner: Any,
    question: AgentItemBody.Question,
    selections: QuestionSelections,
    fields: Map<String, TextFieldState>,
    send: (List<AgentQuestionAnswer>) -> Unit,
): (List<AgentQuestionAnswer>) -> Unit {
    val confirmation = remember(owner) { SecretSendConfirmation(owner) }
    val sendHeld by rememberUpdatedState {
        val typed = fields.mapValues { (_, field) -> field.text.toString() }
        agentQuestionAnswers(question.questions, selections.selected, typed)?.let(send)
        Unit
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { confirmation.dismissPendingSend() }
    SecretSendConfirmationDialog(
        confirmation,
        onRemoveKey = {
            confirmation.dismissPendingSend()
            question.secretIds().forEach { fields[it]?.removeSecretKeys() }
        },
        privateKeyTitleRes = R.string.agent_secret_send_title_nsec,
        encryptedKeyTitleRes = R.string.agent_secret_send_title_ncryptsec,
    )
    return { given ->
        val kind = secretAnswerKeyKind(question, given)
        if (kind == null) send(given) else confirmation.holdSend(PendingSecretSend(kind, onConfirm = { sendHeld() }))
    }
}

/** Takes detected keys out of a secret field and keeps the rest, without leaving them in its undo history. */
private fun TextFieldState.removeSecretKeys() {
    val kept = OutgoingSecretDetector.stripSecrets(text.toString())
    if (kept.length == text.length) return
    clearSecretText()
    if (kept.isNotEmpty()) setTextAndPlaceCursorAtEnd(kept)
}
