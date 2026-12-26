package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.core.isSourceExpiredAt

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
    val liveItem = timeline.firstOrNull { it.record.messageIdHex == id } ?: return ForwardMediaSourceState.Pending
    return textForwardSourceState(liveItem, nowSeconds)
}

/** Judges one loaded or looked-up text source row: a gone row is invalid, and a display-only seed is still pending. */
internal fun textForwardSourceState(
    item: TimelineMessage,
    nowSeconds: ULong,
): ForwardMediaSourceState {
    val projected = item.projected
    val expired = item.record.retentionExpiresAt?.let { it > 0uL && it <= nowSeconds } == true
    val gone = projected?.deleted == true || projected?.invalidationStatus != null || expired
    return when {
        item.isInitialSeed -> ForwardMediaSourceState.Pending
        gone -> ForwardMediaSourceState.Invalid
        else -> ForwardMediaSourceState.Valid
    }
}

/**
 * Validates one text source like [validateLiveTextForwardPayload], then asks MDK about a source outside the loaded
 * window. This also settles entries saved before text forwards carried their deadline. A transient lookup failure
 * or an owner change is [ForwardOffWindowSourceOutcome.Indeterminate], so the caller retries rather than discards.
 */
@Suppress("ReturnCount") // Live verdicts settle before the MDK lookup without nesting.
internal suspend fun ConversationController.validateOffWindowTextForwardPayload(
    payload: ForwardMessagePayload.Text,
    nowSeconds: ULong = forwardEpochSecondsNow(),
): ForwardOffWindowSourceOutcome {
    when (validateLiveTextForwardPayload(payload, nowSeconds)) {
        ForwardMediaSourceState.Valid -> return ForwardOffWindowSourceOutcome.Valid
        ForwardMediaSourceState.Invalid -> return ForwardOffWindowSourceOutcome.Invalid
        ForwardMediaSourceState.Pending -> Unit
    }
    return when (val lookup = lookupOffWindowForwardSource(payload.sourceMessageIdHex)) {
        null, TimelineRecordLookupResult.TransientError -> ForwardOffWindowSourceOutcome.Indeterminate
        TimelineRecordLookupResult.Missing -> ForwardOffWindowSourceOutcome.Invalid
        is TimelineRecordLookupResult.Found ->
            when (textForwardSourceState(timelineMessageFromProjection(lookup.record), nowSeconds)) {
                ForwardMediaSourceState.Valid -> ForwardOffWindowSourceOutcome.Valid
                ForwardMediaSourceState.Invalid -> ForwardOffWindowSourceOutcome.Invalid
                ForwardMediaSourceState.Pending -> ForwardOffWindowSourceOutcome.Indeterminate
            }
    }
}
