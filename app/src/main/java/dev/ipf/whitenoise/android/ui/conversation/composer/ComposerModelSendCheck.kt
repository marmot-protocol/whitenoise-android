@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.HeldAgentModelPrompt
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentMention
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview

/** Whether an agent's model choice lets Send go, and where Send is held until the person resolves the choice. */
internal typealias ComposerModelGate = @Composable (String) -> ComposerModelSendCheck

/** Preview eligibility belongs to the exact outgoing draft checked in this composition. */
internal data class ComposerModelSendCheck(
    val outgoing: String,
    val allowed: Boolean,
    val held: AgentModelHeldSend,
    val composer: Any,
    val readChoices: () -> AgentModelPromptChoices?,
    val captureOwner: () -> (() -> Boolean)?,
) {
    /**
     * A keyboard action can arrive before recomposition. Text admission rechecks that new outgoing content. A blocked
     * Send is held, so choosing the agent's current model can send it.
     */
    fun submission(
        text: String,
        released: HeldAgentModelPrompt? = null,
        draftText: String = text,
    ): ComposerAgentPrompt? {
        if (released != null) {
            val onHeld = held.captureRefusal(text, composer, released.isCurrent)
            return ComposerAgentPrompt(text, released, onHeld, draftText = draftText).takeIf { released.isCurrent() }
        }
        held.hold(null)
        val owner = captureOwner()
        val onHeld = owner?.let { held.captureRefusal(text, composer, it) }
        val choices = readChoices().takeIf { text == outgoing }
        return if (!allowed && choices != null) {
            onHeld?.invoke(choices)
            null
        } else {
            ComposerAgentPrompt(text, onHeld = onHeld, draftText = draftText)
        }
    }
}

/** Ordinary composers submit directly; a model-aware composer can hold an attempted Send. */
internal fun ComposerModelSendCheck?.submissionFor(
    outgoing: String,
    released: HeldAgentModelPrompt?,
    draftText: String = outgoing,
): ComposerAgentPrompt? =
    if (this == null) {
        ComposerAgentPrompt(outgoing, draftText = draftText)
    } else {
        submission(outgoing, released, draftText)
    }

/** Delegates submission gating through the holder's latest observed [ComposerModelSendCheck]. */
internal fun ComposerModelSendHolder.submissionFor(
    outgoing: String,
    released: HeldAgentModelPrompt?,
    draftText: String = outgoing,
    recipientPreview: ComposerAgentRecipientPreview? = null,
): ComposerAgentPrompt? =
    current
        .submissionFor(outgoing, released, draftText)
        ?.copy(recipientPreviewIsCurrent = recipientPreview?.isCurrent)

/** Keeps the live model-send check readable at submit time while isolating keystroke reads from [ComposerBar]. */
internal class ComposerModelSendHolder {
    private var seeded = false
    var current: ComposerModelSendCheck? = null
        private set
    var allowed by mutableStateOf(true)
        private set

    var recipientPreview: ComposerAgentRecipientPreview? = null
        private set

    /** The Send that waits for [recipientPreview]. */
    var waitingTap by mutableStateOf<ComposerWaitingTap?>(null)

    /** The agents the agent button marks. It keeps the last resolved recipients while a new draft resolves. */
    var agentMention by mutableStateOf<ComposerAgentMention?>(null)
        private set

    /** Seeds the initial gate state before first read so a blocked draft never flashes Send enabled for one frame. */
    fun seedInitial(
        check: ComposerModelSendCheck?,
        recipients: ComposerAgentRecipientPreview?,
    ) {
        if (!seeded) commit(check, recipients)
    }

    /** Commits the latest draft checks after composition and keeps recipient reads scoped to the agent button. */
    fun commit(
        check: ComposerModelSendCheck?,
        recipients: ComposerAgentRecipientPreview?,
    ) {
        seeded = true
        current = check
        recipientPreview = recipients
        agentMention = recipients?.let { preview -> preview.addressed?.let(::ComposerAgentMention) ?: agentMention }
        val nextAllowed = check?.allowed != false
        if (allowed != nextAllowed) allowed = nextAllowed
    }
}

/**
 * Observes the model gate and recipient preview outside [ComposerBar]'s restart scope. [holder] supplies the
 * current results to submission callbacks and lets the agent button update independently of Send.
 */
@Composable
internal fun ComposerModelSendObserver(
    gate: ComposerModelGate?,
    preview: (@Composable (String) -> ComposerAgentRecipientPreview?)?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
    holder: ComposerModelSendHolder,
    submit: (HeldAgentModelPrompt?) -> Unit,
) {
    val check = composerModelSendCheck(gate, textState, translation)
    val recipients = composerRecipientPreview(preview, textState, translation)
    holder.seedInitial(check, recipients)
    SideEffect { holder.commit(check, recipients) }
    // Send delivers only a ready translation, the same check it makes when pressed, so a pending one sends nothing.
    val sendable = translation.outgoingForSubmission(textState.valueState.value.text, null)
    check?.let { it.SendReleasedDraft(sendable, { recipients?.canSend(it.outgoing) != false }, submit) }
    holder.SendWaitingTap(recipients) { submit(null) }
}

/** Evaluates the active draft or translated text for model-aware Send. */
@Composable
internal fun composerModelSendCheck(
    gate: ComposerModelGate?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
): ComposerModelSendCheck? {
    if (gate == null) return null
    val draft = textState.valueState.value.text
    val outgoing = translation?.outgoingFor(draft) ?: draft
    return gate(outgoing)
}

/** Revalidates the live translation before an automatic release can send it. */
internal fun ComposerTranslationState?.outgoingForSubmission(
    draft: String,
    heldOutgoing: String?,
): String? = (if (this == null) draft else outgoingFor(draft))?.takeIf { heldOutgoing == null || heldOutgoing == it }

/**
 * True when Send would dispatch the draft now: a new message with attachments needs [attachmentSendEnabled], and
 * anything else needs [text]. Send checks this before the model check can hold it, so a held Send is always one its
 * release can send, and the recovery never says "Send with" for a draft that would stay in the composer.
 */
internal fun composerSendGoesOut(
    text: String,
    sendsAttachments: Boolean,
    attachmentSendEnabled: Boolean,
): Boolean = if (sendsAttachments) attachmentSendEnabled else text.isNotBlank()

/**
 * Sends the held draft through [submit] once it is released, if it is still this composition's draft. [submit] checks
 * the model again, so a choice that still blocks holds the draft again. [sendable] is the text Send would deliver now,
 * or null while there is none, such as during a pending translation. It is published with the draft's choices for the
 * recovery label and the release, and a claim matches the same text, so all three compare the same draft.
 */
@Composable
internal fun ComposerModelSendCheck.SendReleasedDraft(
    sendable: String?,
    recipientsReady: () -> Boolean,
    submit: (HeldAgentModelPrompt) -> Unit,
) {
    val releases = held.releases
    // A composer that opens later must not send a draft released before it was there.
    val opened = remember(held) { releases }
    val dispatch by rememberUpdatedState {
        if (recipientsReady()) held.take(sendable, readChoices(), composer)?.let(submit)
    }
    val choices = readChoices()
    val ready = allowed && choices != null && recipientsReady()
    SideEffect { held.showOutgoing(composer, sendable, choices) }
    LaunchedEffect(held, releases, ready) {
        // Each recovery can settle one recipient. Leave the send held until all its choices are ready.
        if (releases > opened && ready) dispatch()
    }
}
