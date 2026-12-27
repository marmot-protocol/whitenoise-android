package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.publishedTimelineMatchesIndexRevision
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** A message body's translation identity: the native record epoch and its latest accepted edit. */
internal fun translationSourceRevision(
    record: AppMessageRecordFfi,
    edit: EditState?,
): String = listOf(record.sourceEpoch, edit?.count, edit?.versions?.lastOrNull()?.messageIdHex).joinToString(":")

/** The conversation's view of a message: its current revision, removal, or nothing once outside the loaded window. */
internal sealed interface ObservedMessage {
    data class Present(
        val revision: String,
        val seen: SeenMessage?,
    ) : ObservedMessage

    data object Removed : ObservedMessage
}

/** How the conversation sees [messageId]: at a revision, removed or expired, or null outside the loaded window. */
internal fun ConversationController.observedMessage(messageId: String): ObservedMessage? {
    val item = timeline.firstOrNull { it.record.messageIdHex == messageId }
    // An expired disappearing row leaves the timeline without an engine removal; the retained row still knows.
    val removed =
        messageId in pendingTimelineRemovedMessageIds ||
            MessageProjector.isDeleted(messageId, deletedMessageIds) ||
            item?.projected?.deleted == true ||
            isRetainedRowGone(messageId)
    return when {
        removed -> ObservedMessage.Removed
        item == null -> null
        else ->
            ObservedMessage.Present(
                translationSourceRevision(item.record, editsByTarget[messageId]),
                seenMessage(item),
            )
    }
}

/**
 * Retires a selected reply's retained language when the conversation sees that message edited or deleted, including
 * while its bubble is not composed. Scrolling and window changes leave the evidence alone.
 */
internal fun ReplyLanguageEvidence.observe(
    messageId: String,
    observed: ObservedMessage?,
) {
    when (observed) {
        is ObservedMessage.Present -> revisionObserved(messageId, observed.revision)
        ObservedMessage.Removed -> revisionObserved(messageId, null)
        null -> Unit
    }
}

/** The selected reply as the conversation sees it, and which transcripts behind its kept languages were deleted. */
private data class ReplyObservation(
    val messageId: String,
    val message: ObservedMessage?,
    val deletedTranscripts: Set<String>,
)

/**
 * Follows the selected reply's observed revision for as long as the conversation route runs it. It selects the same
 * reply as the composer does, so an observation that lands before the composer's selection is not dropped. A reply
 * that pages out is still followed to the deadline its loaded row had.
 */
internal suspend fun ConversationTranslationSession.observeReplyLanguage(controller: ConversationController) {
    var loaded: Pair<String, SeenMessage?>? = null
    snapshotFlow {
        controller.replyingTo?.messageIdHex?.let { id ->
            val deleted = replyLanguage.recordings.filterTo(HashSet()) { controller.finishedTranscript(it) == null }
            ReplyObservation(id, controller.observedMessage(id), deleted)
        }
    }.distinctUntilChanged().collectLatest { observation ->
        val (id, message, deleted) = observation ?: return@collectLatest
        replyLanguage.select(id)
        replyLanguage.forget(deleted)
        replyLanguage.observe(id, message)
        if (message is ObservedMessage.Present) loaded = id to message.seen
        if (message == null && loaded?.first == id) {
            controller.awaitEndOutside(loaded?.second)
            replyLanguage.revisionObserved(id, null)
        }
    }
}

/** Follows the loaded transcript, including rows outside the lazy list's composition window. */
internal suspend fun ConversationTranslationSession.observeRenditions(controller: ConversationController) {
    val seen = mutableMapOf<String, SeenMessage>()
    snapshotFlow { trackedSources }.collectLatest { sources ->
        seen.keys.retainAll(sources.mapTo(HashSet(), TranslationSource::messageId))
        if (sources.isNotEmpty()) observeTrackedRenditions(controller, sources, seen)
    }
}

/** The transcript this device still keeps for a [recording] of this conversation, shown or hidden. */
private fun ConversationController.finishedTranscript(recording: String): String? =
    appState.receivedVoiceTranscripts.finishedText(boundAccountRef.orEmpty(), group.groupIdHex, recording)

/**
 * Use the loaded row's version and authoritative removals to distinguish a window change from invalidation.
 * A recording's translation also ends with the [transcript] it was made from, wherever its row is.
 */
private fun TranslationSource.discardReason(
    row: TimelineMessage?,
    edit: EditState?,
    transcript: String?,
    removed: Boolean,
    missingRow: () -> TranslationDiscardReason,
): TranslationDiscardReason? =
    when {
        removed || row?.projected?.deleted == true -> TranslationDiscardReason.INVALIDATED
        recording != null && text != transcript -> TranslationDiscardReason.INVALIDATED
        row == null -> if (edit == null) missingRow() else TranslationDiscardReason.INVALIDATED
        revision != translationSourceRevision(row.record, edit) -> TranslationDiscardReason.INVALIDATED
        recording == null && text != (edit?.latestText ?: row.record.plaintext) -> TranslationDiscardReason.INVALIDATED
        else -> null
    }

/** What one look at the timeline says about the tracked messages it holds and the translations to give up. */
private data class RenditionObservation(
    val loaded: Map<String, SeenMessage?>,
    val stale: Map<TranslationSource, TranslationDiscardReason>,
)

/** Revalidates tracked keys when the timeline changes. A row's viewport and toggle changes keep the same keys. */
private suspend fun ConversationTranslationSession.observeTrackedRenditions(
    controller: ConversationController,
    sources: Set<TranslationSource>,
    seen: MutableMap<String, SeenMessage>,
) {
    val ids = sources.mapTo(HashSet(), TranslationSource::messageId)
    snapshotFlow {
        val timeline = controller.timeline
        val indexed =
            controller.publishedTimelineScanFlags.publishedTimeline === timeline &&
                controller.publishedTimelineMatchesIndexRevision
        val candidates =
            if (indexed) {
                ids.asSequence().mapNotNull(controller::retainedTimelineItem)
            } else {
                timeline.asSequence().filter { it.record.messageIdHex in ids }
            }
        val rows = candidates.associateBy { it.record.messageIdHex }
        val span = lazy(LazyThreadSafetyMode.NONE) { controller.loadedSpan() }
        val removed = controller.pendingTimelineRemovedMessageIds
        val deleted = controller.deletedMessageIds
        val edits = controller.editsByTarget
        val stale =
            sources.mapNotNull { source ->
                val id = source.messageId
                source
                    .discardReason(
                        rows[id],
                        edits[id],
                        source.recording?.let(controller::finishedTranscript),
                        removed = id in removed || MessageProjector.isDeleted(id, deleted),
                    ) { controller.missingRowReason(id, seen[id], span) }
                    ?.let { source to it }
            }
        RenditionObservation(rows.mapValues { controller.seenMessage(it.value) }, stale.toMap())
    }.collectLatest { (loaded, stale) ->
        loaded.forEach { (id, message) -> if (message == null) seen.remove(id) else seen[id] = message }
        // Window changes come last: a caption stays only beside a transcript that is not given up in the same look.
        val (outside, gone) = stale.entries.partition { it.value == TranslationDiscardReason.LEFT_WINDOW }
        (gone + outside).forEach { (source, reason) -> discard(source, reason) }
        removeAtDeadlines(controller, outside.associate { it.key to seen[it.key.messageId]?.disappearsAtMillis })
    }
}

/**
 * Gives up [source], except that paging alone keeps a translated transcript and the reader's choice. The transcript
 * stays on this device too and is deleted with its message or recording wherever the row is. Typed text has no such
 * signal, so a caption only stays beside a translated transcript of its message.
 */
private fun ConversationTranslationSession.discard(
    source: TranslationSource,
    reason: TranslationDiscardReason,
) {
    val rendition = renditions[source]
    if (reason != TranslationDiscardReason.INVALIDATED) rendition?.let { replyLanguage.retain(source, it) }
    val spoken = rendition != null && translatedParts(source).any { it.recording != null }
    if (reason != TranslationDiscardReason.LEFT_WINDOW || !spoken) remove(source)
}

/** Ends the translations of disappearing messages at their [deadlines] while no loaded row can announce that. */
private suspend fun ConversationTranslationSession.removeAtDeadlines(
    controller: ConversationController,
    deadlines: Map<TranslationSource, Long?>,
) {
    deadlines.entries.sortedBy { it.value ?: Long.MAX_VALUE }.forEach { (source, deadline) ->
        if (deadline == null) return
        controller.awaitClock(deadline)
        remove(source)
    }
}

/** Watches both cached translations and reply evidence for the conversation route. */
@Composable
@Suppress("FunctionNaming")
internal fun TranslationObservationEffect(
    session: ConversationTranslationSession,
    controller: ConversationController,
) {
    LaunchedEffect(session, controller) {
        launch { session.observeReplyLanguage(controller) }
        session.observeRenditions(controller)
    }
}
