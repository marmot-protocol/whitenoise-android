package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSaveOutcome

internal data class MediaSavePresentation(
    @StringRes val titleRes: Int,
    val detail: AppText? = null,
)

internal fun MessageAttachmentSaveSummary.confirmationPresentation(context: Context): MediaSavePresentation =
    MediaSavePresentation(
        titleRes = R.string.shared_media_saved,
        detail =
            if (savedCount < totalCount) {
                AppText.Plain(
                    context.getString(R.string.conversation_search_match_count, savedCount, totalCount),
                )
            } else {
                null
            },
    )

internal fun WhiteNoiseAppState.presentAttachmentSaveOutcome(
    context: Context,
    summary: MessageAttachmentSaveSummary,
    conversation: ConversationNoticeDestination? = null,
) {
    when (summary.outcome) {
        MessageAttachmentSaveOutcome.Complete,
        MessageAttachmentSaveOutcome.Partial,
        -> {
            val presentation = summary.confirmationPresentation(context)
            presentSaveTransient(presentation.titleRes, conversation, presentation.detail)
        }
        MessageAttachmentSaveOutcome.Failed ->
            when (val failure = summary.firstFailure) {
                is DocumentDestinationCancelledException ->
                    presentSaveTransient(R.string.document_save_cancelled, conversation)
                is DocumentFolderUnavailableException ->
                    presentSaveTransient(R.string.document_save_folder_unavailable, conversation)
                else ->
                    presentFailure(
                        titleRes = R.string.shared_media_save_failed,
                        operationCode = "MESSAGE_ATTACHMENT_SAVE",
                        throwable = failure ?: IllegalStateException("Attachment save failed"),
                    )
            }
    }
}

/**
 * Shows a save's result in [conversation] while that chat is open. A save can finish after the user left the chat or
 * switched accounts, and no screen draws that chat's notices then, so the result shows on the current screen instead.
 */
private fun WhiteNoiseAppState.presentSaveTransient(
    @StringRes titleRes: Int,
    conversation: ConversationNoticeDestination?,
    detail: AppText? = null,
) {
    if (conversation == null || !isOpen(conversation)) {
        presentTransient(titleRes, detail)
    } else {
        presentConversationTransient(
            accountRef = conversation.accountRef,
            groupIdHex = conversation.groupIdHex,
            titleRes = titleRes,
            detail = detail,
        )
    }
}

/** Whether [conversation] is the active account's open chat. A switch changes the account before the chat closes. */
private fun WhiteNoiseAppState.isOpen(conversation: ConversationNoticeDestination): Boolean =
    conversation.accountRef == activeAccountRef &&
        conversation.accountRef == activeConversationAccountRef &&
        conversation.groupIdHex.equals(activeConversationGroupIdHex, ignoreCase = true)

/** Presents a single MediaStore save without exposing exception text or attachment names. */
internal fun WhiteNoiseAppState.presentMediaSaveOutcome(
    outcome: Result<Unit>,
    @StringRes successTitleRes: Int,
    @StringRes failureTitleRes: Int,
    operationCode: String,
    conversation: ConversationNoticeDestination? = null,
) {
    outcome.fold(
        onSuccess = { presentSaveTransient(successTitleRes, conversation) },
        onFailure = { failure ->
            when (failure) {
                is DocumentDestinationCancelledException ->
                    presentSaveTransient(R.string.document_save_cancelled, conversation)
                is DocumentFolderUnavailableException ->
                    presentSaveTransient(R.string.document_save_folder_unavailable, conversation)
                else ->
                    presentFailure(
                        titleRes = failureTitleRes,
                        operationCode = operationCode,
                        throwable = failure,
                    )
            }
        },
    )
}

/** Local viewer equivalent for screens that own their SnackbarHostState. */
internal fun mediaSaveSnackbarVisuals(
    context: Context,
    outcome: Result<Unit>,
    @StringRes successTitleRes: Int,
    @StringRes failureTitleRes: Int,
    operationCode: String,
): ToastSnackbarVisuals =
    outcome.fold(
        onSuccess = { ToastSnackbarVisuals(context.getString(successTitleRes)) },
        onFailure = { failure ->
            val presentation =
                privacySafeErrorPresentation(
                    operationCode = operationCode,
                    throwable = failure,
                )
            ToastSnackbarVisuals(
                message = context.getString(failureTitleRes),
                copyable = true,
                copyText = presentation.report,
            )
        },
    )
