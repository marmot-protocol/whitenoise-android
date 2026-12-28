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
 * Enter submits through [submission], so both refuse the same draft. [modelAnswers] counts the model choices
 * answered with Use or Dismiss, and a new answer ends a Send still waiting for its recipients. Until
 * [recipientsKnown], the check cannot tell which agents the draft addresses, so it refuses the draft without that
 * being a model refusal: a Send waits instead. [captureTap] captures the reply, edit, files and saved agent at such a
 * Send, and its result turns false once any of them changes, so a Send waits for the draft it was pressed on even
 * when no recipient preview exists.
 */
internal data class ComposerModelSendCheck(
    val outgoing: String,
    val allowed: Boolean,
    val modelAnswers: Long = 0L,
    val recipientsKnown: Boolean = true,
    val captureTap: () -> () -> Boolean = { { true } },
) {
    /** True when the model choices of the agents [text] addresses refuse it. Such a Send never waits. */
    fun refuses(text: String): Boolean = !allowed && recipientsKnown && text == outgoing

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

/**
 * The check for [outgoing] once the agents it addresses are read: [mentions] is null while that read runs, and
 * [allows] says whether the model choices for the mentioned agents allow a prompt. [captureTap] pins a Send that waits
 * for that read to the draft it was pressed on.
 */
internal fun composerModelSendCheckFor(
    outgoing: String,
    mentions: Set<String>?,
    modelAnswers: Long,
    captureTap: () -> () -> Boolean = { { true } },
    allows: (Set<String>) -> Boolean,
): ComposerModelSendCheck =
    ComposerModelSendCheck(
        outgoing = outgoing,
        allowed = mentions?.let(allows) == true,
        modelAnswers = modelAnswers,
        recipientsKnown = mentions != null,
        captureTap = captureTap,
    )

/** True when the latest model check refuses [outgoing] for the agents it addresses, not while it still reads them. */
internal fun ComposerModelSendHolder.refuses(outgoing: String): Boolean = current?.refuses(outgoing) == true

/** Delegates submission gating through the holder's latest observed [ComposerModelSendCheck]. */
internal fun ComposerModelSendHolder.submissionFor(
    outgoing: String,
    draftText: String = outgoing,
    recipientPreview: ComposerAgentRecipientPreview? = null,
): ComposerAgentPrompt? =
    current
        .submissionFor(outgoing, draftText)
        ?.copy(recipientPreviewIsCurrent = recipientPreview?.isCurrent)

/** The prompt for [outgoing] sent from the draft [token] captured, marked when [outgoing] is its edited translation. */
internal fun ComposerModelSendHolder.submissionFor(
    outgoing: String,
    token: ComposerAcceptanceToken,
    recipientPreview: ComposerAgentRecipientPreview?,
): ComposerAgentPrompt? =
    submissionFor(outgoing, token.text, recipientPreview)
        ?.copy(exactText = token.translationEdit?.takeIf { it.open }?.text == outgoing)

/** Keeps the live model-send check readable at submit time while isolating keystroke reads from [ComposerBar]. */
internal class ComposerModelSendHolder {
    private var seeded = false
    var current: ComposerModelSendCheck? = null
        private set
    var allowed by mutableStateOf(true)
        private set

    var recipientPreview: ComposerAgentRecipientPreview? = null
        private set

    /** The last answer count a model check reported. The check stays once a choice was answered, so it keeps count. */
    private var modelAnswersSeen: Long? = null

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
     * choice answered with Use or Dismiss while a Send waits ends that Send, so an answer never publishes the draft.
     * Only a new answer does that: a prompt that uses up the last choice leaves the count, and the waiting Send, alone.
     */
    fun commit(
        check: ComposerModelSendCheck?,
        recipients: ComposerAgentRecipientPreview?,
    ) {
        seeded = true
        current = check
        check?.modelAnswers?.let { answers ->
            if (modelAnswersSeen?.let { it != answers } == true) waitingTap = null
            modelAnswersSeen = answers
        }
        recipientPreview = recipients
        agentMention = recipients?.let { preview -> preview.addressed?.let(::ComposerAgentMention) ?: agentMention }
        val nextAllowed = check?.allowed != false
        if (allowed != nextAllowed) allowed = nextAllowed
    }
}

/**
 * Observes the model gate and recipient preview outside [ComposerBar]'s restart scope. [holder] supplies the
 * current results to submission callbacks and lets the agent button update independently of Send. A Send tapped
 * before its recipients, or the model check's own read of them, were known calls [submit] again once both settle,
 * which rechecks the model.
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
    holder.SendWaitingTap(recipients, check, submit)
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
