package dev.ipf.whitenoise.android.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ConversationMessageFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscription
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue

internal const val PHASE_TIMEOUT_MS = 120_000L
internal const val UI_TIMEOUT_MS = 30_000L
internal const val ONE_PIXEL_PNG_BASE64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

/**
 * Delegating [MarmotInterface] over a real packaged `libmarmotkit.so` runtime.
 *
 * Pinned MarmotKit `0.24.0-rc.5` encrypts per-account `session.sqlite` with SQLCipher inside native code, rejects
 * `imeta` tags on `sendTaggedText`, and requires valid locators on outbound media sends, so no public FFI call can
 * directly persist both a locator-less `imeta` row and retained bytes in one database. This adapter rewrites only the
 * target message's projected timeline row (`openConversationWindow`, `timelineMessages`, `messages`) using the real
 * rejection produced by packaged `parseMediaImetaTag`, while delegating 100% of native retention probes
 * (`attachmentLocalAssets`), local byte reads/handoffs (`openAttachmentHandoff`, `readAttachmentAsset`), uploads,
 * sends, and destination chat reads directly to the real `libmarmotkit.so` runtime.
 */
internal class LocatorlessTimelineRowMarmot(
    private val delegate: MarmotInterface,
    private val targetGroupIdHex: String,
    private val targetMessageIdHex: String,
    private val strippedImetaTag: MessageTagFfi,
    private val rejection: MediaAttachmentRejectionFfi,
) : MarmotInterface by delegate {
    /** Wraps the source group's conversation window so the controller receives the locator-less row directly. */
    @Suppress("LongParameterList")
    override suspend fun openConversationWindow(
        accountRef: String,
        groupIdHex: String,
        mode: ConversationOpenModeFfi,
        messageIdHex: String?,
        initialRows: UInt?,
        timeoutMs: UInt,
    ): ConversationWindowSubscription {
        val subscription =
            delegate.openConversationWindow(accountRef, groupIdHex, mode, messageIdHex, initialRows, timeoutMs)
        return if (groupIdHex.equals(targetGroupIdHex, ignoreCase = true)) {
            LocatorlessConversationWindowSubscription(subscription, targetMessageIdHex, strippedImetaTag, rejection)
        } else {
            subscription
        }
    }

    /** Rewrites the target message in timeline page reads to carry the real locator-less rejection. */
    override fun timelineMessages(
        accountRef: String,
        query: TimelineMessageQueryFfi,
    ): TimelinePageFfi {
        val page = delegate.timelineMessages(accountRef, query)
        if (!query.groupIdHex.equals(targetGroupIdHex, ignoreCase = true)) return page
        return page.copy(messages = page.messages.map(::rewriteTimelineRecord))
    }

    /** Rewrites the target message's raw `imeta` tag in raw message queries. */
    override fun messages(
        accountRef: String,
        groupIdHex: String?,
        limit: UInt?,
        kinds: List<ULong>?,
    ): List<AppMessageRecordFfi> {
        val rows = delegate.messages(accountRef, groupIdHex, limit, kinds)
        return rows.map { record ->
            if (record.groupIdHex.equals(targetGroupIdHex, ignoreCase = true) &&
                record.messageIdHex.equals(targetMessageIdHex, ignoreCase = true)
            ) {
                record.copy(tags = replaceOrAppendImetaTag(record.tags, strippedImetaTag))
            } else {
                record
            }
        }
    }

    /** Rewrites [record] when it matches [targetMessageIdHex]. */
    private fun rewriteTimelineRecord(record: TimelineMessageRecordFfi): TimelineMessageRecordFfi =
        rewriteLocatorlessTimelineRecord(record, targetMessageIdHex, strippedImetaTag, rejection)
}

/**
 * Delegating [ConversationWindowSubscription] that rewrites only [targetMessageIdHex] to carry its packaged
 * locator-less rejection while forwarding every window command to the real native subscription.
 */
private class LocatorlessConversationWindowSubscription(
    private val delegate: ConversationWindowSubscription,
    private val targetMessageIdHex: String,
    private val strippedImetaTag: MessageTagFfi,
    private val rejection: MediaAttachmentRejectionFfi,
) : ConversationWindowSubscription(NoPointer) {
    /** Rewrites the initial window snapshot from native MDK. */
    override fun snapshot(): ConversationWindowSnapshotFfi? = delegate.snapshot()?.let(::rewriteSnapshot)

    /** Rewrites each subsequent window snapshot from native MDK. */
    override suspend fun next(): ConversationWindowSnapshotFfi? = delegate.next()?.let(::rewriteSnapshot)

    /** Rewrites paged window snapshots from native MDK. */
    override suspend fun page(
        revision: ConversationWindowRevisionFfi,
        direction: ConversationPageDirectionFfi,
        limit: UInt,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = rewriteSnapshot(delegate.page(revision, direction, limit, timeoutMs))

    /** Rewrites jump-to-message window snapshots from native MDK. */
    override suspend fun jumpToMessage(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = rewriteSnapshot(delegate.jumpToMessage(revision, messageIdHex, timeoutMs))

    /** Rewrites visible-anchor window snapshots from native MDK. */
    override suspend fun setVisibleAnchor(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = rewriteSnapshot(delegate.setVisibleAnchor(revision, messageIdHex, timeoutMs))

    /** Rewrites return-to-latest window snapshots from native MDK. */
    override suspend fun returnToLatest(
        revision: ConversationWindowRevisionFfi,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = rewriteSnapshot(delegate.returnToLatest(revision, timeoutMs))

    /** Forwards cancellation to the real native subscription. */
    override suspend fun cancel() = delegate.cancel()

    /** Closes the real native subscription. */
    override fun close() = delegate.close()

    /** Destroys the real native subscription. */
    override fun destroy() = delegate.destroy()

    /** Rewrites only [targetMessageIdHex] inside [snapshot]. */
    private fun rewriteSnapshot(snapshot: ConversationWindowSnapshotFfi): ConversationWindowSnapshotFfi =
        snapshot.copy(
            messages =
                snapshot.messages.map { message ->
                    if (message.timeline.messageIdHex.equals(targetMessageIdHex, ignoreCase = true)) {
                        ConversationMessageFfi(
                            timeline =
                                rewriteLocatorlessTimelineRecord(
                                    message.timeline,
                                    targetMessageIdHex,
                                    strippedImetaTag,
                                    rejection,
                                ),
                            references = message.references,
                        )
                    } else {
                        message
                    }
                },
        )
}

/** Rewrites [record] to project the real locator-less [rejection] and [strippedImetaTag] when its ID matches. */
private fun rewriteLocatorlessTimelineRecord(
    record: TimelineMessageRecordFfi,
    targetMessageIdHex: String,
    strippedImetaTag: MessageTagFfi,
    rejection: MediaAttachmentRejectionFfi,
): TimelineMessageRecordFfi {
    if (!record.messageIdHex.equals(targetMessageIdHex, ignoreCase = true)) return record
    val updatedTags =
        if (record.tags.any { it.values.firstOrNull() == "imeta" }) {
            replaceOrAppendImetaTag(record.tags, strippedImetaTag)
        } else {
            record.tags
        }
    return record.copy(
        tags = updatedTags,
        media = listOf(MediaAttachmentOutcomeFfi.Rejected(0u, rejection)),
    )
}

/** Replaces existing `imeta` tags with [strippedImetaTag], or appends it when none is present. */
private fun replaceOrAppendImetaTag(
    tags: List<MessageTagFfi>,
    strippedImetaTag: MessageTagFfi,
): List<MessageTagFfi> =
    if (tags.any { it.values.firstOrNull() == "imeta" }) {
        tags.map { tag -> if (tag.values.firstOrNull() == "imeta") strippedImetaTag else tag }
    } else {
        tags + strippedImetaTag
    }

/** Mounts the real production [MessageBubble] directly over [controller]'s live timeline item. */
@Composable
@Suppress("FunctionNaming")
internal fun LiveForwardBubbleHost(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    messageIdHex: String,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
) {
    WhiteNoiseTheme {
        Box(Modifier.fillMaxSize()) {
            val item =
                controller.timeline.firstOrNull {
                    it.record.messageIdHex.equals(messageIdHex, ignoreCase = true)
                }
            if (item != null) {
                MessageBubble(
                    item = item,
                    controller = controller,
                    appState = appState,
                    highlighted = false,
                    selectionMode = false,
                    textSelectionMode = false,
                    onTextSelectionModeChange = {},
                    onTextSelectionBoundsChange = {},
                    batchSelectable = true,
                    selected = false,
                    onToggleSelection = {},
                    rangeDragActive = false,
                    onDragSelectionStart = {},
                    onDragSelection = { false },
                    onDragSelectionEnd = {},
                    onDragSelectionCancel = {},
                    quickReactionEmojis = emptyList(),
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    isActionMenuOpen = menuOpen,
                    onActionMenuOpenChange = onMenuOpenChange,
                    onQuickReactionsSave = {},
                    onReplyPreviewClick = {},
                    showSenderAvatar = false,
                )
            }
        }
    }
}

/** Polls [controller] strictly on the Main dispatcher until [messageIdHex] appears in its timeline. */
internal suspend fun awaitTimelineMessageOnMain(
    controller: ConversationController,
    messageIdHex: String,
): TimelineMessage {
    while (true) {
        val found =
            withContext(Dispatchers.Main.immediate) {
                controller.timeline.firstOrNull { it.record.messageIdHex.equals(messageIdHex, ignoreCase = true) }
            }
        if (found != null) return found
        delay(50L)
    }
}

/** Polls [destinationGroup] until the forwarded media row arrives with its accepted reference. */
internal suspend fun awaitDestinationMedia(
    marmot: Marmot,
    accountLabel: String,
    destinationGroup: String,
): Pair<String, MediaAttachmentReferenceFfi> {
    while (true) {
        val destRows =
            marmot
                .timelineMessages(
                    accountLabel,
                    TimelineMessageQueryFfi.page(
                        groupIdHex = destinationGroup,
                        search = null,
                        before = null,
                        beforeMessageId = null,
                        after = null,
                        afterMessageId = null,
                        limit = 20u,
                    ),
                ).messages
        val row = destRows.firstOrNull { MessageAttachments.acceptedReferences(it.media).isNotEmpty() }
        if (row != null) return row.messageIdHex to MessageAttachments.acceptedReferences(row.media).single()
        delay(50L)
    }
}

/** Calls packaged `parseMediaImetaTag` on a locator-less `imeta` tag and returns its real rejection value. */
internal fun parseLocatorlessImetaRejection(
    tag: MessageTagFfi = MessageTagFfi(locatorlessImetaValues()),
    sourceEpoch: ULong = 1uL,
): MediaAttachmentRejectionFfi {
    val failure = runCatching { parseMediaImetaTag(tag, sourceEpoch) }.exceptionOrNull()
    assertTrue(
        "Expected packaged MarmotKit parser to reject locator-less imeta; got $failure",
        failure is MarmotKitException.MediaAttachmentRejected,
    )
    val rejected = failure as MarmotKitException.MediaAttachmentRejected
    return MediaAttachmentRejectionFfi(kind = rejected.kind, detail = rejected.message.orEmpty())
}

/** Removes all locator entries (`url`/`locator`) from an uploaded `imeta` tag while keeping hashes and metadata. */
internal fun stripLocatorsFromImeta(tag: MessageTagFfi): MessageTagFfi =
    MessageTagFfi(tag.values.filterNot { it.startsWith("url ") || it.startsWith("locator ") })

/** Returns a valid-hash V2 `imeta` tag omitting all locators. */
internal fun locatorlessImetaValues(): List<String> =
    listOf(
        "imeta",
        "v encrypted-media-v2",
        "ciphertext_sha256 ${"11".repeat(32)}",
        "plaintext_sha256 ${"22".repeat(32)}",
        "nonce ${"33".repeat(12)}",
        "m image/png",
        "filename legacy.png",
    )

/** No-op draft persistence so this isolated fixture never touches app preferences. */
internal object NoOpDrafts : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}
