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
 * [targetLost] tells that it ended because the saved agent can no longer be addressed.
 */
internal class ComposerWaitingTap(
    val outgoing: String,
    val isCurrent: () -> Boolean,
    val targetLost: () -> Boolean,
    val onUnresolved: () -> Unit,
)

/**
 * Lets Send go once its recipients are known, both to the recipient preview and to the model check. Until then the tap
 * waits, so it is neither lost nor sent to the wrong agent. Tapping again keeps the running read and its time limit.
 * Any edit to [textState] invalidates the waiting tap, and so does a change to the reply, edit, files or saved agent
 * that the model check or the recipient preview captures. Every waiting tap has one of the two, so a tap made while
 * only the model check reads the recipients is pinned to its draft too. The caller rejects a known model refusal
 * first, so a draft the model check refuses never waits.
 */
internal fun ComposerModelSendHolder.admitsTap(
    outgoing: String,
    textState: ComposerTextState,
): Boolean {
    val preview = recipientPreview
    val previewReady = preview == null || preview.canSend(outgoing)
    if (previewReady && current.knowsRecipientsOf(outgoing)) {
        waitingTap = null
        return true
    }
    if (waitingTap?.let { it.outgoing == outgoing && it.isCurrent() } != true) {
        waitingTap = waitingTapFor(outgoing, textState, preview)
        if (!previewReady) preview.refresh()
    }
    return false
}

/**
 * A Send on [outgoing] that waits, pinned to the text revision and to the reply, edit, files and saved agent that the
 * model check and [preview] capture now.
 */
private fun ComposerModelSendHolder.waitingTapFor(
    outgoing: String,
    textState: ComposerTextState,
    preview: ComposerAgentRecipientPreview?,
): ComposerWaitingTap {
    val sameDraft = current?.captureTap?.invoke() ?: { true }
    val sameTap = preview?.captureTap?.invoke() ?: { true }
    val targetLost = preview?.captureTargetLost?.invoke() ?: { false }
    val revision = textState.contentGeneration
    return ComposerWaitingTap(
        outgoing = outgoing,
        isCurrent = { textState.contentGeneration == revision && sameDraft() && sameTap() },
        targetLost = { textState.contentGeneration == revision && targetLost() },
        onUnresolved = preview?.onUnresolved ?: {},
    )
}

/** False only while this check is still reading which agents [outgoing] addresses. */
private fun ComposerModelSendCheck?.knowsRecipientsOf(outgoing: String): Boolean {
    if (this == null) return true
    return recipientsKnown || this.outgoing != outgoing
}

/**
 * False once this check reads other text than [outgoing], as after translate mode closes or changes language. A Send
 * that waits is for the text it was pressed on, so it ends then. No check at all leaves the Send to the preview.
 */
private fun ComposerModelSendCheck?.reads(outgoing: String): Boolean = this == null || this.outgoing == outgoing

/** True once this check knows which agents [outgoing], the text it reads, addresses. */
private fun ComposerModelSendCheck?.hasRead(outgoing: String): Boolean {
    if (this == null) return true
    return this.outgoing == outgoing && recipientsKnown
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
 * Sends the waiting tap when [recipients] and the [model] check's read of them settle for the same draft, and drops it
 * when the draft moves on, including when either of them starts reading other text than the tap's. A tap that ends
 * for a reason the person did not cause is reported.
 */
@Composable
internal fun ComposerModelSendHolder.SendWaitingTap(
    recipients: ComposerAgentRecipientPreview?,
    model: ComposerModelSendCheck?,
    submit: () -> Unit,
) {
    val tap = waitingTap ?: return
    val current = tap.isCurrent()
    val sameDraft = (recipients == null || recipients.outgoing == tap.outgoing) && model.reads(tap.outgoing)
    val ready = (recipients == null || recipients.canSend(tap.outgoing)) && model.hasRead(tap.outgoing)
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
