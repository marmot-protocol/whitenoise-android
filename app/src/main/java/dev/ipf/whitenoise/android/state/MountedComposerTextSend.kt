package dev.ipf.whitenoise.android.state

/** Sends the mounted draft after revalidating its recipient and pending model choice. */
@Suppress("LongParameterList", "ReturnCount") // Missing account and a held model both leave the draft intact.
internal suspend fun WhiteNoiseAppState.sendConversationText(
    controller: ConversationController,
    text: String,
    onPresentationAccepted: (String) -> Unit = {},
    onSendSettled: (durablyAccepted: Boolean) -> Unit = {},
    allowAgentFollowUp: Boolean = false,
    composerPrompt: ComposerAgentPrompt? = null,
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
        draft = ComposerTextDraftAdmission(pendingClear, composerPrompt?.released?.choices),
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
