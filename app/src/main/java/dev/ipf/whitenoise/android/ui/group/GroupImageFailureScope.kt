package dev.ipf.whitenoise.android.ui.group

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageUploadPreparationException
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.StalenessGuard
import dev.ipf.whitenoise.android.state.ToastMessage

/**
 * Owns one group-image failure across retries without retiring another screen's newer notice.
 * The main thread owns notice changes; attempt ownership can also be checked at native IO entry.
 */
internal class GroupImageFailureScope(
    private val currentNotice: () -> ToastMessage?,
    private val retireNotice: (ToastMessage) -> Unit,
) {
    private val attempts = StalenessGuard()

    @Volatile
    private var active = true
    private var failureNotice: ToastMessage? = null

    /** Start a replacement attempt and retire only this scope's previous failure. */
    fun begin(): Long {
        val attempt = attempts.advance()
        clear()
        return attempt
    }

    /** Ignore completions from a replaced attempt or a screen that was left. */
    fun isCurrent(attempt: Long): Boolean = active && attempts.isCurrent(attempt)

    /** Capture the synchronous failure presentation emitted by the current attempt. */
    fun captureFailure(attempt: Long) {
        if (isCurrent(attempt)) failureNotice = currentNotice()
    }

    /** Clear the owned notice after removal, a successful retry, or a new image choice. */
    fun clear() {
        failureNotice?.let(retireNotice)
        failureNotice = null
    }

    /** Leaving the image flow invalidates in-flight completions and its visible failure. */
    fun dispose() {
        active = false
        attempts.advance()
        clear()
    }
}

/** Show fixed copy for classified failures without exposing native error details. */
internal fun groupImageFailureDetail(error: Throwable): AppText =
    if (
        generateSequence(error) { it.cause }
            .take(MAX_IMAGE_FAILURE_CAUSES)
            .any { it is ImageUploadPreparationException.UnsupportedSvg }
    ) {
        AppText.Resource(R.string.group_svg_rejected_detail)
    } else if (error is GroupAvatarUploadFailure && error.destinationRefused) {
        AppText.Resource(R.string.group_image_destination_refused_detail)
    } else {
        AppText.Resource(R.string.error_try_again)
    }

private const val MAX_IMAGE_FAILURE_CAUSES = 16
