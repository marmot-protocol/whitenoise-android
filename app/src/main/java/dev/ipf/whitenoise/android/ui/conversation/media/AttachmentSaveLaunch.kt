package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** One attachment of one account's conversation, which names a running save whatever screen started it. */
private data class AttachmentSaveKey(
    val accountRef: String?,
    val groupIdHex: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
)

/** The saves started by [launchAttachmentSave] that have not reported yet; screens observe it as snapshot state. */
private object RunningAttachmentSaves {
    var keys by mutableStateOf<Set<AttachmentSaveKey>>(emptySet())
}

/** Identifies an attachment of this controller's conversation among the running saves. */
private fun ConversationController.attachmentSaveKey(
    messageIdHex: String,
    attachmentIndex: Int,
) = AttachmentSaveKey(conversationAccountRef, group.groupIdHex, messageIdHex, attachmentIndex)

/** Whether a [launchAttachmentSave] of this attachment is still running, including one from a closed screen. */
internal fun ConversationController.isSavingAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean = attachmentSaveKey(messageIdHex, attachmentIndex) in RunningAttachmentSaves.keys

/**
 * Starts one explicit Save in the app's scope, so it finishes after the row or viewer that started it is gone. A tap
 * for an attachment that is still being saved is ignored. Call it from the main thread.
 *
 * [save] receives the publication check. It cancels the save once the account is retired, as
 * [attachmentExportOwnerCheck] describes, and fails it once the message is deleted or expires. [report] gets the one
 * result to show. A save stopped by retiring its account reports nothing.
 */
internal fun ConversationController.launchAttachmentSave(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    save: suspend (beforePublish: () -> Unit) -> Boolean,
    report: (Result<Unit>) -> Unit,
) {
    val key = attachmentSaveKey(messageIdHex, attachmentIndex)
    if (key in RunningAttachmentSaves.keys) return
    val requireOwner = attachmentExportOwnerCheck()
    val removalFence = captureAttachmentRemovalFence(messageIdHex, reference.ciphertextSha256)
    RunningAttachmentSaves.keys += key
    appState.launchMutation {
        try {
            val outcome =
                trackAttachmentSave(
                    account = conversationAccountRef,
                    attachments = setOf(savedAttachmentKey(messageIdHex, attachmentIndex)),
                ) {
                    val saveContext = currentCoroutineContext()
                    val beforePublish = {
                        saveContext.ensureActive()
                        requireOwner()
                        if (!removalFence.isCurrent()) throw IOException("attachment save aborted: message removed")
                    }
                    attachmentSaveOutcome(requireOwner) {
                        beforePublish()
                        save(beforePublish)
                    }
                }
            report(outcome)
        } finally {
            RunningAttachmentSaves.keys -= key
        }
    }
}

/**
 * Turns a finished [save] into its result. It runs inside [trackAttachmentSave], so a save that a sign-out cancelled
 * stays cancelled. Any other cancellation while the account is current came from the save's destination picker, because
 * the user dismissed it or its screen closed, so it is reported instead of ending silently.
 */
@Suppress("SuspendFunSwallowedCancellation") // Rethrows real cancellation; reports only the picker's.
private suspend fun attachmentSaveOutcome(
    requireOwner: () -> Unit,
    save: suspend () -> Boolean,
): Result<Unit> =
    try {
        runCatchingCancellable { check(save()) { "MediaStore save returned false" } }
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        requireOwner()
        Result.failure(cancelled)
    }
