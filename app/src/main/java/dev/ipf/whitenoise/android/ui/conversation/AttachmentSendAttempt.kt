package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * One tap on Send with attachments staged, from the tap until it is accepted or refused.
 *
 * Many checks between the tap and the message row can refuse the send, and the attachments then stay in the composer.
 * Some of them say why. This makes sure the person hears about every other refusal, so a tap never ends in silence.
 */
internal class AttachmentSendAttempt(
    private val appState: WhiteNoiseAppState,
    private val claim: StagedAttachmentSendClaim,
    prompt: ComposerAgentPrompt,
    private val announceRefusal: Boolean = true,
    private val onResult: (accepted: Boolean) -> Unit,
) {
    private val noticesAtTap = appState.raisedToasts
    private var heldForModel = false
    private var shown = false

    /** The tapped caption. A send held for a model choice shows its own notice in the composer. */
    val caption =
        prompt.copy(
            onHeld =
                prompt.onHeld?.let { showHeld ->
                    { choices ->
                        heldForModel = true
                        showHeld(choices)
                    }
                },
        )

    /** The message row is on screen, so its own progress and failure states report the rest of this send. */
    fun markShown() {
        shown = true
    }

    /** Settles the tap, telling the person about a refusal that nothing else explained since the tap. */
    fun settle(accepted: Boolean) {
        val explained = shown || heldForModel || appState.raisedToasts != noticesAtTap
        if (!accepted && announceRefusal && !explained) {
            appState.present(if (claim.isHeld) R.string.message_discard_still_sending else R.string.toast_send_failed)
        }
        onResult(accepted)
    }

    /** Settles the tap without a notice, because the person chose not to send. */
    fun cancelled() = onResult(false)
}
