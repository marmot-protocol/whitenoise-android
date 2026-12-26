package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.TimelineInvalidationPresentation
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.core.isSourceExpiredAt
import dev.ipf.whitenoise.android.core.timelineInvalidationPresentation
import kotlinx.coroutines.delay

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
 * True when the row [messageIdHex] is gone for a text forward right now: removed, deleted, or invalidated other than by
 * a failed send. It reads the controller's indexed record, which a held timeline publication may not show yet. An id
 * the index does not hold, such as a pending send's temporary id, is not gone, so pending text stays forwardable
 * (#2794).
 */
internal fun ConversationController.isLoadedTextSourceGone(messageIdHex: String): Boolean =
    messageIdHex in deletedMessageIds ||
        messageIdHex in pendingTimelineRemovedMessageIds ||
        isTextForwardSourceGone(timelineRecords[messageIdHex])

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
    val removed = isLoadedTextSourceGone(id) || isRetainedRowGone(id)
    if (hidden || removed) return ForwardMediaSourceState.Invalid
    if (account != null && hiddenIds == null) return ForwardMediaSourceState.Pending
    if (!hasPublishedAuthoritativeTimeline || initialTimelineSeedActive) return ForwardMediaSourceState.Pending
    val liveItem = loadedTextForwardSource(payload) ?: return ForwardMediaSourceState.Pending
    return textForwardSourceState(liveItem, nowSeconds)
}

/**
 * True when live state already shows a captured text's source gone: past its deadline, hidden, deleted, or
 * invalidated other than by a failed send. A source live state cannot see, such as one outside the loaded window, reads
 * as false, since only MDK can settle it. An unreadable hide list hides nothing here, and MDK's lookup then fails
 * closed.
 */
internal fun ConversationController.isCapturedTextSourceGoneLive(
    payload: ForwardMessagePayload.Text,
    nowSeconds: ULong = forwardEpochSecondsNow(),
): Boolean {
    val id = payload.sourceMessageIdHex
    val hiddenIds = boundAccountRef?.let { appState.hiddenMessageIdsInGroupOrNull(it, group.groupIdHex) }
    val hidden = hiddenIds != null && !isTimelineMessageVisible(id, hiddenIds)
    return payload.isSourceExpiredAt(nowSeconds) || hidden || isLoadedTextSourceGone(id) || isRetainedRowGone(id)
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
 * Confirm's check of one captured text's source (#6383), the same for the restored and the batch picker. Live state
 * can only reject it. Otherwise MDK is asked even when the row is loaded, since a loaded row can be an older copy from
 * a page that counted after MDK dropped the source: a source MDK no longer holds, or holds deleted or invalidated other
 * than by a failed send, is gone. An edited source still holds, and the forward keeps the text it captured (#2794). A
 * pending send's temporary id is not in MDK yet: live state alone judges it when [pendingSendAllowed], and otherwise,
 * as for a restored request saved under one, which never resolves to the sent message, it is gone. A failed lookup or
 * an owner change is [ForwardOffWindowSourceOutcome.Indeterminate]. The check returns the deadline of the row it read.
 */
@Suppress("ReturnCount") // Live rejection and the pending-send case settle before the MDK lookup without nesting.
internal suspend fun ConversationController.checkCapturedTextSource(
    payload: ForwardMessagePayload.Text,
    pendingSendAllowed: Boolean,
): TextSourceCheck {
    if (isCapturedTextSourceGoneLive(payload)) return TextSourceCheck(ForwardOffWindowSourceOutcome.Invalid)
    if (isOptimisticMessageId(payload.sourceMessageIdHex)) {
        val outcome = if (pendingSendAllowed) ForwardOffWindowSourceOutcome.Valid else ForwardOffWindowSourceOutcome.Invalid
        return TextSourceCheck(outcome)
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

/**
 * Checks every captured text in [payloads] with [checkCapturedTextSource] and passes each round to [onRound]. Failed
 * lookups are retried with the media path's bounded backoff and then every [freshnessMs], for as long as the caller's
 * job runs. Returns the round in which every source held or one was gone, the unsettled round when [freshnessMs]
 * allows no further try, or null once [account] or runtime [generation] stops being current.
 */
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun ConversationController.awaitCapturedTextSources(
    payloads: List<ForwardMessagePayload.Text>,
    account: String,
    generation: Int,
    pendingSendAllowed: Boolean,
    freshnessMs: Long,
    onRound: (Map<String, TextSourceCheck>) -> Unit = {},
): Map<String, TextSourceCheck>? {
    var attempt = 0
    while (true) {
        val checks = payloads.associate { it.sourceMessageIdHex to checkCapturedTextSource(it, pendingSendAllowed) }
        if (appState.activeAccountRef != account || appState.runtimeGeneration != generation) return null
        onRound(checks)
        val outcomes = checks.values.map(TextSourceCheck::outcome)
        val unsettled =
            ForwardOffWindowSourceOutcome.Indeterminate in outcomes &&
                ForwardOffWindowSourceOutcome.Invalid !in outcomes
        val wait =
            if (attempt < FORWARD_INDETERMINATE_RETRY_LIMIT) {
                FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1)
            } else {
                freshnessMs
            }
        if (!unsettled || wait <= 0L) return checks
        attempt += 1
        delay(wait)
    }
}
