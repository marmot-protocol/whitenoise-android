package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Only the first non-reply row carries the mounted dictation's caption. */
internal fun ConversationController.keepDictatedCaption(
    row: ConversationController.QueuedAttachmentSend?,
    caption: MountedDictatedCaption?,
) {
    if (row == null || caption == null) return
    if (row.account == caption.account && group.groupIdHex == caption.group) {
        retainedMediaUploads.get(row.key)?.dictatedCaption = caption
    }
}

/** One failed row may return its words once. Durable Retry retires only that exact restoration. */
internal class MountedDictatedCaption(
    val account: String,
    val group: String,
    reservedRevision: Long,
    private val words: String,
) {
    private val reservation = MessageDraftGeneration(reservedRevision)
    private var recoveryAttempt = 0L

    /** The draft journal matches this text while the outgoing row retains its own translation. */
    var restoredWords: String? = null
        private set

    /** A status read for an earlier failure cannot restore text during a new admission. */
    fun beginRetry() {
        recoveryAttempt++
    }

    /** An account switch leaves the original retained row alive. Removal, discard and acceptance invalidate it. */
    fun restoreOnce(
        controller: ConversationController,
        key: String,
        token: String,
        retained: RetainedMediaUpload,
    ): Job? {
        if (restoredWords != null) return null
        val state = controller.appState
        val callbacks = controller.durableAcceptanceCallbacks
        val original = callbacks[key] ?: return null
        val attempt = ++recoveryAttempt
        return state.mutationsScope.launch {
            if (!canRestore(state, retained, token)) return@launch
            val lock = state.appLock
            lock.admissionRevision.first {
                if (state.appInForeground) lock.foregroundWorkAllowed else lock.notificationActionsAllowed
            }
            val row = state.retainedMediaUploads(account, group).get(key) ?: return@launch
            if (attempt != recoveryAttempt || row !== retained) return@launch
            if (callbacks[key] !== original || row.dictatedCaption !== this@MountedDictatedCaption) return@launch
            if (state.accounts.none { it.label == account && !it.signedOut }) return@launch
            if (controller.optimisticSendIsMdkOwnedOrUnknown(key)) return@launch
            val restored = restoreDraft(state) ?: return@launch
            controller.bindRestoredCaption(key, row, restored)
        }
    }

    /** A missing answer never proves the native send failed. */
    private suspend fun canRestore(
        state: WhiteNoiseAppState,
        retained: RetainedMediaUpload,
        token: String,
    ): Boolean = !retained.admissionDispatched || state.isLocalSendKnownUnsent(account, group, token)

    /** Recapture after an attachment-only change, but never cross a newer text edit or clear. */
    internal fun restoreDraft(
        state: WhiteNoiseAppState,
        captured: DraftSendClearToken? = state.captureDraftForSend(account, group),
    ): DraftSendClearToken? {
        val drafts = state.messageDraftRepository.coordinated
        val value = TextFieldValue(words, TextRange(words.length))
        var empty = captured?.takeIf { it.accountRef == account && it.groupIdHex == group }
        while (empty != null && empty.recoveryDraft == null && drafts.isTextCurrent(account, group, reservation)) {
            val written =
                state.composerDraftExpansionBridge
                    .writeDraftIfCurrent(account, group, empty.generation.value, value, refreshEditor = true)
            if (written != null) {
                restoredWords = words
                val snapshot = ComposerDraftSnapshot(value, focusOnRestore = false)
                return empty.copy(generation = MessageDraftGeneration(written), recoveryDraft = snapshot)
            }
            empty = state.captureDraftForSend(account, group)
        }
        return null
    }
}

/** Give the live Retry callback and the restart journal the very same text generation. */
internal fun ConversationController.bindRestoredCaption(
    key: String,
    row: RetainedMediaUpload,
    restored: DraftSendClearToken,
) {
    val original = durableAcceptanceCallbacks[key] ?: return
    row.draftSendClearToken = restored
    val state = appState
    durableAcceptanceCallbacks[key] = {
        original()
        state.clearDraftAfterSuccessfulSend(restored, textOnly = true)
    }
}

/** Drop stale references and progress, keeping the exact outgoing file and caption available for Retry. */
internal fun RetainedMediaUpload.prepareForRetry(
    controller: ConversationController,
    key: String,
    failure: Throwable,
    token: String = key,
): Job? {
    forgetUploadAfter(failure)
    clearTransferProgress()
    return dictatedCaption?.restoreOnce(controller, key, token, this)
}
