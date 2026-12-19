package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload

/** Authoritative off-window validation outcome for one restored media forward source. */
internal enum class ForwardOffWindowSourceOutcome {
    /** Source message exists in MDK, is unchanged, non-expired and forward-eligible aside from local bytes. */
    Valid,

    /** Source message is authoritatively absent, deleted, invalidated, edited, expired or otherwise mismatched. */
    Invalid,

    /** Lookup failed transiently or ownership changed before settling; retry rather than discarding. */
    Indeterminate,
}

/** Result of an indexed single-row lookup in MDK's group timeline. */
internal sealed interface TimelineRecordLookupResult {
    data class Found(
        val record: TimelineMessageRecordFfi,
    ) : TimelineRecordLookupResult

    data object Missing : TimelineRecordLookupResult

    data object TransientError : TimelineRecordLookupResult
}

/** Cursor step for [lookupTimelineMessageRecord]. */
private sealed interface ForwardLookupCursor {
    val messageIdHex: String

    data class Before(
        override val messageIdHex: String,
    ) : ForwardLookupCursor

    data class After(
        override val messageIdHex: String,
    ) : ForwardLookupCursor
}

/**
 * Validates one restored media payload against live controller state first, falling back to an owner-scoped
 * authoritative MDK lookup when the source row is outside the controller's bounded timeline window.
 */
@Suppress("ReturnCount") // Distinct local/owner/lookup branches fail closed without nesting.
internal suspend fun ConversationController.validateOffWindowMediaForwardPayload(
    payload: ForwardMessagePayload.Media,
    nowSeconds: ULong = (System.currentTimeMillis() / OFF_WINDOW_MILLIS_PER_SECOND).toULong(),
): ForwardOffWindowSourceOutcome {
    when (validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false, nowSeconds = nowSeconds)) {
        ForwardMediaSourceState.Valid -> return ForwardOffWindowSourceOutcome.Valid
        ForwardMediaSourceState.Invalid -> return ForwardOffWindowSourceOutcome.Invalid
        ForwardMediaSourceState.Pending -> Unit
    }
    val account = boundAccountRef ?: return ForwardOffWindowSourceOutcome.Indeterminate
    val generation = appState.runtimeGeneration
    val groupIdHex = group.groupIdHex
    if (appState.activeAccountRef != account) return ForwardOffWindowSourceOutcome.Indeterminate
    val lookup =
        runCatchingCancellable {
            appState.marmotIo { lookupTimelineMessageRecord(account, groupIdHex, payload.sourceMessageIdHex) }
        }.getOrElse { TimelineRecordLookupResult.TransientError }
    val stillOwned =
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            group.groupIdHex == groupIdHex
    if (!stillOwned) return ForwardOffWindowSourceOutcome.Indeterminate
    return evaluateOffWindowLookupResult(lookup, payload, nowSeconds)
}

/** Projects a completed off-window lookup result into a tri-state forward validation outcome. */
private fun ConversationController.evaluateOffWindowLookupResult(
    lookup: TimelineRecordLookupResult,
    payload: ForwardMessagePayload.Media,
    nowSeconds: ULong,
): ForwardOffWindowSourceOutcome =
    when (lookup) {
        TimelineRecordLookupResult.TransientError -> ForwardOffWindowSourceOutcome.Indeterminate
        TimelineRecordLookupResult.Missing -> ForwardOffWindowSourceOutcome.Invalid
        is TimelineRecordLookupResult.Found -> {
            val state =
                ForwardMediaSourceState.validateLoadedItem(
                    controller = this,
                    liveItem = timelineMessageFromProjection(lookup.record),
                    payload = payload,
                    liveEdit = editsByTarget[payload.sourceMessageIdHex],
                    nowSeconds = nowSeconds,
                )
            when (state) {
                ForwardMediaSourceState.Valid -> ForwardOffWindowSourceOutcome.Valid
                ForwardMediaSourceState.Invalid -> ForwardOffWindowSourceOutcome.Invalid
                ForwardMediaSourceState.Pending -> ForwardOffWindowSourceOutcome.Indeterminate
            }
        }
    }

/**
 * Steps to one exact group row through MDK's indexed timeline cursors (with a single-row chat fallback),
 * separating an authoritative absence from a transient FFI failure.
 */
@Suppress("SwallowedException", "TooGenericExceptionCaught")
internal fun MarmotInterface.lookupTimelineMessageRecord(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): TimelineRecordLookupResult {
    if (messageIdHex.isBlank()) return TimelineRecordLookupResult.Missing

    fun adjacent(cursor: ForwardLookupCursor?): TimelineMessageRecordFfi? {
        val query =
            TimelineMessageQueryFfi.page(
                groupIdHex = groupIdHex,
                search = null,
                before = 0uL.takeIf { cursor is ForwardLookupCursor.Before },
                beforeMessageId = (cursor as? ForwardLookupCursor.Before)?.messageIdHex,
                after = 0uL.takeIf { cursor is ForwardLookupCursor.After },
                afterMessageId = (cursor as? ForwardLookupCursor.After)?.messageIdHex,
                limit = 1u,
            )
        val rows = timelineMessages(account, query).messages
        return if (cursor is ForwardLookupCursor.After) rows.firstOrNull() else rows.lastOrNull()
    }

    return try {
        val previous = adjacent(ForwardLookupCursor.Before(messageIdHex))
        val candidate =
            if (previous != null) {
                adjacent(ForwardLookupCursor.After(previous.messageIdHex))
            } else {
                val next = adjacent(ForwardLookupCursor.After(messageIdHex))
                if (next != null) {
                    adjacent(ForwardLookupCursor.Before(next.messageIdHex))
                } else {
                    adjacent(null)
                }
            }
        val matched = candidate?.takeIf { it.messageIdHex.equals(messageIdHex, ignoreCase = true) }
        if (matched != null) TimelineRecordLookupResult.Found(matched) else TimelineRecordLookupResult.Missing
    } catch (_: Exception) {
        TimelineRecordLookupResult.TransientError
    }
}

/** Resolved native target paired with its originating forward slot for one batched FFI query. */
internal data class ResolvedForwardNativeSlot(
    val slot: ForwardLocalAttachmentSlot,
    val target: NativeAttachmentTarget,
)

/** Batch of resolved native targets paired with whether off-window history scanning succeeded cleanly. */
internal data class ResolvedForwardTargetBatch(
    val targets: List<ResolvedForwardNativeSlot>,
    val authoritative: Boolean,
)

/** Resolves direct timeline targets and batches off-window targets into one native history scan. */
@Suppress("ReturnCount")
internal suspend fun ConversationController.resolveForwardNativeTargets(
    account: String,
    generation: Int,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
): ResolvedForwardTargetBatch? {
    val direct = mutableListOf<ResolvedForwardNativeSlot>()
    val pendingHistory = mutableListOf<Pair<ForwardLocalAttachmentSlot, AttachmentTransferRequest>>()
    for (slot in slots) {
        if (!ownsForwardProbe(account, generation, groupIdHex)) return null
        val request =
            AttachmentTransferRequest(
                accountRef = account,
                groupIdHex = groupIdHex,
                messageIdHex = slot.messageIdHex,
                attachmentIndex = slot.attachmentIndex,
                sourceMessageIdHex = nativeAttachmentSourceId(slot.messageIdHex),
            )
        val immediate = request.nativeTarget()
        if (immediate != null) {
            direct += ResolvedForwardNativeSlot(slot, immediate)
        } else {
            pendingHistory += slot to request
        }
    }
    if (pendingHistory.isEmpty()) return ResolvedForwardTargetBatch(direct, authoritative = true)
    if (!ownsForwardProbe(account, generation, groupIdHex)) return null
    val historyMatches =
        runCatchingCancellable {
            appState.findNativeAttachments(account, groupIdHex, pendingHistory.map { it.second })
        }.getOrNull()
    historyMatches?.let { found ->
        pendingHistory.forEach { (slot, request) ->
            found[request]?.target?.let { direct += ResolvedForwardNativeSlot(slot, it) }
        }
    }
    return ResolvedForwardTargetBatch(direct, authoritative = historyMatches != null)
}

private const val OFF_WINDOW_MILLIS_PER_SECOND = 1000L
