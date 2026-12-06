package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.ui.common.formatFileSize
import java.math.RoundingMode
import java.util.Locale

/** A transfer's byte count in the shared size format, rounded down so progress never reads as further along. */
internal fun formatAttachmentProgressSize(
    bytes: ULong,
    locale: Locale,
): String = formatFileSize(bytes, locale, RoundingMode.DOWN)
