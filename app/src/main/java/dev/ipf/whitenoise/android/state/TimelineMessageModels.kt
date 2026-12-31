package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

enum class MessageStatus {
    Received,
    Pending,
    Sent,
    Failed,
}

enum class OutgoingMessageIndicator {
    Sending,
    Sent,
    Failed,
}

/**
 * Chat-list delivery tick for the row's projected last message. The engine
 * scopes the state itself: NOT_APPLICABLE covers incoming messages, so no
 * sender comparison is needed here.
 */
fun ChatListMessageDeliveryStateFfi.outgoingIndicator(): OutgoingMessageIndicator? =
    when (this) {
        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE -> null
        ChatListMessageDeliveryStateFfi.PENDING -> OutgoingMessageIndicator.Sending
        ChatListMessageDeliveryStateFfi.DELIVERED -> OutgoingMessageIndicator.Sent
        ChatListMessageDeliveryStateFfi.FAILED -> OutgoingMessageIndicator.Failed
    }

/** The delivery glyph an own bubble in this status shows. */
fun MessageStatus.outgoingIndicator(): OutgoingMessageIndicator? =
    when (this) {
        MessageStatus.Pending -> OutgoingMessageIndicator.Sending
        MessageStatus.Received,
        MessageStatus.Sent,
        -> OutgoingMessageIndicator.Sent
        MessageStatus.Failed -> OutgoingMessageIndicator.Failed
    }

// Immutable so MessageBubble's `item` param is stable and bubbles can skip
// recomposition; the UniFFI record types are all-val data classes but carry
// no Compose stability information on their own. See #110.
@Immutable
data class TimelineMessage(
    val id: String,
    val record: AppMessageRecordFfi,
    val status: MessageStatus,
    val projected: TimelineMessageRecordFfi? = null,
    val timelineOrder: ULong = 0uL,
    /** Position supplied by MDK's authoritative bounded timeline window. */
    val authoritativeOrder: ULong? = null,
    /**
     * Immutable retention snapshot captured when this local send was accepted.
     * It keeps the waiting timer accurate and supplies the bounded local expiry
     * fallback only until MarmotKit projects the authoritative source-epoch
     * duration and deadline.
     */
    val retentionAtSendSeconds: ULong? = null,
    /** Transient row identity retained across an exact local-send handoff; actions still use [record]. */
    val presentationId: String = id,
    /** True when [status] shows an in-flight edit of this already-sent message rather than its own send. */
    val statusFromEdit: Boolean = false,
    /**
     * True for the account's own message that another of its devices sent. MDK records it as received, but it is not
     * incoming chat: it is never unread, never an unread jump target, and expires like the account's own sends.
     */
    val fromOtherOwnDevice: Boolean = false,
    /** True only while this row is a display-only chat-list seed awaiting MDK's authoritative page. */
    val isInitialSeed: Boolean = false,
    /** Display-only photo frames seeded from the chat-list preview until the authoritative page arrives. */
    val seedVisualMedia: List<dev.ipf.marmotkit.MediaAttachmentReferenceFfi> = emptyList(),
    /** Local token on a confirmed media bridge while awaiting the native projection. */
    val bridgedClientToken: String? = null,
    /** This optimistic text send has custom emoji artwork or still needs to resolve its shortcodes. */
    internal val mayHaveEmojiArtwork: Boolean = false,
    /** The poll this local send draws until MDK's own row replaces it. It has no option ids to vote for yet. */
    internal val localPoll: PollProjectionFfi? = null,
    /** Survives eviction of failed upload bytes so collection Retry can check the original native token. */
    internal val mediaAdmissionDispatched: Boolean = false,
) {
    /** MDK's poll, or the local one while MDK has no row for this send. */
    internal val poll: PollProjectionFfi? get() = if (projected != null) projected.poll else localPoll

    /** A local send that is still unconfirmed, as opposed to a sent message whose edit is pending. */
    val isPendingSend: Boolean get() = status == MessageStatus.Pending && !statusFromEdit
}

/**
 * Local optimistic state for an in-flight edit of one's own message: the new
 * body to display immediately and whether the kind-1009 publish is still
 * [MessageStatus.Pending] or has [MessageStatus.Failed]. [preEditText] is the
 * body shown before the edit (the latest applied version, or the original
 * plaintext) so a failure can revert the bubble verbatim.
 */
@Immutable
data class OptimisticEdit(
    val text: String,
    val preEditText: String,
    val status: MessageStatus,
    val durableIntent: DurablePendingEditIntent? = null,
    val nativeEditMessageId: String? = null,
    val nativeRevisionRejected: Boolean = false,
    val attemptId: Long = 0L,
)

data class ReactionParticipant(
    val sender: String,
    val emoji: String,
    val reactedAt: ULong,
    val reactionMessageIdHex: String? = null,
)
