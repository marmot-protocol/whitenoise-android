@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ConversationMarkdownTranscript
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.core.ConversationTranscriptTimelineReader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.legacySharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Summary of the chat's currently visible message range shown before saving a Markdown transcript. */
internal data class MarkdownTranscriptScope(
    val oldestDateLabel: String?,
    val newestDateLabel: String?,
)

/** Captures the active account's visibility inputs once at export start. */
private data class MarkdownTranscriptVisibilitySnapshot(
    val account: String,
    val nowMillis: Long,
    val nowSeconds: ULong,
    val hiddenIds: Set<String>,
    val readAnchors: Map<String, ULong>,
    val visitReadId: String?,
    val visitReadAt: ULong?,
    val selfAccountId: String?,
    val selfLabel: String,
)

/** Computes the formatted date bounds of currently loaded visible messages for the confirmation dialog. */
internal fun ConversationController.markdownTranscriptScope(): MarkdownTranscriptScope {
    val zoneId = ZoneId.systemDefault()
    val visible = timeline.mapNotNull { it.projected }
    val range = ConversationMarkdownTranscript.visibleRange(visible)
    val oldest = range.oldestTimestampSeconds?.let { ConversationMarkdownTranscript.formatDate(it, zoneId) }
    val newest = range.newestTimestampSeconds?.let { ConversationMarkdownTranscript.formatDate(it, zoneId) }
    return MarkdownTranscriptScope(oldestDateLabel = oldest, newestDateLabel = newest)
}

/**
 * Exports a user-facing, text-only Markdown transcript to a temporary file owned by the originating account.
 * Respects Delete for Me hidden IDs and local retention expiry rules without fetching attachment bytes.
 */
internal suspend fun ConversationController.exportConversationMarkdownTranscriptFile(
    cacheDir: File,
    conversationTitle: String? = null,
    exportedAt: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): File? {
    val account = conversationAccountRef?.takeIf { ownsRetainedForegroundPresentation } ?: return null
    val writePermit = captureSharedPlaintextWrite(account)
    val snapshot = captureVisibilitySnapshot(account)
    return runCatchingCancellable {
        val data = buildMarkdownTranscriptBytes(snapshot, conversationTitle, exportedAt, zoneId)
        withSharedPlaintextWrite(writePermit) {
            ConversationTranscriptExport.writeTemporaryFile(
                cacheDir = cacheDir,
                prefixes =
                    ConversationTranscriptExport.FilePrefixes(
                        current = sharedPlaintextPrefix(appState.appContext, account),
                        preview = legacySharedPlaintextPrefix(account),
                    ),
                data = data,
                groupIdHex = group.groupIdHex,
                exportedAt = exportedAt,
                extension = ".md",
            )
        }
    }.onFailure {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "CONVERSATION_MARKDOWN_EXPORT", it)
    }.getOrNull()
}

private fun ConversationController.captureVisibilitySnapshot(account: String): MarkdownTranscriptVisibilitySnapshot {
    val nowMillis = clockMillis()
    val nowSeconds = (nowMillis.coerceAtLeast(0L) / 1_000L).toULong()
    val hiddenIds =
        buildSet {
            addAll(appState.hiddenMessageIdsInGroup(account, group.groupIdHex))
            addAll(deletedMessageIds.map { it.lowercase(Locale.ROOT) })
            addAll(pendingTimelineRemovedMessageIds.map { it.lowercase(Locale.ROOT) })
        }
    return MarkdownTranscriptVisibilitySnapshot(
        account = account,
        nowMillis = nowMillis,
        nowSeconds = nowSeconds,
        hiddenIds = hiddenIds,
        readAnchors = readAnchoredAtSeconds.toMap(),
        visitReadId = visitStartRead.value?.messageId,
        visitReadAt = visitStartRead.value?.timelineAt,
        selfAccountId = appState.accounts.firstOrNull { it.label == account }?.accountIdHex,
        selfLabel = appState.appContext.getString(R.string.you),
    )
}

private suspend fun ConversationController.buildMarkdownTranscriptBytes(
    snapshot: MarkdownTranscriptVisibilitySnapshot,
    conversationTitle: String?,
    exportedAt: Instant,
    zoneId: ZoneId,
): ByteArray {
    val allMessages =
        withContext(Dispatchers.Default) {
            ConversationTranscriptExport.fetchAllMessages(
                timelineReader =
                    object : ConversationTranscriptTimelineReader {
                        override suspend fun timelineMessages(
                            accountRef: String,
                            query: TimelineMessageQueryFfi,
                        ): TimelinePageFfi =
                            appState.marmotIo(MarmotTraceSection.TIMELINE_READ) {
                                timelineMessages(accountRef, query)
                            }
                    },
                accountRef = snapshot.account,
                groupIdHex = group.groupIdHex,
            )
        }
    val visible = withContext(Dispatchers.Default) { filterVisibleMarkdownMessages(allMessages, snapshot) }
    val senderNames = resolveSenders(visible)
    return withContext(Dispatchers.Default) {
        val markdown =
            ConversationMarkdownTranscript.render(
                group = group,
                messages = visible,
                senderNames = senderNames,
                exportedAt = exportedAt,
                zoneId = zoneId,
                selfAccountIdHex = snapshot.selfAccountId,
                selfLabel = snapshot.selfLabel,
                groupTitleOverride = conversationTitle,
            )
        ConversationMarkdownTranscript.encodeMarkdown(markdown)
    }
}

private fun filterVisibleMarkdownMessages(
    messages: List<TimelineMessageRecordFfi>,
    snapshot: MarkdownTranscriptVisibilitySnapshot,
): List<TimelineMessageRecordFfi> {
    val chronological =
        messages.sortedWith(compareBy<TimelineMessageRecordFfi> { it.timelineAt }.thenBy { it.messageIdHex })
    val messageOrder = firstMessageOrder(chronological.map { it.messageIdHex })
    return ConversationMarkdownTranscript.visibleMessages(
        messages = chronological,
        hiddenIds = snapshot.hiddenIds,
        nowSeconds = snapshot.nowSeconds,
        isExpired = { record ->
            val appRecord = TimelineProjector.toAppMessageRecord(record)
            val expiry = record.retentionExpiresAt?.takeIf { it > 0uL }
            val fromOtherOwnDevice =
                record.direction == "received" &&
                    snapshot.selfAccountId != null &&
                    record.sender.equals(snapshot.selfAccountId, ignoreCase = true)
            val row =
                DisappearingMessageSweep.LocalExpiryRow(
                    timelineAtSeconds = record.timelineAt,
                    expiresAtLocalSeconds = expiry,
                    retentionAtSendSeconds = record.retentionSeconds?.takeIf { expiry != null && it > 0uL },
                    readAnchoredAtSeconds = snapshot.readAnchors[record.messageIdHex],
                    deferSendTimeExpiry =
                        !fromOtherOwnDevice &&
                            snapshot.readAnchors[record.messageIdHex] == null &&
                            isDisappearingSendTimeExpiryDeferred(
                                record = appRecord,
                                lastReadMessageId = snapshot.visitReadId,
                                lastReadTimelineAt = snapshot.visitReadAt,
                                messageOrder = messageOrder,
                            ),
                )
            isTimelineRecordLocallyExpired(snapshot.nowMillis, appRecord, row)
        },
    )
}

private suspend fun ConversationController.resolveSenders(rows: List<TimelineMessageRecordFfi>): Map<String, String> {
    val distinctSenders = rows.mapTo(LinkedHashSet()) { it.sender.lowercase(Locale.ROOT) }
    val resolved = HashMap<String, String>(distinctSenders.size)
    for (sender in distinctSenders) {
        val profile = runCatchingCancellable { appState.loadUserProfile(sender) }.getOrNull()
        val label =
            ProfileSanitizer.displayName(profile?.displayName)
                ?: ProfileSanitizer.displayName(profile?.name)
        if (label != null) {
            resolved[sender] = label
        }
    }
    return resolved
}
