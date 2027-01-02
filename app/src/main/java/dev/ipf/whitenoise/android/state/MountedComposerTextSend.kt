package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest

/**
 * Sends a dictation as the mounted chat's ordinary text; its handover is the frame the message appears.
 * An edit opened since the Send refuses it, because its text was never meant to replace another message.
 */
internal suspend fun WhiteNoiseAppState.sendMountedDictationText(
    controller: ConversationController,
    request: ConversationDictationSendRequest,
): Boolean {
    val account = request.accountRef
    val group = request.groupIdHex
    val retained = request.reserveMountedText != null
    val revision = composerDraftGeneration(account, group)
    if (retained) {
        composerDraftExpansionBridge.flushText(account, group)
        val saved = messageDraftRepository.draft(account, group).getOrNull()
        if (saved?.content != request.recoveryText || composerDraftGeneration(account, group) != revision) return false
    }
    return sendConversationText(
        controller,
        request.payload,
        onSendSettled = request.onTextSendSettled,
        allowEdit = false,
        retainDictation = retained,
        claimHandover = {
            controller.editingMessageId == null &&
                (!retained || composerDraftGeneration(account, group) == revision) &&
                request.beginDispatch()
        },
        onAccepted = request.onPendingShown,
    )
}

/**
 * Sends the mounted draft after revalidating its recipient and pending model choice.
 * [claimHandover] is asked once, in the frame the pending message would appear; false publishes nothing.
 * An open edit publishes without asking it, so an owner that can take the text back passes [allowEdit] false.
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
    retainDictation: Boolean = false,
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
        draft =
            ComposerTextDraftAdmission(pendingClear, claimHandover, composerPrompt?.exactText == true, retainDictation),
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

/** Commit the optimistic row before settling a retained dictation. Artwork sends settle their own receipt. */
internal fun ConversationController.recordComposerAcceptance(
    optimisticKey: String,
    summary: SendSummaryFfi,
    clientToken: String,
    draft: ComposerTextDraftAdmission?,
    input: ComposerSendInput,
) {
    recordOptimisticSendAcceptance(optimisticKey, summary)
    if (draft?.retainDictation == true && input.artwork.isEmpty() && input.recovered == null) {
        appState.completeTaggedComposerDraft(clientToken)
    }
}
