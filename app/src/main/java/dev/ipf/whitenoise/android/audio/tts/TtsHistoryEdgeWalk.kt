package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.marmotkit.AppMessageRecordFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher

/**
 * One bounded hunt for the nearest speakable record beyond a window edge:
 * project what the loaded timeline already holds, otherwise page toward the
 * edge until something speakable, a deterministic bound, or an error appears.
 */
internal class TtsHistoryEdgeWalk(
    private val pager: TtsHistoryPager,
    private val direction: TtsHistoryDirection,
    private val isStale: () -> Boolean,
) {
    sealed interface Result {
        data class Found(
            val entries: List<TtsSpeakableEntry>,
        ) : Result

        data object EndOfHistory : Result

        data object PageBound : Result

        data object Failed : Result

        /** Candidates changed or were revoked during initial projection; retain parked session for retry. */
        data object StaleCandidates : Result

        data object Stale : Result
    }

    suspend fun run(
        anchorId: String,
        anchorTimelineAt: ULong,
    ): Result {
        var anchorRecoveryAttempted = false
        var pagesLoaded = 0
        var result: Result? = null
        while (result == null) {
            val records = pager.timelineRecords()
            val anchorIndex = records.indexOfFirst { it.messageIdHex == anchorId }
            result =
                if (anchorIndex < 0) {
                    recoverAnchor(anchorId, anchorTimelineAt, anchorRecoveryAttempted)
                        .also { anchorRecoveryAttempted = true }
                } else {
                    val beyondResult = projectBeyond(records, anchorIndex)
                    when {
                        beyondResult != null -> if (isStale()) Result.Stale else beyondResult
                        !hasMore() -> Result.EndOfHistory
                        pagesLoaded >= MAX_EDGE_PAGES_PER_REQUEST -> Result.PageBound
                        else -> {
                            pagesLoaded += 1
                            advanceOnePage()
                        }
                    }
                }
        }
        return result
    }

    private suspend fun recoverAnchor(
        anchorId: String,
        anchorTimelineAt: ULong,
        alreadyAttempted: Boolean,
    ): Result? =
        when {
            alreadyAttempted || !pager.ensureLoaded(anchorId, anchorTimelineAt) -> Result.Failed
            isStale() -> Result.Stale
            else -> null
        }

    private suspend fun advanceOnePage(): Result? {
        val advanced = if (direction == TtsHistoryDirection.Older) pager.loadOlder() else pager.loadNewer()
        return when {
            isStale() -> Result.Stale
            advanced -> null
            hasMore() -> Result.Failed
            else -> Result.EndOfHistory
        }
    }

    private fun hasMore(): Boolean =
        when (direction) {
            TtsHistoryDirection.Older -> pager.hasMoreBefore
            TtsHistoryDirection.Newer -> pager.hasMoreAfter
        }

    private suspend fun projectBeyond(
        records: List<AppMessageRecordFfi>,
        anchorIndex: Int,
    ): Result? {
        val beyond =
            when (direction) {
                TtsHistoryDirection.Newer -> records.subList(anchorIndex + 1, records.size)
                TtsHistoryDirection.Older -> records.subList(0, anchorIndex).asReversed()
            }
        val nearestFirst = mutableListOf<TtsSpeakableEntry>()
        var sawStaleCandidate = false
        for (record in beyond.take(MAX_PROJECTION_ATTEMPTS_PER_REQUEST)) {
            if (!record.invalidated) {
                val projected = pager.projectSpeakable(record)
                if (projected != null) {
                    if (pager.isEntryCurrent(projected)) nearestFirst.add(projected) else sawStaleCandidate = true
                }
            }
            if (nearestFirst.size >= EDGE_FILL_TARGET_MESSAGES) break
        }
        return when {
            nearestFirst.isNotEmpty() -> {
                val ordered = if (direction == TtsHistoryDirection.Older) nearestFirst.asReversed() else nearestFirst
                Result.Found(entries = ordered.toList())
            }
            sawStaleCandidate -> Result.StaleCandidates
            else -> null
        }
    }
}

private const val MAX_EDGE_PAGES_PER_REQUEST = 6
private const val EDGE_FILL_TARGET_MESSAGES = 10
private const val MAX_PROJECTION_ATTEMPTS_PER_REQUEST = 200

/** Loads a sentence-seek entry and prepares its queued chunks off the Main thread and controller lock. */
internal suspend fun TtsController.loadAndPrepareSeekTarget(
    resolvePager: () -> TtsHistoryPager?,
    messageIdHex: String,
    timelineAt: ULong,
    dispatcher: CoroutineDispatcher,
    isCurrent: () -> Boolean,
): Pair<TtsSpeakableEntry?, PreparedTtsMessage?> {
    val entry =
        TtsSentenceSeekLoader(
            resolvePager = resolvePager,
            isCurrent = isCurrent,
        ).load(messageIdHex, timelineAt)
    val prepared = entry?.let { prepareMessageOffLock(it, dispatcher) { !isCurrent() } }
    return entry to prepared
}

/** Settles non-Found edge-walk results on [controller] and returns the resulting transport edge state. */
internal fun settleNonFoundEdgeResult(
    controller: TtsController,
    direction: TtsHistoryDirection,
    result: TtsHistoryEdgeWalk.Result,
): TtsHistoryEdgeState? =
    when (result) {
        TtsHistoryEdgeWalk.Result.EndOfHistory -> {
            controller.settleEdgeRequest(direction.endOfHistorySettlement())
            null
        }
        TtsHistoryEdgeWalk.Result.Failed -> {
            controller.settleEdgeRequest(TtsEdgeSettlement.Retained)
            TtsHistoryEdgeState.Failed(direction)
        }
        TtsHistoryEdgeWalk.Result.PageBound -> {
            controller.settleEdgeRequest(TtsEdgeSettlement.Resolved)
            null
        }
        TtsHistoryEdgeWalk.Result.StaleCandidates -> {
            controller.settleEdgeRequest(TtsEdgeSettlement.Retained)
            null
        }
        is TtsHistoryEdgeWalk.Result.Found, TtsHistoryEdgeWalk.Result.Stale -> null
    }

@Suppress("TooGenericExceptionCaught") // Native/pager errors become retryable Failed edge state.
internal suspend fun loadHistoryEdge(
    resolvePager: () -> TtsHistoryPager?,
    queuedMessages: () -> List<TtsQueuedMessage>,
    direction: TtsHistoryDirection,
    isStale: () -> Boolean,
): Pair<TtsHistoryPager?, TtsHistoryEdgeWalk.Result> {
    var pager: TtsHistoryPager? = null
    val result =
        try {
            pager = resolvePager()
            val queued = queuedMessages().filter { it.messageIdHex.isNotEmpty() }
            val anchor =
                if (direction == TtsHistoryDirection.Older) {
                    queued.firstOrNull()
                } else {
                    queued.lastOrNull()
                }
            val resolvedPager = pager
            if (resolvedPager == null || anchor == null) {
                TtsHistoryEdgeWalk.Result.Failed
            } else {
                TtsHistoryEdgeWalk(
                    resolvedPager,
                    direction,
                    isStale,
                ).run(anchor.messageIdHex, anchor.timelineAt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TtsHistoryEdgeWalk.Result.Failed
        }
    return pager to result
}
