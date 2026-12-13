@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ConversationMarkdownTranscript
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.core.ConversationTranscriptTimelineReader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.legacySharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Summary of the chat's visible stored message range confirmed before saving a Markdown transcript. */
internal data class MarkdownTranscriptScope(
    val oldestDateLabel: String?,
    val newestDateLabel: String?,
    val oldestTimestampSeconds: ULong? = null,
    val newestTimestampSeconds: ULong? = null,
) {
    /** True when the visible stored bounds differ from [other] and require reconfirmation. */
    fun rangeChangedFrom(other: MarkdownTranscriptScope): Boolean =
        oldestDateLabel != other.oldestDateLabel ||
            newestDateLabel != other.newestDateLabel ||
            oldestTimestampSeconds != other.oldestTimestampSeconds ||
            newestTimestampSeconds != other.newestTimestampSeconds
}

/** Raised when the visible stored message range changed between confirmation and saving. */
internal class MarkdownTranscriptRangeChangedException(
    val updatedScope: MarkdownTranscriptScope,
) : Exception("Visible transcript range changed before saving")

/** Captures the active account's visibility inputs once on the controller's main dispatcher. */
internal data class MarkdownTranscriptVisibilitySnapshot(
    val account: String,
    val nowMillis: Long,
    val nowSeconds: ULong,
    val hiddenIds: Set<String>,
    val readAnchors: Map<String, ULong>,
    val visitReadId: String?,
    val visitReadAt: ULong?,
    val selfAccountId: String?,
    val selfLabel: String,
    val exportTitle: String,
)

private data class FilteredMarkdownHistory(
    val snapshot: MarkdownTranscriptVisibilitySnapshot,
    val visibleMessages: List<TimelineMessageRecordFfi>,
    val scope: MarkdownTranscriptScope,
)

/** Resolves the conversation title for Markdown exports without private contact nicknames. */
internal fun ConversationController.markdownExportTitle(copy: GroupTitleCopy): String = title(copy, false)

/**
 * Loads all stored pages and applies the same visibility and retention filtering used during export
 * so the confirmation dialog discloses the exact date range that will be saved.
 */
internal suspend fun ConversationController.prepareMarkdownTranscriptScope(
    zoneId: ZoneId = ZoneId.systemDefault(),
    timelineReader: ConversationTranscriptTimelineReader? = null,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
): MarkdownTranscriptScope? {
    val snapshot =
        captureMarkdownVisibilitySnapshot(conversationTitle = null, mainDispatcher = mainDispatcher)
            ?: return null
    return runCatchingCancellable {
        loadFilteredMarkdownHistory(snapshot, zoneId, timelineReader).scope
    }.onFailure {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "CONVERSATION_MARKDOWN_SCOPE", it)
    }.getOrNull()
}

/**
 * Exports a user-facing, text-only Markdown transcript to a temporary file owned by the originating account.
 * Respects Delete for Me hidden IDs and local retention expiry rules without fetching attachment bytes.
 * Throws [MarkdownTranscriptRangeChangedException] if the visible stored range changed after confirmation.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun ConversationController.exportConversationMarkdownTranscriptFile(
    cacheDir: File,
    conversationTitle: String? = null,
    expectedScope: MarkdownTranscriptScope? = null,
    exportedAt: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    timelineReader: ConversationTranscriptTimelineReader? = null,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
): File? {
    val snapshot = captureMarkdownVisibilitySnapshot(conversationTitle, mainDispatcher) ?: return null
    val writePermit = captureSharedPlaintextWrite(snapshot.account)
    return try {
        val history = loadFilteredMarkdownHistory(snapshot, zoneId, timelineReader)
        ensureExpectedMarkdownScope(expectedScope, history.scope)
        val data = renderMarkdownTranscriptBytes(history, exportedAt, zoneId)
        withSharedPlaintextWrite(writePermit) {
            ConversationTranscriptExport.writeTemporaryFile(
                cacheDir = cacheDir,
                prefixes =
                    ConversationTranscriptExport.FilePrefixes(
                        current = sharedPlaintextPrefix(appState.appContext, snapshot.account),
                        preview = legacySharedPlaintextPrefix(snapshot.account),
                    ),
                data = data,
                groupIdHex = group.groupIdHex,
                exportedAt = exportedAt,
                extension = ".md",
            )
        }
    } catch (changed: MarkdownTranscriptRangeChangedException) {
        throw changed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "CONVERSATION_MARKDOWN_EXPORT", error)
        null
    }
}

private fun ensureExpectedMarkdownScope(
    expectedScope: MarkdownTranscriptScope?,
    actualScope: MarkdownTranscriptScope,
) {
    if (expectedScope != null && actualScope.rangeChangedFrom(expectedScope)) {
        throw MarkdownTranscriptRangeChangedException(actualScope)
    }
}

/** Captures an immutable visibility snapshot on [mainDispatcher] so worker threads never iterate live maps. */
internal suspend fun ConversationController.captureMarkdownVisibilitySnapshot(
    conversationTitle: String? = null,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
): MarkdownTranscriptVisibilitySnapshot? =
    withContext(mainDispatcher) {
        val account = conversationAccountRef?.takeIf { ownsRetainedForegroundPresentation } ?: return@withContext null
        val nowMillis = clockMillis()
        val nowSeconds = (nowMillis.coerceAtLeast(0L) / 1_000L).toULong()
        val hiddenIds =
            buildSet {
                addAll(appState.hiddenMessageIdsInGroup(account, group.groupIdHex))
                addAll(deletedMessageIds.map { it.lowercase(Locale.ROOT) })
                addAll(pendingTimelineRemovedMessageIds.map { it.lowercase(Locale.ROOT) })
            }
        MarkdownTranscriptVisibilitySnapshot(
            account = account,
            nowMillis = nowMillis,
            nowSeconds = nowSeconds,
            hiddenIds = hiddenIds,
            readAnchors = readAnchoredAtSeconds.toMap(),
            visitReadId = visitStartRead.value?.messageId,
            visitReadAt = visitStartRead.value?.timelineAt,
            selfAccountId = appState.accounts.firstOrNull { it.label == account }?.accountIdHex,
            selfLabel = appState.appContext.getString(R.string.you),
            exportTitle = conversationTitle ?: markdownExportTitle(GroupTitleCopy.Default),
        )
    }

private suspend fun ConversationController.loadFilteredMarkdownHistory(
    snapshot: MarkdownTranscriptVisibilitySnapshot,
    zoneId: ZoneId,
    timelineReader: ConversationTranscriptTimelineReader?,
): FilteredMarkdownHistory {
    val reader =
        timelineReader
            ?: object : ConversationTranscriptTimelineReader {
                override suspend fun timelineMessages(
                    accountRef: String,
                    query: TimelineMessageQueryFfi,
                ): TimelinePageFfi =
                    appState.marmotIo(MarmotTraceSection.TIMELINE_READ) {
                        timelineMessages(accountRef, query)
                    }
            }
    val allMessages =
        withContext(Dispatchers.Default) {
            ConversationTranscriptExport.fetchAllMessages(
                timelineReader = reader,
                accountRef = snapshot.account,
                groupIdHex = group.groupIdHex,
            )
        }
    return withContext(Dispatchers.Default) {
        val visible = filterVisibleMarkdownMessages(allMessages, snapshot)
        val range = ConversationMarkdownTranscript.visibleRange(visible)
        val scope =
            MarkdownTranscriptScope(
                oldestDateLabel =
                    range.oldestTimestampSeconds?.let { ConversationMarkdownTranscript.formatDate(it, zoneId) },
                newestDateLabel =
                    range.newestTimestampSeconds?.let { ConversationMarkdownTranscript.formatDate(it, zoneId) },
                oldestTimestampSeconds = range.oldestTimestampSeconds,
                newestTimestampSeconds = range.newestTimestampSeconds,
            )
        FilteredMarkdownHistory(snapshot = snapshot, visibleMessages = visible, scope = scope)
    }
}

private suspend fun ConversationController.renderMarkdownTranscriptBytes(
    history: FilteredMarkdownHistory,
    exportedAt: Instant,
    zoneId: ZoneId,
): ByteArray {
    val senderNames = resolveSenders(history.visibleMessages)
    return withContext(Dispatchers.Default) {
        val markdown =
            ConversationMarkdownTranscript.render(
                group,
                history.visibleMessages,
                senderNames = senderNames,
                exportedAt = exportedAt,
                zoneId = zoneId,
                selfAccountIdHex = history.snapshot.selfAccountId,
                selfLabel = history.snapshot.selfLabel,
                groupTitleOverride = history.snapshot.exportTitle,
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
