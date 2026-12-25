package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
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

/**
 * Shows the result of saving a message's attachments on whatever screen is in front. The user may have left the chat
 * by then, or opened a profile over it, so the result belongs to the app rather than to the chat.
 */
internal fun WhiteNoiseAppState.presentAttachmentSaveOutcome(
    context: Context,
    summary: MessageAttachmentSaveSummary,
) {
    when (summary.outcome) {
        MessageAttachmentSaveOutcome.Complete,
        MessageAttachmentSaveOutcome.Partial,
        -> {
            val presentation = summary.confirmationPresentation(context)
            presentTransient(presentation.titleRes, presentation.detail)
        }
        MessageAttachmentSaveOutcome.Failed ->
            when (val failure = summary.firstFailure) {
                is DocumentDestinationCancelledException ->
                    presentTransient(R.string.document_save_cancelled)
                is DocumentFolderUnavailableException ->
                    presentTransient(R.string.document_save_folder_unavailable)
                else ->
                    presentFailure(
                        titleRes = R.string.shared_media_save_failed,
                        operationCode = "MESSAGE_ATTACHMENT_SAVE",
                        throwable = failure ?: IllegalStateException("Attachment save failed"),
                    )
            }
    }
}

/** Presents a single MediaStore save without exposing exception text or attachment names. */
internal fun WhiteNoiseAppState.presentMediaSaveOutcome(
    outcome: Result<Unit>,
    @StringRes successTitleRes: Int,
    @StringRes failureTitleRes: Int,
    operationCode: String,
) {
    outcome.fold(
        onSuccess = { presentTransient(successTitleRes) },
        onFailure = { failure ->
            when (failure) {
                is DocumentDestinationCancelledException ->
                    presentTransient(R.string.document_save_cancelled)
                is DocumentFolderUnavailableException ->
                    presentTransient(R.string.document_save_folder_unavailable)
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
