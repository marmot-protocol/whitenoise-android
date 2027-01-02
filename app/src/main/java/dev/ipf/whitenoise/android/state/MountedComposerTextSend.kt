package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
        awaitHandoverAdmission = request.awaitDispatchAdmission,
        claimHandover = { controller.editingMessageId == null && request.beginDispatch() },
        dictationRecovery =
            request.untranslated?.let { TextFieldValue(it, TextRange(it.length)) } ?: request.reservedDraft,
        onDictationDraftRestored = request.onDraftRestored,
        onAccepted = request.onPendingShown,
    )

/**
 * Sends the mounted draft after revalidating its recipient and pending model choice.
 * [claimHandover] is asked once, in the frame the pending message would appear; false publishes nothing.
 * An open edit publishes without asking it, so an owner that can take the text back passes [allowEdit] false.
 * [dictationRecovery] restores the reserved draft or the original words of a translated dictation.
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
    awaitHandoverAdmission: (suspend () -> Boolean)? = null,
    claimHandover: () -> Boolean = { true },
    dictationRecovery: TextFieldValue? = null,
    onDictationDraftRestored: () -> Unit = {},
    onAccepted: () -> Unit = {},
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val group = controller.group.groupIdHex
    val pendingClear = captureDraftForSend(account, group)
    var acceptedClear = pendingClear
    var deferredRecovery: Job? = null
    val runtime = runtimeGeneration
    val progress = controller.retainedAgentRequestProgress()
    val sameRoute = awaitHandoverAdmission?.let { captureAgentPromptRoute(controller) }
    val prompt =
        prepareAgentAddressedComposerPrompt(controller, progress, text, allowAgentFollowUp, composerPrompt)
            ?: return false
    if (awaitHandoverAdmission?.invoke() == false || sameRoute?.invoke() == false) return false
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
            deferredRecovery?.cancel()
            prompt.modelChoices.forEach(progress::finishModelPrompt)
            acceptedClear?.let { clearDraftAfterSuccessfulSend(it, textOnly = true) }
            onSendSettled(true)
        },
        onTerminalFailure = {
            val toRestore = pendingClear.takeIf { accepted && !durablyAccepted }
            if (toRestore != null) {
                deferredRecovery?.cancel()
                deferredRecovery =
                    restoreMountedDraftOnFailure(toRestore, dictationRecovery, runtime) { restored ->
                        acceptedClear = restored
                        if (restored.generation != toRestore.generation) onDictationDraftRestored()
                    }
            }
            onSendSettled(false)
        },
    )
    return durablyAccepted
}

/** Defer dictation recovery until the same account can use its composer again. */
private fun WhiteNoiseAppState.restoreMountedDraftOnFailure(
    token: DraftSendClearToken,
    dictationDraft: TextFieldValue?,
    runtime: Int,
    onRestored: (DraftSendClearToken) -> Unit,
): Job? {
    fun accountCurrent() = dictationDraftRecoveryAccountCurrent(token.accountRef, runtime)

    fun recoveryAllowed() = appLock.dictationWorkAllowed

    fun restore() = onRestored(composerDraftExpansionBridge.restoreAfterTerminalFailure(token, dictationDraft))

    return when {
        dictationDraft == null -> {
            restore()
            null
        }
        !accountCurrent() -> null
        recoveryAllowed() -> {
            restore()
            null
        }
        else ->
            mutationsScope.launch {
                snapshotFlow { !accountCurrent() || recoveryAllowed() }
                    .combine(appLock.admissionRevision) { _, _ -> !accountCurrent() || recoveryAllowed() }
                    .first { it }
                if (accountCurrent() && recoveryAllowed()) restore()
            }
    }
}

/** Recheck the account and runtime captured when the pending send began. */
private fun WhiteNoiseAppState.dictationDraftRecoveryAccountCurrent(
    accountRef: String,
    runtime: Int,
): Boolean = runtime == runtimeGeneration && canUseDictationAccount(accountRef)
