package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest

/**
 * Sends a dictation as the mounted chat's ordinary text; its handover is the frame the message appears.
 * An edit opened since the Send refuses it, because its text was never meant to replace another message.
 */
internal suspend fun WhiteNoiseAppState.sendMountedDictationText(
    controller: ConversationController,
    request: ConversationDictationSendRequest,
): Boolean =
    sendConversationText(
        controller,
        request.payload,
        onSendSettled = request.onTextSendSettled,
        allowEdit = false,
        claimHandover = { controller.editingMessageId == null && request.beginDispatch() },
        dictationRecoveryText = request.untranslated,
        onAccepted = request.onPendingShown,
    )

/**
 * Sends the mounted draft after revalidating its recipient and pending model choice.
 * [claimHandover] is asked once, in the frame the pending message would appear; false publishes nothing.
 * An open edit publishes without asking it, so an owner that can take the text back passes [allowEdit] false.
 * [dictationRecoveryText] restores original words for translated dictation. Other sends restore the captured draft.
 */
@Suppress("LongParameterList", "ReturnCount") // Missing account and a held model both leave the draft intact.
internal suspend fun WhiteNoiseAppState.sendConversationText(
    controller: ConversationController,
    text: String,
    onPresentationAccepted: (String) -> Unit = {},
    onSendSettled: (durablyAccepted: Boolean) -> Unit = {},
    allowAgentFollowUp: Boolean = false,
    composerPrompt: ComposerAgentPrompt? = null,
    allowEdit: Boolean = true,
    claimHandover: () -> Boolean = { true },
    dictationRecoveryText: String? = null,
    onAccepted: () -> Unit = {},
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val group = controller.group.groupIdHex
    val pendingClear = captureDraftForSend(account, group)
    var acceptedClear = pendingClear
    val progress = controller.retainedAgentRequestProgress()
    val prompt =
        prepareAgentAddressedComposerPrompt(controller, progress, text, allowAgentFollowUp, composerPrompt)
            ?: return false
    var accepted = false
    var durablyAccepted = false
    controller.send(
        text = prompt.text,
        draft = ComposerTextDraftAdmission(pendingClear, claimHandover, composerPrompt?.exactText == true),
        allowEdit = allowEdit,
        onPresentationAccepted = onPresentationAccepted,
        onAccepted = {
            accepted = true
            pendingClear?.let(composerDraftExpansionBridge::hideForPendingSend)
            onAccepted()
        },
        onDurablyAccepted = {
            durablyAccepted = true
            prompt.modelChoices.forEach(progress::finishModelPrompt)
            acceptedClear?.let { clearDraftAfterSuccessfulSend(it, textOnly = true) }
            onSendSettled(true)
        },
        onTerminalFailure = {
            val toRestore = pendingClear.takeIf { accepted && !durablyAccepted }
            if (toRestore != null) {
                acceptedClear =
                    composerDraftExpansionBridge.restoreAfterTerminalFailure(toRestore, dictationRecoveryText)
            }
            onSendSettled(false)
        },
    )
    return durablyAccepted
}
