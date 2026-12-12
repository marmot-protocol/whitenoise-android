@file:Suppress("MatchingDeclarationName") // Seek extensions for TtsController share one small helper file.

package dev.ipf.whitenoise.android.audio.tts

internal data class TtsRenderedSeekCommit(
    val ticket: RenderedSeekTicket,
    val request: TtsRenderedSeekRequest,
    val sessionId: Long,
    val preparedTarget: TtsQueuedMessage,
    val isCurrent: () -> Boolean,
)

/** Prepares off-lock and resolves the rendered sentence against that exact speech without replacing the session. */
internal suspend fun TtsController.installRenderedSeekTarget(
    request: TtsRenderedSeekRequest,
    sessionId: Long,
    onInstalled: (tailBefore: String?, tailAfter: String?) -> Unit = { _, _ -> },
    isCurrent: () -> Boolean,
): Boolean {
    val ticket = captureRenderedSeekTicket(request.entry.messageIdHex, sessionId) ?: return false
    val reusable =
        ticket.queuedTarget?.takeIf { it.prepared != null && it.projectionId == request.entry.projectionId }
    val prepared =
        reusable
            ?: currentPreparation.prepareRenderedSeekTargetOffLock(
                currentPreparationDispatcher,
                request,
                ticket.locale,
                isCurrent,
            )
    return prepared != null &&
        commitRenderedSeekTarget(
            TtsRenderedSeekCommit(ticket, request, sessionId, prepared, isCurrent),
            onInstalled,
        )
}

private fun TtsController.captureRenderedSeekTicket(
    messageIdHex: String,
    sessionId: Long,
): RenderedSeekTicket? =
    synchronized(this) {
        currentEngine?.takeIf { state.value.sessionId == sessionId && canNavigateNow() }?.let { owner ->
            val existing = currentQueue.queuedMessagesSnapshot().firstOrNull { it.messageIdHex == messageIdHex }
            RenderedSeekTicket(owner, currentQueueLocale, captureSeekRoute(), existing)
        }
    }

private fun TtsController.commitRenderedSeekTarget(
    commit: TtsRenderedSeekCommit,
    onInstalled: (tailBefore: String?, tailAfter: String?) -> Unit,
): Boolean =
    synchronized(this) {
        val ticket = commit.ticket
        val sameOwner =
            state.value.sessionId == commit.sessionId &&
                currentEngine === ticket.ownerEngine &&
                currentQueueLocale == ticket.locale
        if (!sameOwner || !canNavigateNow() || !commit.isCurrent()) return@synchronized false
        val queuedNow =
            currentQueue.queuedMessagesSnapshot().firstOrNull { it.messageIdHex == commit.request.entry.messageIdHex }
        val resolved =
            resolveRenderedSeekTarget(queuedNow, commit.preparedTarget, commit.request) ?: return@synchronized false
        installPreparedSeekTarget(
            commit.request.entry,
            resolved.second,
            resolved.first,
            ticket.seekRoute,
            onInstalled,
        )
    }

/** Commit a freshly revalidated seek target without replacing the playback session. */
internal fun TtsController.installSeekTarget(
    entry: TtsSpeakableEntry,
    sentenceOrdinal: Int,
    sessionId: Long,
    projectionId: String,
    prepared: PreparedTtsMessage? = null,
): Boolean =
    installSeekTargetAndObserveTail(
        TtsSeekTargetCommit(entry, sentenceOrdinal, sessionId, projectionId, prepared),
    ) { _, _ -> }

/** Commits [commit] and observes before/after queue tails atomically under the controller lock. */
internal fun TtsController.installSeekTargetAndObserveTail(
    commit: TtsSeekTargetCommit,
    onInstalled: (tailBefore: String?, tailAfter: String?) -> Unit,
): Boolean =
    synchronized(this) {
        val valid =
            state.value.sessionId == commit.sessionId &&
                canNavigateNow() &&
                commit.entry.projectionId == commit.projectionId
        if (!valid) return@synchronized false
        val seekRoute = captureSeekRoute()
        val queued =
            if (commit.prepared != null && commit.prepared.locale == currentQueueLocale) {
                commit.prepared.message
            } else {
                with(currentPreparation) { commit.entry.toQueuedMessage(currentQueueLocale) }
            }
        queued
            ?.takeIf { target -> target.chunks.any { it.sentenceIndex == commit.sentenceOrdinal } }
            ?.let { target ->
                installPreparedSeekTarget(commit.entry, commit.sentenceOrdinal, target, seekRoute, onInstalled)
            } ?: false
    }

/** Installs fresh target context separately from chronological retained entries. */
private fun TtsController.installPreparedSeekTarget(
    entry: TtsSpeakableEntry,
    sentenceOrdinal: Int,
    target: TtsQueuedMessage,
    seekRoute: Long?,
    onInstalled: (tailBefore: String?, tailAfter: String?) -> Unit,
): Boolean {
    val current = currentQueue.queuedMessagesSnapshot()
    val tailBefore = current.lastOrNull()?.messageIdHex?.takeIf(String::isNotEmpty)
    val direction =
        if (entry.timelineAt < (current.firstOrNull()?.timelineAt ?: 0uL)) {
            TtsHistoryDirection.Older
        } else {
            TtsHistoryDirection.Newer
        }
    val merged = TtsHistoryWindow.merge(current, listOf(target), direction, entry.messageIdHex)
    val wantsResume = state.value is TtsState.Paused && mayResumeSeek(seekRoute)
    val canResumeNow = wantsResume && currentEngine?.isQuarantined != true
    if (canResumeNow && !acquireFocusForSeek()) {
        recordStartFailure(TtsStartFailure.AudioFocusDenied)
        currentQueue.reportPausedError(TtsError.AudioFocusDenied)
        return false
    }
    val installed =
        currentQueue.replaceWindow(
            merged,
            entry.messageIdHex,
            TtsWindowSentenceTarget.First,
            sentenceOrdinal,
            resolvedMemberCount = target.conversationMemberCount,
        )
    if (installed) {
        clearSeekRoute()
        val tailAfter =
            currentQueue
                .queuedMessagesSnapshot()
                .lastOrNull()
                ?.messageIdHex
                ?.takeIf(String::isNotEmpty)
        onInstalled(tailBefore, tailAfter)
        if (canResumeNow) {
            currentQueue.resume()
        } else if (wantsResume) {
            onRecoverQuarantinedEngine?.invoke()
        }
    } else if (canResumeNow) {
        releaseFocusForSeek()
    }
    return installed
}

/** Extends an active session's window with freshly projected history, bounded by eviction. */
internal fun TtsController.extendReadAloudWindow(
    direction: TtsHistoryDirection,
    entries: List<TtsSpeakableEntry>,
    targetMessageIdHex: String,
    targetSentence: TtsWindowSentenceTarget,
    prepared: PreparedTtsWindowExtension? = null,
): Boolean =
    synchronized(this) {
        val incoming =
            when {
                !canNavigateNow() -> emptyList()
                prepared != null && prepared.locale == currentQueueLocale -> prepared.messages
                else -> with(currentPreparation) { entries.mapNotNull { it.toQueuedMessage(currentQueueLocale) } }
            }
        // An empty extension has nothing to land on, so repositioning onto the
        // existing target would jump playback without adding any history.
        if (incoming.isEmpty()) {
            false
        } else {
            val merged =
                TtsHistoryWindow.merge(
                    existing = currentQueue.queuedMessagesSnapshot(),
                    incoming = incoming,
                    direction = direction,
                    targetMessageIdHex = targetMessageIdHex,
                )
            currentQueue.replaceWindow(
                merged,
                targetMessageIdHex,
                targetSentence,
                resolvedMemberCount = incoming.asReversed().firstNotNullOfOrNull { it.conversationMemberCount },
            )
        }
    }
