package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi

/**
 * Source attachment identity used only to materialize fresh destination media.
 *
 * When [reference] is null, the slot's wire descriptor was rejected (for example a legacy locator-less `imeta` tag),
 * so forwarding may materialize bytes strictly from the owner's verified native retained slot without ever hitting
 * the network or weakening remote descriptor validation.
 */
@Immutable
internal data class ForwardAttachmentSource(
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi?,
    val nativeSourceMessageIdHex: String? = null,
) {
    /** True when forwarding must materialize bytes locally rather than fetching via remote locators. */
    val isLocalOnly: Boolean
        get() = reference == null || forwardMediaNeedsLocalBytes(reference)

    /** True when Android's host cache may satisfy local availability before checking MarmotKit retention. */
    val allowsHostCache: Boolean
        get() = reference != null
}

/** Complete user-authored content for one committed message, in source timeline order. */
@Immutable
internal sealed interface ForwardMessagePayload {
    val sourceGroupIdHex: String
    val sourceMessageIdHex: String

    /** The source's disappearing-message deadline in epoch seconds, or null when none was recorded. */
    val expiresAtSeconds: ULong?

    @Immutable
    data class Text(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val text: String,
        override val expiresAtSeconds: ULong? = null,
    ) : ForwardMessagePayload

    @Immutable
    data class Media(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val caption: String?,
        val attachments: List<ForwardAttachmentSource>,
        override val expiresAtSeconds: ULong? = null,
    ) : ForwardMessagePayload
}

/** True when this payload's source deadline has passed at [nowSeconds], so it must not be forwarded (#6383). */
internal fun ForwardMessagePayload.isSourceExpiredAt(nowSeconds: ULong): Boolean {
    val deadline = expiresAtSeconds ?: return false
    return deadline in 1uL..nowSeconds
}

/** The wall clock in whole epoch seconds, the unit forward deadlines use. */
internal fun forwardEpochSecondsNow(): ULong = (System.currentTimeMillis() / MILLIS_PER_SECOND).toULong()

/** The text forward of [message]'s [body], carrying the source's identity and disappearing deadline. */
internal fun forwardTextPayload(
    message: AppMessageRecordFfi,
    body: String,
): ForwardMessagePayload.Text =
    ForwardMessagePayload.Text(
        sourceGroupIdHex = message.groupIdHex,
        sourceMessageIdHex = message.messageIdHex,
        text = body,
        expiresAtSeconds = message.retentionExpiresAt,
    )

private const val MILLIS_PER_SECOND = 1_000L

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

/**
 * This eligibility with [deadlineSeconds] as an eligible text's source deadline when its record carried none, as a
 * pending send's does until MDK projects it (#6383). [deadlineSeconds] is read only when it is needed.
 */
internal fun ForwardEligibility.withTextDeadline(deadlineSeconds: () -> ULong?): ForwardEligibility {
    val text = (this as? ForwardEligibility.Eligible)?.payload as? ForwardMessagePayload.Text
    if (text == null || text.expiresAtSeconds != null) return this
    return deadlineSeconds()?.let { ForwardEligibility.Eligible(text.copy(expiresAtSeconds = it)) } ?: this
}

/** A host-era attachment whose source has no remote locator can only be forwarded from local bytes. */
internal fun forwardMediaNeedsLocalBytes(reference: MediaAttachmentReferenceFfi): Boolean {
    val hasSourceEpoch = reference.sourceEpoch != 0uL
    return hasSourceEpoch && reference.locators.isEmpty()
}

/**
 * Whether a rejected attachment slot may be probed as a local-only forwarding candidate backed strictly by
 * owner-scoped native retained bytes. Undecodable containers ([MediaAttachmentRejectionKindFfi.INVALID_STRUCTURE])
 * and duplicate-field tags ([MediaAttachmentRejectionKindFfi.DUPLICATE_FIELD]) are never admitted.
 */
internal fun isLocalRetainedForwardCandidate(rejection: MediaAttachmentRejectionFfi): Boolean =
    when (rejection.kind) {
        MediaAttachmentRejectionKindFfi.MISSING_FIELD,
        MediaAttachmentRejectionKindFfi.MALFORMED_FIELD,
        MediaAttachmentRejectionKindFfi.UNSUPPORTED_FORMAT,
        -> true
        MediaAttachmentRejectionKindFfi.INVALID_STRUCTURE,
        MediaAttachmentRejectionKindFfi.DUPLICATE_FIELD,
        -> false
    }
