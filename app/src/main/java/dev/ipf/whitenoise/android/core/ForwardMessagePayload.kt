package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi

/** Source attachment identity used only to materialize fresh destination media. */
@Immutable
internal data class ForwardAttachmentSource(
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
)

/** Complete user-authored content for one committed message, in source timeline order. */
@Immutable
internal sealed interface ForwardMessagePayload {
    val sourceGroupIdHex: String
    val sourceMessageIdHex: String

    @Immutable
    data class Text(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val text: String,
    ) : ForwardMessagePayload

    @Immutable
    data class Media(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val caption: String?,
        val attachments: List<ForwardAttachmentSource>,
        val expiresAtSeconds: ULong? = null,
    ) : ForwardMessagePayload
}

internal enum class ForwardBlockedReason {
    Unsupported,
    PendingAttachment,
    FailedAttachment,
    MalformedAttachment,
    ExpiredAttachment,
    UnavailableAttachment,
    RestrictedAttachment,

    /** The text or caption is longer than other clients show in full. */
    TooLong,
}

internal sealed interface ForwardEligibility {
    data class Eligible(
        val payload: ForwardMessagePayload,
    ) : ForwardEligibility

    data class Blocked(
        val reason: ForwardBlockedReason,
    ) : ForwardEligibility
}

/** A host-era attachment whose source has no remote locator can only be forwarded from local bytes. */
internal fun forwardMediaNeedsLocalBytes(reference: MediaAttachmentReferenceFfi): Boolean {
    val hasSourceEpoch = reference.sourceEpoch != 0uL
    return hasSourceEpoch && reference.locators.isEmpty()
}
