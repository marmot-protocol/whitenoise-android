package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.isSentFromThisDevice

/**
 * Keeps an edit of an in-flight local send bound to its client token until the
 * original has an authoritative event id. This is bounded process-lifetime
 * state; MDK remains the owner of the original send and its durable outcome.
 */
internal class PendingMessageEditHandoff {
    private data class Entry(
        val originalClientToken: String,
        var confirmedId: String? = null,
        var ready: Boolean = false,
        var editing: Boolean = true,
        var queuedText: String? = null,
    )

    private val entries = mutableMapOf<String, Entry>()

    fun begin(
        clientToken: String,
        originalClientToken: String = clientToken,
    ) {
        entries.getOrPut(clientToken) { Entry(originalClientToken) }.editing = true
    }

    fun originalClientToken(clientToken: String): String? = entries[clientToken]?.originalClientToken

    fun confirmedTarget(clientToken: String): String? = entries[clientToken]?.confirmedId

    sealed interface Submission {
        data class Publish(
            val targetId: String,
        ) : Submission

        data object Deferred : Submission
    }

    data class ReadyEdit(
        val targetId: String,
        val text: String,
    )

    fun submit(
        scopedClientToken: String,
        targetId: String,
        text: String,
    ): Submission {
        val entry = entries[scopedClientToken] ?: return Submission.Publish(targetId)
        entry.editing = false
        val confirmedId = entry.confirmedId
        return if (entry.ready && confirmedId != null) {
            entries.remove(scopedClientToken)
            Submission.Publish(confirmedId)
        } else {
            entry.queuedText = text
            Submission.Deferred
        }
    }

    /** Returns one latest queued revision only when MDK has published the original. */
    fun confirm(
        clientToken: String,
        confirmedId: String,
        ready: Boolean,
    ): String? {
        val entry = entries[clientToken] ?: return null
        return if (confirmedId == entry.originalClientToken) {
            null
        } else {
            entry.confirmedId = confirmedId
            entry.ready = entry.ready || ready
            if (!entry.ready || entry.editing) {
                null
            } else {
                entries.remove(clientToken)
                entry.queuedText
            }
        }
    }

    fun cancel(clientToken: String): ReadyEdit? {
        val entry = entries[clientToken] ?: return null
        entry.editing = false
        val queuedText = entry.queuedText
        val confirmedId = entry.confirmedId
        return if (queuedText == null) {
            entries.remove(clientToken)
            null
        } else if (entry.ready && confirmedId != null) {
            entries.remove(clientToken)
            ReadyEdit(confirmedId, queuedText)
        } else {
            null
        }
    }

    fun abandon(clientToken: String) {
        entries.remove(clientToken)
    }

    fun removeAccount(accountRef: String) {
        entries.keys.removeAll { it.startsWith("$accountRef|") }
    }

    fun hasSession(clientToken: String): Boolean = clientToken in entries
}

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
) {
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
)

data class ReactionParticipant(
    val sender: String,
    val emoji: String,
    val reactedAt: ULong,
    val reactionMessageIdHex: String? = null,
)

/**
 * The delivery status a projected row shows. A row that is not [mine] was received. Of the account's own rows, only
 * this installation's send can still be waiting on delivery: a row from another of its devices or from imported
 * history is already delivered, whatever its source event says.
 */
internal fun projectedMessageStatus(
    mine: Boolean,
    actionRecord: AppMessageRecordFfi,
    record: TimelineMessageRecordFfi,
): MessageStatus =
    when {
        !mine -> MessageStatus.Received
        actionRecord.isSentFromThisDevice() && record.sourceMessageIdHex == null && !record.recipientConfirmed ->
            MessageStatus.Pending
        else -> MessageStatus.Sent
    }

/**
 * MDK assigns an app-event id before reporting [SendAcceptDispositionFfi.ACCEPTED_PENDING].
 * Use that id to settle retained media exactly; a content/timestamp heuristic cannot safely
 * distinguish multiple queued albums.
 */
internal fun acceptedPendingMediaOptimisticIdForProjection(
    projectedMessageIdHex: String,
    acceptedPendingMessageIdsByOptimisticId: Map<String, String>,
): String? =
    acceptedPendingMessageIdsByOptimisticId
        .entries
        .singleOrNull { (_, acceptedMessageIdHex) -> acceptedMessageIdHex == projectedMessageIdHex }
        ?.key

/**
 * Accepted-pending text keeps its local temporary id until its projection is
 * visible, while MDK already knows the canonical app-event id. Pairing on that
 * canonical id prevents identical queued text sends from stealing each other's
 * projections.
 */
internal fun acceptedPendingTextOptimisticIdForProjection(
    projectedMessageIdHex: String,
    acceptedPendingOptimisticIdsByMessageId: Map<String, String>,
): String? = acceptedPendingOptimisticIdsByMessageId[projectedMessageIdHex]

/**
 * Whether two timeline records would render the same bubble. Ephemeral observation and ordering
 * timestamps are ignored, while every user-visible projection participates.
 */
internal fun timelineRecordsRenderEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean = timelineRecordEnvelopeEqual(a, b) && timelineRecordContentEqual(a, b)

/** Compares identity and routing fields that can change a bubble's ownership or reconciliation. */
private fun timelineRecordEnvelopeEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.messageIdHex == b.messageIdHex &&
        a.sourceMessageIdHex == b.sourceMessageIdHex &&
        a.clientToken == b.clientToken &&
        a.recipientConfirmed == b.recipientConfirmed &&
        a.direction == b.direction &&
        a.groupIdHex == b.groupIdHex &&
        a.sender == b.sender &&
        a.kind == b.kind

/**
 * Compares the projected content and state that determine the bubble's visible presentation.
 * `importedFrom` and `historyImportProvenance` are left out because no bubble shows them yet;
 * add them here when one does.
 */
private fun timelineRecordContentEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.plaintext == b.plaintext &&
        markdownDocumentsRenderEqual(a.contentTokens, b.contentTokens) &&
        a.tags == b.tags &&
        a.replyToMessageIdHex == b.replyToMessageIdHex &&
        a.replyPreview == b.replyPreview &&
        a.mediaJson == b.mediaJson &&
        a.media == b.media &&
        a.poll == b.poll &&
        a.deleted == b.deleted &&
        a.deletedByMessageIdHex == b.deletedByMessageIdHex &&
        a.invalidationStatus == b.invalidationStatus &&
        a.retentionSeconds == b.retentionSeconds &&
        a.retentionExpiresAt == b.retentionExpiresAt &&
        a.reactions == b.reactions

/** Compares parsed Markdown while preserving byte-array content semantics for blank-line metadata. */
private fun markdownDocumentsRenderEqual(
    a: MarkdownDocumentFfi,
    b: MarkdownDocumentFfi,
): Boolean =
    a.truncated == b.truncated &&
        a.blocks == b.blocks &&
        a.blankLinesBefore.contentEquals(b.blankLinesBefore)
