package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Capture the generation left by the handover, before upload and independent of the outgoing caption. */
internal fun ConversationController.keepDictatedCaption(
    row: ConversationController.QueuedAttachmentSend,
    words: String?,
) {
    if (words.isNullOrBlank()) return
    val empty = tappedDraft() ?: return
    if (empty.accountRef != row.account || empty.recoveryDraft != null) return
    retainedMediaUploads.get(row.key)?.dictatedCaption = MountedDictatedCaption(empty, words)
}

/** One failed row may return its words once. Durable Retry retires only that exact restoration. */
internal class MountedDictatedCaption(
    private val empty: DraftSendClearToken,
    private val words: String,
) {
    private var attempted = false

    /** The caller has already ruled out cancellation and pending or uncertain MDK ownership. */
    fun restoreOnce(
        controller: ConversationController,
        key: String,
    ) {
        if (attempted) return
        attempted = true
        val state = controller.appState
        val retained = controller.retainedMediaUploads
        val callbacks = controller.durableAcceptanceCallbacks
        val original = callbacks[key] ?: return
        state.mutationsScope.launch {
            state.appLock.admissionRevision.first { !state.appLock.screenVisible && !state.appLock.evaluationPending }
            if (callbacks[key] !== original || retained.get(key)?.dictatedCaption !== this@MountedDictatedCaption) return@launch
            if (!controller.mediaUploadSessionStillCurrent(empty.accountRef)) return@launch
            val value = TextFieldValue(words, TextRange(words.length))
            val restored = state.composerDraftExpansionBridge.restoreCaption(empty, value) ?: return@launch
            callbacks[key] = {
                original()
                state.clearDraftAfterSuccessfulSend(restored, textOnly = true)
            }
        }
    }
}

/** Drop stale references and progress, keeping the exact outgoing file and caption available for Retry. */
internal fun RetainedMediaUpload.prepareForRetry(
    controller: ConversationController,
    key: String,
    failure: Throwable,
) {
    forgetUploadAfter(failure)
    clearTransferProgress()
    dictatedCaption?.restoreOnce(controller, key)
}
