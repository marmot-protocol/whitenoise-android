@file:Suppress("FunctionNaming") // Composables use the framework's naming convention.

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import kotlinx.coroutines.delay

/** How long a tapped Send waits for its recipients before the person is told. */
internal const val COMPOSER_WAITING_TAP_MS = 3_000L

/**
 * One Send tapped before its recipients were known. [isCurrent] ends with the draft state it captured, and
 * [targetLost] tells that it ended because the saved agent can no longer be addressed. [modelAcceptances] is the
 * count of models accepted with Use at the tap; a later Use ends the tap.
 */
internal class ComposerWaitingTap(
    val outgoing: String,
    val isCurrent: () -> Boolean,
    val targetLost: () -> Boolean,
    val onUnresolved: () -> Unit,
    val modelAcceptances: Long = 0L,
)

/**
 * Lets Send go once its recipients are known. Until then the tap waits, so it is neither lost nor sent to the wrong
 * agent. Tapping again keeps the running read and its time limit. Any edit to [textState] invalidates the waiting tap.
 * The caller checks the model first, so a draft the model check refuses never waits.
 */
internal fun ComposerModelSendHolder.admitsTap(
    outgoing: String,
    textState: ComposerTextState,
): Boolean {
    val preview = recipientPreview
    if (preview == null || preview.canSend(outgoing)) {
        waitingTap = null
        return true
    }
    if (waitingTap?.let { it.outgoing == outgoing && it.isCurrent() } != true) {
        val sameTap = preview.captureTap()
        val targetLost = preview.captureTargetLost()
        val revision = textState.contentGeneration
        waitingTap =
            ComposerWaitingTap(
                outgoing = outgoing,
                isCurrent = { textState.contentGeneration == revision && sameTap() },
                targetLost = { textState.contentGeneration == revision && targetLost() },
                onUnresolved = preview.onUnresolved,
                modelAcceptances = current?.modelAcceptances ?: 0L,
            )
        preview.refresh()
    }
    return false
}

/** Sends a [sendable] tap unless its draft changed since that frame. An end the person did not cause is reported. */
private fun ComposerWaitingTap.finish(
    sendable: Boolean,
    submit: () -> Unit,
) {
    when {
        sendable && isCurrent() -> submit()
        targetLost() -> onUnresolved()
    }
}

/**
 * Sends the waiting tap when [recipients] settle for the same draft, and drops it when the draft moves on. A tap that
 * ends for a reason the person did not cause is reported.
 */
@Composable
internal fun ComposerModelSendHolder.SendWaitingTap(
    recipients: ComposerAgentRecipientPreview?,
    submit: () -> Unit,
) {
    val tap = waitingTap ?: return
    val current = tap.isCurrent()
    val sameDraft = recipients == null || recipients.outgoing == tap.outgoing
    val ready = recipients == null || recipients.canSend(tap.outgoing)
    val currentSubmit by rememberUpdatedState(submit)
    key(tap) {
        LaunchedEffect(sameDraft, ready, current) {
            if (waitingTap !== tap) return@LaunchedEffect
            if (sameDraft && !ready && current) return@LaunchedEffect
            waitingTap = null
            tap.finish(sendable = ready && current, submit = currentSubmit)
        }
        LaunchedEffect(Unit) {
            delay(COMPOSER_WAITING_TAP_MS)
            if (waitingTap !== tap) return@LaunchedEffect
            waitingTap = null
            if (tap.isCurrent() || tap.targetLost()) tap.onUnresolved()
        }
    }
}
