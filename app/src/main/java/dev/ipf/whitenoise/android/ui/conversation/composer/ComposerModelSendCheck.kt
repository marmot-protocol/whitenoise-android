@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentMention
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview

/** Whether an agent's model choice lets Send go. */
internal typealias ComposerModelGate = @Composable (String) -> ComposerModelSendCheck

/**
 * Whether the agents' model choices for [outgoing] allow a prompt now. The Send button is enabled by [allowed], and
 * Enter submits through [submission], so both refuse the same draft. [modelAcceptances] counts the models accepted
 * with Use, which ends a Send still waiting for its recipients.
 */
internal data class ComposerModelSendCheck(
    val outgoing: String,
    val allowed: Boolean,
    val modelAcceptances: Long = 0L,
) {
    /**
     * The prompt for [text], or null while the model check refuses it, which leaves the draft in the composer as the
     * disabled Send button does. A keyboard action can arrive before recomposition with text this check has not seen,
     * so that text goes on to native admission, which checks its models again.
     */
    fun submission(
        text: String,
        draftText: String = text,
    ): ComposerAgentPrompt? = ComposerAgentPrompt(text, draftText = draftText).takeIf { allowed || text != outgoing }
}

/** Ordinary composers submit directly; a model-aware composer refuses a draft its model check refuses. */
internal fun ComposerModelSendCheck?.submissionFor(
    outgoing: String,
    draftText: String = outgoing,
): ComposerAgentPrompt? =
    if (this == null) {
        ComposerAgentPrompt(outgoing, draftText = draftText)
    } else {
        submission(outgoing, draftText)
    }

/** Delegates submission gating through the holder's latest observed [ComposerModelSendCheck]. */
internal fun ComposerModelSendHolder.submissionFor(
    outgoing: String,
    draftText: String = outgoing,
    recipientPreview: ComposerAgentRecipientPreview? = null,
): ComposerAgentPrompt? =
    current
        .submissionFor(outgoing, draftText)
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

    /**
     * Commits the latest draft checks after composition and keeps recipient reads scoped to the agent button. A model
     * accepted with Use since a Send started waiting ends that Send, so accepting a model never publishes the draft.
     */
    fun commit(
        check: ComposerModelSendCheck?,
        recipients: ComposerAgentRecipientPreview?,
    ) {
        seeded = true
        current = check
        if (waitingTap?.let { it.modelAcceptances != (check?.modelAcceptances ?: 0L) } == true) waitingTap = null
        recipientPreview = recipients
        agentMention = recipients?.let { preview -> preview.addressed?.let(::ComposerAgentMention) ?: agentMention }
        val nextAllowed = check?.allowed != false
        if (allowed != nextAllowed) allowed = nextAllowed
    }
}

/**
 * Observes the model gate and recipient preview outside [ComposerBar]'s restart scope. [holder] supplies the
 * current results to submission callbacks and lets the agent button update independently of Send. A Send tapped
 * before its recipients were known calls [submit] again once they settle, which rechecks the model.
 */
@Composable
internal fun ComposerModelSendObserver(
    gate: ComposerModelGate?,
    preview: (@Composable (String) -> ComposerAgentRecipientPreview?)?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
    holder: ComposerModelSendHolder,
    submit: () -> Unit,
) {
    val check = composerModelSendCheck(gate, textState, translation)
    val recipients = composerRecipientPreview(preview, textState, translation)
    holder.seedInitial(check, recipients)
    SideEffect { holder.commit(check, recipients) }
    holder.SendWaitingTap(recipients, submit)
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

/** The text Send delivers for [draft]: the draft itself, or its current translation, or null while none is ready. */
internal fun ComposerTranslationState?.outgoingForSubmission(draft: String): String? =
    if (this == null) {
        draft
    } else {
        outgoingFor(draft)
    }

/**
 * True when Send would dispatch the draft now: a new message with attachments needs [attachmentSendEnabled], and
 * anything else needs [text]. Send checks this before the model check, so an empty draft or attachments that are still
 * being prepared or already sending never reach it.
 */
internal fun composerSendGoesOut(
    text: String,
    sendsAttachments: Boolean,
    attachmentSendEnabled: Boolean,
): Boolean = if (sendsAttachments) attachmentSendEnabled else text.isNotBlank()
