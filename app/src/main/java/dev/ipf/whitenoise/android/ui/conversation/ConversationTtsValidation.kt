package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TTS_AUTO_READ_MAX_MESSAGES
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.resolveTtsSpeakableSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.isMessageDeleted

/**
 * True while [entry] still matches its live conversation row's effective body, deletion, and
 * invalidation state. A stale [fallbackRecord] is accepted only when [allowStandaloneFallback]
 * was captured on an empty timeline (standalone bubble tests) and the timeline is still empty;
 * a row removed from a populated timeline always fails closed.
 */
internal fun ConversationController.isCapturedTtsEntryCurrent(
    entry: TtsSpeakableEntry,
    fallbackRecord: AppMessageRecordFfi? = null,
    liveById: Map<String, TimelineMessage>? = null,
    allowStandaloneFallback: Boolean = false,
): Boolean {
    val id = entry.messageIdHex
    if (id.isEmpty()) return true
    val visible = liveById?.get(id) ?: timeline.firstOrNull { it.record.messageIdHex == id }
    // Require both published visibility and current indexed authority so indexed removals fail closed.
    val live = if (visible != null) currentActionTimelineItem(id) else null
    val record =
        live?.record
            ?: fallbackRecord?.takeIf { allowStandaloneFallback && timeline.isEmpty() && it.messageIdHex == id }
    return record != null &&
        isRecordEligible(id, record, live) &&
        matchesEffectiveBody(id, record, live, entry.sourceText)
}

/**
 * Resolves the authoritative edited text for [id] without letting a stale published [editsByTarget]
 * entry override a newer indexed native edit during deferred timeline publication.
 */
internal fun ConversationController.currentSpeakableEditText(
    id: String,
    live: TimelineMessage?,
): String? {
    val optimistic = optimisticEdits[id]?.text
    val indexed = live?.projected
    val indexedEdit = indexed?.edit
    val publishedEdit = editsByTarget[id]
    val indexedSupersedesPublished =
        indexedEdit != null &&
            (
                publishedEdit == null ||
                    indexedEdit.editCount.toInt() > publishedEdit.count ||
                    indexed.plaintext != publishedEdit.latestText
            )
    return when {
        optimistic != null -> optimistic
        indexedSupersedesPublished -> indexed?.plaintext
        else -> publishedEdit?.latestText
    }
}

/** Revalidates every captured message entry before a delayed consent or preparation commit. */
internal fun ConversationController.areCapturedTtsEntriesCurrent(
    entries: List<TtsSpeakableEntry>,
    fallbackRecord: AppMessageRecordFfi? = null,
    allowStandaloneFallback: Boolean = false,
): Boolean {
    if (entries.isEmpty()) return false
    val liveById = timeline.associateBy { it.record.messageIdHex }
    return entries.all { entry ->
        isCapturedTtsEntryCurrent(entry, fallbackRecord, liveById, allowStandaloneFallback)
    }
}

/**
 * Returns the canonical accepted live-tail message ID when [entries] started at the live tail,
 * even if the initial batch reached [TTS_AUTO_READ_MAX_MESSAGES] so continuation appends overflow rows.
 */
internal fun ConversationController.capturedLiveTailForEntries(
    entries: List<TtsSpeakableEntry>,
    atLiveTail: Boolean,
): String? {
    if (!atLiveTail || hasMoreAfterTimeline) return null
    return entries.lastOrNull()?.messageIdHex?.takeIf(String::isNotEmpty)
}

/** Computes whether a Speak-from-here snapshot reached the live tail without truncation. */
internal fun capturedSpeakFromHereLiveTail(
    snapshotTimeline: List<TimelineMessage>,
    hasMoreAfterAtCapture: Boolean,
    selectedMessageIdHex: String,
    projectedEntries: List<TtsSpeakableEntry>,
    commitEntries: List<TtsSpeakableEntry>,
): String? {
    val startIndex =
        if (hasMoreAfterAtCapture || commitEntries.isEmpty()) {
            -1
        } else {
            snapshotTimeline.indexOfFirst { it.record.messageIdHex == selectedMessageIdHex }
        }
    val reachedWindowEnd = startIndex >= 0 && snapshotTimeline.size - startIndex <= TTS_AUTO_READ_MAX_MESSAGES * 2
    val uncapped = reachedWindowEnd && projectedEntries.count { it.text.isNotBlank() } <= commitEntries.size
    return if (uncapped) commitEntries.last().messageIdHex.takeIf(String::isNotEmpty) else null
}

private fun ConversationController.isRecordEligible(
    id: String,
    record: AppMessageRecordFfi,
    live: TimelineMessage?,
): Boolean {
    val projectedRevoked = live?.projected?.deleted == true || live?.projected?.invalidationStatus != null
    return !isMessageDeleted(id) && !record.invalidated && !projectedRevoked
}

private fun ConversationController.matchesEffectiveBody(
    id: String,
    record: AppMessageRecordFfi,
    live: TimelineMessage?,
    expectedSourceText: String?,
): Boolean {
    if (expectedSourceText == null) return true
    val currentSource = resolveTtsSpeakableSource(record, currentSpeakableEditText(id, live))
    return currentSource != null && currentSource.text == expectedSourceText
}
