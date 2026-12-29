package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPreviewRefusedException
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException

/** Why the HTML reader shows no page. [retryable] is true only when loading the file again can succeed. */
internal enum class HtmlReaderError(
    @param:StringRes val message: Int,
    val retryable: Boolean,
) {
    DownloadFailed(R.string.text_attachment_download_failed, retryable = true),
    Unavailable(R.string.document_html_unavailable, retryable = false),
}

/** Maps a load [failure], or null for undecodable bytes. Size, file type and encoding never change on a retry. */
internal fun htmlReaderError(failure: Throwable?): HtmlReaderError =
    when (failure) {
        null, is AttachmentTooLargeToPresentException, is AttachmentPreviewRefusedException ->
            HtmlReaderError.Unavailable
        else -> HtmlReaderError.DownloadFailed
    }
