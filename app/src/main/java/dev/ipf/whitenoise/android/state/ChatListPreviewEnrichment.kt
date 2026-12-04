package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.MediaPreviewFallback
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val PREVIEW_PARSE_FANOUT = 4
private const val MEDIA_KIND_RESOLVE_FANOUT = 4

/** Select blank chat previews that lack MDK's typed attachment label. */
internal fun chatRowNeedsMediaKindResolve(row: ChatListRowFfi): String? {
    val preview = row.lastMessage ?: return null
    val blankChatBody = !preview.deleted && MessageProjector.isChatKind(preview.kind) && preview.plaintext.isBlank()
    return preview.messageIdHex.takeIf { blankChatBody && preview.attachmentKind == null && it.isNotBlank() }
}

/** Owns the display fallbacks for the current chat-list binding. */
internal class ChatListPreviewEnrichment(
    private val scope: CoroutineScope,
    private val isActiveBindEpoch: (Long) -> Boolean,
    private val scheduleRecompute: () -> Unit,
    private val parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
    private val loadLatestMessagePage: suspend (String, String) -> TimelinePageFfi,
) {
    // Exact plaintext and message-id keys keep cached results tied to the input that produced them.
    var previewTokensByText: Map<String, MarkdownDocumentFfi> = emptyMap()
        private set
    var mediaPreviewFallbackByMessageId: Map<String, MediaPreviewFallback> = emptyMap()
        private set

    private val inFlightPreviewParses = mutableSetOf<String>()
    private val inFlightMediaKindResolves = mutableSetOf<String>()
    private val previewParseGate = Semaphore(PREVIEW_PARSE_FANOUT)
    private val mediaKindResolveGate = Semaphore(MEDIA_KIND_RESOLVE_FANOUT)

    fun clear() {
        previewTokensByText = emptyMap()
        inFlightPreviewParses.clear()
        mediaPreviewFallbackByMessageId = emptyMap()
        inFlightMediaKindResolves.clear()
    }

    fun schedule(
        rows: Collection<ChatListRowFfi>,
        accountRef: String?,
        epoch: Long,
    ) {
        accountRef ?: return
        schedulePendingPreviewParses(rows, epoch)
        schedulePendingMediaKindResolves(rows, accountRef, epoch)
    }

    /** Parse legacy previews off-main. Cache even an empty result until the text leaves the row window. */
    private fun schedulePendingPreviewParses(
        rows: Collection<ChatListRowFfi>,
        epoch: Long,
    ) {
        val liveTexts = rows.mapNotNullTo(mutableSetOf(), ::chatRowPreviewMarkdownFallbackSource)
        if (previewTokensByText.keys.any { it !in liveTexts }) {
            previewTokensByText = previewTokensByText.filterKeys { it in liveTexts }
        }
        val pending = liveTexts.filter { it !in previewTokensByText && it !in inFlightPreviewParses }
        inFlightPreviewParses.addAll(pending)
        pending.forEach { text ->
            scope.launch {
                try {
                    val tokens =
                        previewParseGate.withPermit {
                            if (!isActiveBindEpoch(epoch)) return@withPermit null
                            parseMarkdown(text)
                        } ?: return@launch
                    if (!isActiveBindEpoch(epoch)) return@launch
                    previewTokensByText = previewTokensByText + (text to tokens)
                    scheduleRecompute()
                } finally {
                    // Clearing on rebind lets the new binding reserve the same text independently.
                    if (isActiveBindEpoch(epoch)) inFlightPreviewParses.remove(text)
                }
            }
        }
    }

    /** Resolve missing media labels from the latest local message, which owns the imeta tags. */
    private fun schedulePendingMediaKindResolves(
        rows: Collection<ChatListRowFfi>,
        account: String,
        epoch: Long,
    ) {
        val sources = rows.mapNotNull { row -> chatRowNeedsMediaKindResolve(row)?.let { row.groupIdHex to it } }
        val liveMessageIds = sources.mapTo(mutableSetOf()) { (_, messageId) -> messageId }
        if (mediaPreviewFallbackByMessageId.keys.any { it !in liveMessageIds }) {
            mediaPreviewFallbackByMessageId = mediaPreviewFallbackByMessageId.filterKeys { it in liveMessageIds }
        }
        val pending =
            sources.filter { (_, messageId) ->
                messageId !in mediaPreviewFallbackByMessageId && messageId !in inFlightMediaKindResolves
            }
        pending.forEach { (groupIdHex, messageId) ->
            inFlightMediaKindResolves.add(messageId)
            scope.launch {
                try {
                    val page =
                        mediaKindResolveGate.withPermit {
                            if (!isActiveBindEpoch(epoch)) return@withPermit null
                            loadLatestMessagePage(account, groupIdHex)
                        } ?: return@launch
                    if (!isActiveBindEpoch(epoch)) return@launch
                    val latest = page.messages.firstOrNull()?.takeIf { it.messageIdHex == messageId } ?: return@launch
                    val record = TimelineProjector.toAppMessageRecord(latest)
                    val fallback = MessageProjector.mediaPreviewFallback(record) ?: return@launch
                    mediaPreviewFallbackByMessageId = mediaPreviewFallbackByMessageId + (messageId to fallback)
                    scheduleRecompute()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Best-effort. Leave the fallback absent so the next bind
                    // can retry; the row keeps the generic media preview.
                } finally {
                    if (isActiveBindEpoch(epoch)) inFlightMediaKindResolves.remove(messageId)
                }
            }
        }
    }
}

internal suspend fun WhiteNoiseAppState.loadChatListPreviewMessagePage(
    account: String,
    groupIdHex: String,
): TimelinePageFfi =
    marmotIo(MarmotTraceSection.TIMELINE_READ) {
        timelineMessages(
            account,
            TimelineMessageQueryFfi.page(
                groupIdHex = groupIdHex,
                search = null,
                before = null,
                beforeMessageId = null,
                after = null,
                afterMessageId = null,
                limit = 1u,
            ),
        )
    }
