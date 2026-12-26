package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.TimelineInvalidationPresentation
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.core.isSourceExpiredAt
import dev.ipf.whitenoise.android.core.timelineInvalidationPresentation

/** One text source's verdict and the disappearing deadline its row carries, when a row was read. */
internal data class TextSourceCheck(
    val outcome: ForwardOffWindowSourceOutcome,
    val expiresAtSeconds: ULong? = null,
)

/**
 * True when [record] is gone for a text forward: deleted, or invalidated for any reason other than an unconfirmed
 * local publish. A failed send keeps its text, so it stays forwardable (#2794), and an unknown reason fails closed.
 */
internal fun isTextForwardSourceGone(record: TimelineMessageRecordFfi?): Boolean {
    val status = record?.invalidationStatus
    val invalidated =
        status != null &&
            timelineInvalidationPresentation(status) != TimelineInvalidationPresentation.UnconfirmedDelivery
    return record?.deleted == true || invalidated
}

/**
 * True when the loaded row [messageIdHex] is gone for a text forward right now: removed, deleted, or invalidated other
 * than by a failed send. An id this controller no longer holds, such as a pending send's temporary id once MDK
 * confirms the message, is not gone, so a pending text stays forwardable (#2794).
 */
internal fun ConversationController.isLoadedTextSourceGone(messageIdHex: String): Boolean =
    messageIdHex in deletedMessageIds ||
        messageIdHex in pendingTimelineRemovedMessageIds ||
        isTextForwardSourceGone(timeline.firstOrNull { it.record.messageIdHex == messageIdHex }?.projected)

/**
 * Validates one forwarded text's source against live controller state (#6383). A text forward keeps the body it
 * accepted when its source is later edited or fails to send (#2794), so only a source that is gone stops it: one that
 * is deleted, hidden, invalidated or past its disappearing deadline, or one saved under a temporary local id, which
 * never resolves to the sent message. A source outside the loaded window stays [ForwardMediaSourceState.Pending]
 * until [validateOffWindowTextForwardPayload] asks MDK.
 */
@Suppress("ReturnCount") // Early exits separate Invalid, Pending and loaded-row verdicts without nesting.
internal fun ConversationController.validateLiveTextForwardPayload(
    payload: ForwardMessagePayload.Text,
    nowSeconds: ULong = forwardEpochSecondsNow(),
): ForwardMediaSourceState {
    val id = payload.sourceMessageIdHex
    if (isOptimisticMessageId(id) || payload.isSourceExpiredAt(nowSeconds)) return ForwardMediaSourceState.Invalid
    val account = boundAccountRef
    val hiddenIds = account?.let { appState.hiddenMessageIdsInGroupOrNull(it, group.groupIdHex) }
    val hidden = hiddenIds != null && !isTimelineMessageVisible(id, hiddenIds)
    val removed = id in deletedMessageIds || id in pendingTimelineRemovedMessageIds || isRetainedRowGone(id)
    if (hidden || removed) return ForwardMediaSourceState.Invalid
    if (account != null && hiddenIds == null) return ForwardMediaSourceState.Pending
    if (!hasPublishedAuthoritativeTimeline || initialTimelineSeedActive) return ForwardMediaSourceState.Pending
    val liveItem = loadedTextForwardSource(payload) ?: return ForwardMediaSourceState.Pending
    return textForwardSourceState(liveItem, nowSeconds)
}

/** The loaded timeline row [payload] was forwarded from, or null when it is outside the loaded window. */
internal fun ConversationController.loadedTextForwardSource(payload: ForwardMessagePayload.Text): TimelineMessage? =
    timeline.firstOrNull { it.record.messageIdHex == payload.sourceMessageIdHex }

/** Judges one loaded or looked-up text source row: a gone row is invalid, and a display-only seed is still pending. */
internal fun textForwardSourceState(
    item: TimelineMessage,
    nowSeconds: ULong,
): ForwardMediaSourceState {
    val expired = item.record.retentionExpiresAt?.let { it in 1uL..nowSeconds } == true
    return when {
        item.isInitialSeed -> ForwardMediaSourceState.Pending
        isTextForwardSourceGone(item.projected) || expired -> ForwardMediaSourceState.Invalid
        else -> ForwardMediaSourceState.Valid
    }
}

/**
 * Validates one text source like [validateLiveTextForwardPayload], then asks MDK about a source outside the loaded
 * window. This also settles entries saved before text forwards carried their deadline, so the check returns the
 * deadline of the row it read. The clock is read again after the lookup. A transient lookup failure or an owner
 * change is [ForwardOffWindowSourceOutcome.Indeterminate], so the caller retries rather than discards.
 */
@Suppress("ReturnCount") // Live verdicts settle before the MDK lookup without nesting.
internal suspend fun ConversationController.validateOffWindowTextForwardPayload(
    payload: ForwardMessagePayload.Text,
): TextSourceCheck {
    when (validateLiveTextForwardPayload(payload)) {
        ForwardMediaSourceState.Valid ->
            return TextSourceCheck(
                ForwardOffWindowSourceOutcome.Valid,
                payload.expiresAtSeconds ?: loadedTextForwardSource(payload)?.record?.retentionExpiresAt,
            )
        ForwardMediaSourceState.Invalid -> return TextSourceCheck(ForwardOffWindowSourceOutcome.Invalid)
        ForwardMediaSourceState.Pending -> Unit
    }
    val lookup = lookupOffWindowForwardSource(payload.sourceMessageIdHex)
    val found = (lookup as? TimelineRecordLookupResult.Found)?.record
    val outcome =
        when {
            found != null ->
                when (textForwardSourceState(timelineMessageFromProjection(found), forwardEpochSecondsNow())) {
                    ForwardMediaSourceState.Valid -> ForwardOffWindowSourceOutcome.Valid
                    ForwardMediaSourceState.Invalid -> ForwardOffWindowSourceOutcome.Invalid
                    ForwardMediaSourceState.Pending -> ForwardOffWindowSourceOutcome.Indeterminate
                }
            lookup == TimelineRecordLookupResult.Missing -> ForwardOffWindowSourceOutcome.Invalid
            else -> ForwardOffWindowSourceOutcome.Indeterminate
        }
    return TextSourceCheck(outcome, found?.retentionExpiresAt)
}
