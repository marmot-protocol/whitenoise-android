@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import dev.ipf.whitenoise.android.translation.ComposerTranslationState

/** Whether an agent's model choice lets Send go, and where Send is held until the person resolves the choice. */
internal class ComposerModelGate(
    val held: AgentModelHeldSend,
    val allows: @Composable (String) -> Boolean,
)

/** Preview eligibility belongs to the exact outgoing draft checked in this composition. */
internal data class ComposerModelSendCheck(
    val outgoing: String,
    val allowed: Boolean,
    val held: AgentModelHeldSend? = null,
) {
    /**
     * A keyboard action can arrive before recomposition. Text admission rechecks that new outgoing content. A blocked
     * Send is held, so choosing the agent's current model can send it.
     */
    fun blocks(
        text: String,
        hasAttachments: Boolean,
    ): Boolean = (if (text == outgoing) !allowed else hasAttachments).also { if (it) held?.hold(text) }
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
    return ComposerModelSendCheck(outgoing, gate.allows(outgoing), gate.held)
}

/**
 * Sends the held draft through [submit] once it is released, if it is still this composition's draft. [submit] checks
 * the model again, so a choice that still blocks holds the draft again.
 */
@Composable
internal fun ComposerModelSendCheck.SendReleasedDraft(submit: () -> Unit) {
    val held = held ?: return
    val releases = held.releases
    // A composer that opens later must not send a draft released before it was there.
    val opened = remember(held) { releases }
    val send by rememberUpdatedState(submit)
    LaunchedEffect(held, releases) {
        if (releases > opened && held.take() == outgoing) send()
    }
}
