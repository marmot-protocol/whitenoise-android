package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.MediaPreviewFallback
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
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

/**
 * The last-message text a chat row should run through the markdown parser,
 * or null when the row's preview line will show fallback copy instead of
 * the message body. Mirrors [ChatListItem.projectedPreviewText]'s generic
 * message-body arm exactly: a non-deleted row whose plaintext is non-blank
 * and whose kind is not one of the special-cased arms is rendered verbatim,
 * so its body — and only its body — may be parsed into preview tokens.
 * Edit (1009), poll (1068), and group-system (1210) rows —
 * plus deleted/blank rows — surface derived copy, so their payloads must
 * never be parsed into preview tokens and styled in their place (issue #577).
 * Recognized GIPHY envelopes likewise surface localized media copy instead of
 * exposing their transport URL as Markdown.
 * Body kinds beyond plain chat (kind-1 legacy notes, kind-1209 agent-stream
 * finals, and any future body kind) still display their plaintext via
 * `projectedPreviewText`, so they keep markdown/mention/code rendering here.
 * Delegating the kind test to [MessageProjector.rendersRawBodyPreview] ties
 * this parse gate to the same plaintext `projectedPreviewText` would surface.
 */
internal fun chatRowPreviewMarkdownSource(row: ChatListRowFfi): String? {
    val preview = row.lastMessage ?: return null
    return preview.plaintext.takeIf {
        !preview.deleted &&
            MessageProjector.rendersRawBodyPreview(preview.kind) &&
            !(MessageProjector.isChatKind(preview.kind) && RemoteGiphyMedia.isEnvelopeText(it)) &&
            it.isNotBlank()
    }
}

/**
 * Selects the Markdown document that describes the body a chat row will display.
 * MDK's document is available on the first projection; Android's exact-text cache
 * remains a fallback for optimistic or legacy rows whose projected AST is empty.
 */
internal fun chatRowPreviewTokens(
    row: ChatListRowFfi,
    cachedTokensByText: Map<String, MarkdownDocumentFfi> = emptyMap(),
): MarkdownDocumentFfi? {
    val source = chatRowPreviewMarkdownSource(row) ?: return null
    return row.lastMessage
        ?.contentTokens
        ?.takeIf { it.blocks.isNotEmpty() }
        ?: cachedTokensByText[source]
}

/** Returns the exact preview source that still needs Android's parser fallback. */
internal fun chatRowPreviewMarkdownFallbackSource(row: ChatListRowFfi): String? =
    chatRowPreviewMarkdownSource(row)
        ?.takeIf {
            row.lastMessage
                ?.contentTokens
                ?.blocks
                ?.isEmpty() == true
        }
