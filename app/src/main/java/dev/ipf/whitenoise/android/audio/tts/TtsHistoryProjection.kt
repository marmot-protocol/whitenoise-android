package dev.ipf.whitenoise.android.audio.tts

internal class TtsHistoryProjection(
    private val controller: TtsController,
) {
    data class Tail(
        val attached: Boolean,
        val knownTailId: String?,
    )

    /** Extends the queue with a current edge-walk projection and updates live-tail ownership. */
    fun apply(request: TtsHistoryExtensionRequest): Tail? {
        // The requested target is the nearest speakable message beyond the
        // edge: last in window order for older paging, first for newer.
        val targetId =
            when (request.direction) {
                TtsHistoryDirection.Older -> request.entries.last().messageIdHex
                TtsHistoryDirection.Newer -> request.entries.first().messageIdHex
            }
        val tailBefore = controller.queuedMessageIds().lastOrNull()
        val extended =
            controller.extendReadAloudWindow(
                request.direction,
                request.entries,
                targetId,
                request.targetSentence,
                request.prepared,
            )
        if (!extended) return null
        val tailAfter = controller.queuedMessageIds().lastOrNull()
        var knownTailId: String? = null
        val attached =
            when (request.direction) {
                // Evicting the newest edge detaches the session from the live tail.
                TtsHistoryDirection.Older -> request.liveTailAttached && tailAfter == tailBefore
                // Reattached only when the queue tail is the timeline's live
                // tail RIGHT NOW — a walk-time snapshot would miss an arrival
                // that landed between the walk and this apply.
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
        return Tail(attached, knownTailId)
    }
}
