package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest

/** Sends a dictation as the mounted chat's ordinary text; its handover is the frame the message appears. */
internal suspend fun WhiteNoiseAppState.sendMountedDictationText(
    controller: ConversationController,
    request: ConversationDictationSendRequest,
): Boolean =
    sendConversationText(
        controller,
        request.payload,
        onSendSettled = request.onTextSendSettled,
        claimHandover = request.beginDispatch,
        onAccepted = request.onPendingShown,
    )

/**
 * Sends the mounted draft after revalidating its recipient and pending model choice.
 * [claimHandover] is asked once, in the frame the pending message would appear; false publishes nothing.
 */
@Suppress("LongParameterList", "ReturnCount") // Missing account and a held model both leave the draft intact.
internal suspend fun WhiteNoiseAppState.sendConversationText(
    controller: ConversationController,
    text: String,
    onPresentationAccepted: (String) -> Unit = {},
    onSendSettled: (durablyAccepted: Boolean) -> Unit = {},
    allowAgentFollowUp: Boolean = false,
    composerPrompt: ComposerAgentPrompt? = null,
    claimHandover: () -> Boolean = { true },
    onAccepted: () -> Unit = {},
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val group = controller.group.groupIdHex
    val pendingClear = captureDraftForSend(account, group)
    val progress = controller.retainedAgentRequestProgress()
    val prompt =
        prepareAgentAddressedComposerPrompt(controller, progress, text, allowAgentFollowUp, composerPrompt)
            ?: return false
    var accepted = false
    var durablyAccepted = false
    controller.send(
        text = prompt.text,
        draft = ComposerTextDraftAdmission(pendingClear, composerPrompt?.released?.choices, claimHandover),
        onPresentationAccepted = onPresentationAccepted,
        onAccepted = {
            accepted = true
            pendingClear?.let(composerDraftExpansionBridge::hideForPendingSend)
            onAccepted()
        },
        onDurablyAccepted = {
            durablyAccepted = true
            prompt.modelChoices.forEach(progress::finishModelPrompt)
            pendingClear?.let { clearDraftAfterSuccessfulSend(it, textOnly = true) }
            onSendSettled(true)
        },
        onTerminalFailure = {
            val toRestore = pendingClear.takeIf { accepted && !durablyAccepted }
            toRestore?.let(composerDraftExpansionBridge::restoreAfterTerminalFailure)
            onSendSettled(false)
        },
    )
    return durablyAccepted
}
