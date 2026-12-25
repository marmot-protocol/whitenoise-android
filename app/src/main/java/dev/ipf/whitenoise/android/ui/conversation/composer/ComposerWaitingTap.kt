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

/** One Send tapped before its recipients were known. [isCurrent] ends with the reply, edit or files it had. */
internal class ComposerWaitingTap(
    val outgoing: String,
    val isCurrent: () -> Boolean,
)

/**
 * Lets Send go once its recipients are known. Until then the tap waits, so it is neither lost nor sent to the wrong
 * agent. Tapping again keeps the running read and its time limit. [sameText] fails once the draft text is edited.
 */
internal fun ComposerModelSendHolder.admitsTap(
    outgoing: String,
    sameText: () -> Boolean = { true },
): Boolean {
    val preview = recipientPreview
    if (preview == null || preview.canSend(outgoing)) {
        waitingTap = null
        return true
    }
    if (waitingTap?.let { it.outgoing == outgoing && it.isCurrent() } != true) {
        val captured = preview.captureTap()
        waitingTap = ComposerWaitingTap(outgoing) { captured() && sameText() }
        preview.refresh()
    }
    return false
}

/** Sends the waiting tap when [recipients] settle for the same draft, and drops it when the draft moves on. */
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
    val currentRecipients by rememberUpdatedState(recipients)
    key(tap) {
        LaunchedEffect(sameDraft, ready, current) {
            if (waitingTap !== tap) return@LaunchedEffect
            if (sameDraft && !ready && current) return@LaunchedEffect
            waitingTap = null
            if (ready && current && tap.isCurrent()) currentSubmit()
        }
        LaunchedEffect(Unit) {
            delay(COMPOSER_WAITING_TAP_MS)
            if (waitingTap !== tap) return@LaunchedEffect
            waitingTap = null
            if (tap.isCurrent()) currentRecipients?.onUnresolved?.invoke()
        }
    }
}
