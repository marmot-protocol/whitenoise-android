package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure

internal enum class DocumentReadFailure {
    TOO_LARGE,
    UNREADABLE,
    EMPTY,
    UNPROCESSABLE_IMAGE,
    STORAGE,

    /** A video file whose private metadata could not be removed. It is refused, never sent as-is (#3376). */
    VIDEO_METADATA,

    /** A PDF whose metadata stays, which nobody chose to send as it is (#3377). */
    PDF_METADATA,
}

internal val DocumentReadFailure.messageResource: Int
    get() =
        when (this) {
            DocumentReadFailure.TOO_LARGE -> R.string.media_file_too_large
            DocumentReadFailure.UNREADABLE -> R.string.media_file_unreadable
            DocumentReadFailure.EMPTY -> R.string.media_file_empty
            DocumentReadFailure.UNPROCESSABLE_IMAGE -> R.string.toast_couldnt_decode_image
            DocumentReadFailure.STORAGE -> R.string.share_import_storage
            DocumentReadFailure.VIDEO_METADATA -> R.string.media_file_video_metadata_not_removable
            DocumentReadFailure.PDF_METADATA -> R.string.media_file_pdf_metadata_kept
        }

/** Maps a refused file-backed pick to the document toast; no budget at all reads as too large. */
internal fun FileBackedPickFailure?.toDocumentReadFailure(): DocumentReadFailure =
    when (this) {
        FileBackedPickFailure.EMPTY -> DocumentReadFailure.EMPTY
        FileBackedPickFailure.UNREADABLE -> DocumentReadFailure.UNREADABLE
        FileBackedPickFailure.STORAGE -> DocumentReadFailure.STORAGE
        FileBackedPickFailure.TOO_LARGE, null -> DocumentReadFailure.TOO_LARGE
    }
