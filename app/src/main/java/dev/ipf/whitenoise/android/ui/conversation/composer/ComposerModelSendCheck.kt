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
    ): ComposerAgentPrompt? {
        if (released != null) {
            val onHeld = held.captureRefusal(text, composer, released.isCurrent)
            return ComposerAgentPrompt(text, released, onHeld).takeIf { released.isCurrent() }
        }
        held.hold(null)
        val owner = captureOwner()
        val onHeld = owner?.let { held.captureRefusal(text, composer, it) }
        val choices = readChoices().takeIf { text == outgoing }
        return if (!allowed && choices != null) {
            onHeld?.invoke(choices)
            null
        } else {
            ComposerAgentPrompt(text, onHeld = onHeld)
        }
    }
}

/** Ordinary composers submit directly; a model-aware composer can hold an attempted Send. */
internal fun ComposerModelSendCheck?.submissionFor(
    outgoing: String,
    released: HeldAgentModelPrompt?,
): ComposerAgentPrompt? = if (this == null) ComposerAgentPrompt(outgoing) else submission(outgoing, released)

/** Delegates submission gating through the holder's latest observed [ComposerModelSendCheck]. */
internal fun ComposerModelSendHolder.submissionFor(
    outgoing: String,
    released: HeldAgentModelPrompt?,
): ComposerAgentPrompt? = current.submissionFor(outgoing, released)

/** Keeps the live model-send check readable at submit time while isolating keystroke reads from [ComposerBar]. */
internal class ComposerModelSendHolder {
    private var seeded = false
    var current: ComposerModelSendCheck? = null
        private set
    var allowed by mutableStateOf(true)
        private set

    /** Seeds the initial gate state before first read so a blocked draft never flashes Send enabled for one frame. */
    fun seedInitial(check: ComposerModelSendCheck?) {
        if (seeded) return
        seeded = true
        current = check
        val nextAllowed = check?.allowed != false
        if (allowed != nextAllowed) allowed = nextAllowed
    }

    /** Commits the latest gate result after composition, invalidating Send only when [allowed] flips. */
    fun commit(check: ComposerModelSendCheck?) {
        seeded = true
        current = check
        val nextAllowed = check?.allowed != false
        if (allowed != nextAllowed) allowed = nextAllowed
    }
}

/**
 * Evaluates [gate] inside its own restart scope so typing does not recompose [ComposerBar]; [holder] exposes the
 * latest check to submission callbacks and only invalidates Send when [ComposerModelSendCheck.allowed] flips.
 */
@Composable
internal fun ComposerModelSendObserver(
    gate: ComposerModelGate?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
    holder: ComposerModelSendHolder,
    submit: (HeldAgentModelPrompt) -> Unit,
) {
    val check = composerModelSendCheck(gate, textState, translation)
    holder.seedInitial(check)
    SideEffect { holder.commit(check) }
    check?.SendReleasedDraft(submit)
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
 * Sends the held draft through [submit] once it is released, if it is still this composition's draft. [submit] checks
 * the model again, so a choice that still blocks holds the draft again.
 */
@Composable
internal fun ComposerModelSendCheck.SendReleasedDraft(submit: (HeldAgentModelPrompt) -> Unit) {
    val releases = held.releases
    // A composer that opens later must not send a draft released before it was there.
    val opened = remember(held) { releases }
    val dispatch by rememberUpdatedState {
        held.take(outgoing, readChoices(), composer)?.let(submit)
    }
    val ready = allowed && readChoices() != null
    LaunchedEffect(held, releases, ready) {
        // Each recovery can settle one recipient. Leave the send held until all its choices are ready.
        if (releases > opened && ready) dispatch()
    }
}
