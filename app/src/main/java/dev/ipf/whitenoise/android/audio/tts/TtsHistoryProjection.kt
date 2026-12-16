package dev.ipf.whitenoise.android.audio.tts

internal sealed interface TtsHistoryApplyOutcome {
    data class Applied(
        val tail: TtsHistoryProjection.Tail,
    ) : TtsHistoryApplyOutcome

    /** Every candidate changed or was revoked during off-lock preparation: retain parked session for retry. */
    data object StalePreparation : TtsHistoryApplyOutcome

    /** Candidates stayed current but produced no speakable chunks: edge is genuinely unspeakable. */
    data object Unspeakable : TtsHistoryApplyOutcome
}

internal class TtsHistoryProjection(
    private val controller: TtsController,
) {
    data class Tail(
        val attached: Boolean,
        val knownTailId: String?,
    )

    /** Extends the queue with a revalidated edge-walk projection and updates live-tail ownership. */
    fun apply(request: TtsHistoryExtensionRequest): TtsHistoryApplyOutcome {
        val currentEntries = request.entries.filter(request.pager::isEntryCurrent)
        val targetId =
            when {
                currentEntries.isEmpty() -> null
                request.direction == TtsHistoryDirection.Older -> currentEntries.last().messageIdHex
                else -> currentEntries.first().messageIdHex
            } ?: return TtsHistoryApplyOutcome.StalePreparation
        val currentIds = currentEntries.mapTo(hashSetOf()) { it.messageIdHex }
        val currentPrepared =
            request.prepared?.let { pre ->
                PreparedTtsWindowExtension(
                    locale = pre.locale,
                    messages = pre.messages.filter { it.messageIdHex in currentIds },
                )
            }
        val tailBefore = controller.queuedMessageIds().lastOrNull()
        val extended =
            controller.extendReadAloudWindow(
                request.direction,
                currentEntries,
                targetId,
                request.targetSentence,
                currentPrepared,
            )
        return if (!extended) {
            TtsHistoryApplyOutcome.Unspeakable
        } else {
            val tailAfter = controller.queuedMessageIds().lastOrNull()
            var knownTailId: String? = null
            val attached =
                when (request.direction) {
                    // Evicting the newest edge detaches the session from the live tail.
                    TtsHistoryDirection.Older -> request.liveTailAttached && tailAfter == tailBefore
                    // Reattached only when the queue tail is the timeline's live tail RIGHT NOW.
                    TtsHistoryDirection.Newer -> {
                        val timelineTailId =
                            request.pager
                                .timelineRecords()
                                .lastOrNull()
                                ?.messageIdHex
                        val isAtTail =
                            !request.pager.hasMoreAfter && timelineTailId != null && timelineTailId == tailAfter
                        if (isAtTail) knownTailId = timelineTailId
                        isAtTail
                    }
                }
            TtsHistoryApplyOutcome.Applied(Tail(attached, knownTailId))
        }
    }
}

/** Determines initial live-tail attachment for a newly started conversation queue. */
internal fun resolveInitialLiveTail(
    pager: TtsHistoryPager?,
    queueTailId: String?,
    capturedLiveTailId: String?,
): TtsHistoryProjection.Tail {
    val records = pager?.timelineRecords().orEmpty()
    val timelineTailId = records.lastOrNull()?.messageIdHex
    val atLiveTail = pager != null && !pager.hasMoreAfter
    val capturedMatchesQueue = capturedLiveTailId != null && capturedLiveTailId == queueTailId
    val matchesCaptured = atLiveTail && capturedMatchesQueue && records.any { it.messageIdHex == queueTailId }
    val attached = timelineTailId != null && (timelineTailId == queueTailId || matchesCaptured)
    val knownTailId = if (matchesCaptured) queueTailId else timelineTailId
    return TtsHistoryProjection.Tail(attached = attached, knownTailId = knownTailId)
}

/** Recomputes live-tail attachment from the window surviving a sentence seek instead of detaching unconditionally. */
internal fun recomputeSeekLiveTailAttachment(
    pager: TtsHistoryPager?,
    tailBefore: String?,
    tailAfter: String?,
    wasAttached: Boolean,
): TtsHistoryProjection.Tail {
    val timelineTailId = pager?.timelineRecords()?.lastOrNull()?.messageIdHex
    val atLiveTail = pager != null && !pager.hasMoreAfter
    val atTimelineTail = atLiveTail && timelineTailId != null && timelineTailId == tailAfter
    return when {
        atTimelineTail -> TtsHistoryProjection.Tail(attached = true, knownTailId = timelineTailId)
        wasAttached && tailBefore != null && tailAfter == tailBefore ->
            TtsHistoryProjection.Tail(attached = true, knownTailId = null)
        else -> TtsHistoryProjection.Tail(attached = false, knownTailId = null)
    }
}

/** Applies a found history extension and returns the settlement matching whether preparation stayed current. */
internal fun TtsHistorySession.applyFoundHistoryExtension(request: TtsHistoryExtensionRequest): TtsEdgeSettlement =
    when (val outcome = TtsHistoryProjection(controller).apply(request)) {
        is TtsHistoryApplyOutcome.Applied -> {
            liveTailAttached = outcome.tail.attached
            outcome.tail.knownTailId?.let { id -> lastKnownTimelineTailId = id }
            TtsEdgeSettlement.Resolved
        }
        TtsHistoryApplyOutcome.StalePreparation -> TtsEdgeSettlement.Retained
        TtsHistoryApplyOutcome.Unspeakable -> TtsEdgeSettlement.Resolved
    }

/** Resolves and installs a rendered seek target with a bounded timeout, observing before/after queue tails. */
@Suppress("TooGenericExceptionCaught") // Projection/pager errors cancel the seek safely without crashing playback.
internal suspend fun TtsController.installRenderedSeekWithinTimeout(
    messageIdHex: String,
    sessionId: Long,
    isCurrent: () -> Boolean,
    resolveTarget: suspend () -> TtsRenderedSeekRequest?,
    onInstalled: (tailBefore: String?, tailAfter: String?) -> Unit,
): Boolean =
    try {
        kotlinx.coroutines.withTimeoutOrNull(RENDERED_SEEK_INSTALL_TIMEOUT_MS) {
            val request = resolveTarget() ?: return@withTimeoutOrNull false
            if (request.entry.messageIdHex != messageIdHex) return@withTimeoutOrNull false
            installRenderedSeekTarget(
                request = request,
                sessionId = sessionId,
                isCurrent = isCurrent,
                onInstalled = onInstalled,
            )
        } == true
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

private const val RENDERED_SEEK_INSTALL_TIMEOUT_MS = 5_000L

/** Which side of the loaded read-aloud window a history request extends. */
enum class TtsHistoryDirection {
    Older,
    Newer,
}

internal const val TTS_HISTORY_WINDOW_MAX_MESSAGES = 60

/** Pure merge of a loaded history page into the bounded read-aloud window. */
internal object TtsHistoryWindow {
    fun merge(
        existing: List<TtsQueuedMessage>,
        incoming: List<TtsQueuedMessage>,
        direction: TtsHistoryDirection,
        targetMessageIdHex: String,
        maxMessages: Int = TTS_HISTORY_WINDOW_MAX_MESSAGES,
    ): List<TtsQueuedMessage> {
        val seen = existing.mapNotNullTo(hashSetOf()) { it.messageIdHex.takeIf(String::isNotEmpty) }
        val deduped = incoming.filter { it.messageIdHex.isNotEmpty() && seen.add(it.messageIdHex) }
        val combined = if (direction == TtsHistoryDirection.Older) deduped + existing else existing + deduped
        val targetIndex = combined.indexOfFirst { it.messageIdHex == targetMessageIdHex }
        return when {
            combined.size <= maxMessages || targetIndex < 0 -> combined
            direction == TtsHistoryDirection.Older -> combined.take(maxOf(maxMessages, targetIndex + 1))
            else -> combined.takeLast(maxOf(maxMessages, combined.size - targetIndex))
        }
    }
}
