package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.conversation.media.mediaSaveSnackbarVisuals
import dev.ipf.whitenoise.android.ui.conversation.media.presentMediaSaveOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.saveImageToGallery
import dev.ipf.whitenoise.android.ui.conversation.media.trackAttachmentSave
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val AVATAR_VIEWER_SAVE = "AVATAR_VIEWER_SAVE"

/**
 * Saves the picture shown in [AvatarFullScreenViewer] in the app's scope, so it finishes after the viewer closes.
 * Retiring the account that was active at the tap stops it and reports nothing. [readBytes] rechecks a retained
 * picture's owner and returns null once it is no longer available.
 *
 * [showInViewer] shows the result in the open viewer and returns false once the viewer has closed, when the app shows
 * the same result instead.
 */
internal fun WhiteNoiseAppState.saveViewedPicture(
    context: Context,
    fileName: String,
    readBytes: suspend () -> ByteArray?,
    showInViewer: (ToastSnackbarVisuals) -> Boolean,
) {
    val account = activeAccountRef
    launchMutation {
        val outcome =
            trackAttachmentSave(account) {
                val saveContext = currentCoroutineContext()
                runCatchingCancellable {
                    val bytes = checkNotNull(readBytes()) { "Stored avatar is no longer available" }
                    val saved =
                        withContext(Dispatchers.IO) {
                            saveImageToGallery(context, bytes, fileName, avatarViewerMimeType(bytes, fileName)) {
                                saveContext.ensureActive()
                            }
                        }
                    check(saved) { "MediaStore save returned false" }
                }
            }
        val visuals =
            mediaSaveSnackbarVisuals(
                context = context,
                outcome = outcome,
                successTitleRes = R.string.media_saved,
                failureTitleRes = R.string.media_save_failed,
                operationCode = AVATAR_VIEWER_SAVE,
            )
        if (!showInViewer(visuals)) {
            presentMediaSaveOutcome(
                outcome = outcome,
                successTitleRes = R.string.media_saved,
                failureTitleRes = R.string.media_save_failed,
                operationCode = AVATAR_VIEWER_SAVE,
            )
        }
    }
}
