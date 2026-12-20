package dev.ipf.whitenoise.android.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.ConversationMessageFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscription
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.SecretStore
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.ChatListWindowSet
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.PendingForwardRequestStore
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.timelineRowTags
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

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
    /** Counts completed native `attachmentLocalAssets` calls targeting [targetGroupIdHex]. */
    val localAssetProbeCompletions = AtomicInteger(0)

    /**
     * Delegates to real `libmarmotkit.so` `attachmentLocalAssets`, records probe completion, and mirrors MDK's
     * `HandoffSource::find` unparseable-descriptor verdict (`UNRECOGNIZED` + empty `declaredMediaType`) on the target
     * locator-less slot while preserving the real native sniffed kind, openClass, opaque reference, and byte count.
     */
    override suspend fun attachmentLocalAssets(
        accountRef: String,
        groupIdHex: String,
        targets: List<AttachmentLocalTargetFfi>,
    ): List<AttachmentLocalAssetFfi> {
        val raw = delegate.attachmentLocalAssets(accountRef, groupIdHex, targets)
        if (!groupIdHex.equals(targetGroupIdHex, ignoreCase = true)) return raw
        localAssetProbeCompletions.incrementAndGet()
        return raw.zip(targets) { asset, target ->
            val verification = asset.verification
            val isTarget = target.messageIdHex.equals(targetMessageIdHex, ignoreCase = true)
            if (isTarget && asset.reference != null && verification != null) {
                asset.copy(
                    verification =
                        verification.copy(
                            declaredMediaType = "",
                            declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
                        ),
                )
            } else {
                asset
            }
        }
    }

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
        count: UInt,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = rewriteSnapshot(delegate.page(revision, direction, count, timeoutMs))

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

/** Isolated in-memory pending-forward store so tests never write to process-wide encrypted storage. */
internal class InMemoryPendingForwardRequestStore : PendingForwardRequestStore {
    @Volatile
    private var current: PendingForwardRequest? = null

    /** Stores [request] in memory. */
    override fun save(request: PendingForwardRequest): Boolean {
        current = request
        return true
    }

    /** Returns the currently stored request, if any. */
    override fun load(): PendingForwardRequest? = current

    /** Clears the stored request only when its id matches [requestId]. */
    override fun remove(requestId: String) {
        if (current?.requestId == requestId) current = null
    }

    /** Clears any stored request unconditionally. */
    override fun clear() {
        current = null
    }
}

/** Tracks live fixture owners immediately upon construction so failure paths never leak subscriptions or hosts. */
internal class FixtureTeardownHandle {
    val mounted = mutableStateOf(true)
    var appState: WhiteNoiseAppState? = null
    var chatsController: ChatsController? = null
    var chatsBindJob: Job? = null
    var controller: ConversationController? = null

    /** Captures live chat windows, clears controllers, and cancels all fixture scopes on the Main dispatcher. */
    suspend fun cancelOwnersOnMain(): ChatListWindowSet? =
        withContext(Dispatchers.Main.immediate) {
            val windows = chatsController?.chatListWindows
            chatsBindJob?.cancel()
            chatsController?.onCleared()
            appState?.attachChatsController(null)
            controller?.onCleared()
            appState?.mutationsScope?.cancel()
            appState?.profileScope?.cancel()
            windows
        }

    /** Awaits completion of all cancelled fixture jobs and native chat-list window release. */
    suspend fun awaitRetirement(chatWindows: ChatListWindowSet?) {
        val recomputeJob =
            chatsController
                ?.recomputeScope
                ?.coroutineContext
                ?.get(Job)
        val controllerJob =
            controller
                ?.controllerScope
                ?.coroutineContext
                ?.get(Job)
        val mutationsJob =
            appState
                ?.mutationsScope
                ?.coroutineContext
                ?.get(Job)
        val profileJob =
            appState
                ?.profileScope
                ?.coroutineContext
                ?.get(Job)
        chatsBindJob?.join()
        recomputeJob?.join()
        controllerJob?.join()
        mutationsJob?.join()
        profileJob?.join()
        chatWindows?.awaitReleased()
    }
}

/** Keeps generated fixture credentials out of the Android platform keychain. */
internal class FixtureMemorySecretStore : SecretStore {
    private val keys = mutableMapOf<Pair<String, String>, String>()

    /** Checks whether this fixture stored a key for [label]. */
    @Synchronized
    override fun hasSecretForLabel(label: String): Boolean = keys.keys.any { it.first == label }

    /** Checks whether this fixture stored a key for [accountIdHex]. */
    @Synchronized
    override fun hasSecretForAccountId(accountIdHex: String): Boolean = keys.keys.any { it.second == accountIdHex }

    /** Stores [secretKeyHex] in memory for ([label], [accountIdHex]). */
    @Synchronized
    override fun writeSecret(
        label: String,
        accountIdHex: String,
        secretKeyHex: String,
    ) {
        keys[label to accountIdHex] = secretKeyHex
    }

    /** Loads the in-memory secret for ([label], [accountIdHex]). */
    @Synchronized
    override fun loadSecret(
        label: String,
        accountIdHex: String,
    ): String =
        keys[label to accountIdHex]
            ?: throw MarmotKitException.SecretNotFound("Generated fixture credential missing")

    /** Removes the in-memory secret for ([label], [accountIdHex]). */
    @Synchronized
    override fun removeSecret(
        label: String,
        accountIdHex: String,
    ) {
        keys.remove(label to accountIdHex)
    }
}

/** Starts an isolated loopback Nostr relay, Blossom server, and Marmot runtime for [block]. */
internal fun runWithLoopbackMediaRuntime(
    root: File,
    block: (List<String>, LoopbackBlossomServer, Marmot) -> Unit,
) {
    LoopbackNostrRelay().use { relay ->
        LoopbackBlossomServer().use { blossom ->
            val relays = listOf(relay.url)
            val options =
                MarmotOptions(
                    deployment =
                        marmotDeploymentWhiteNoise().copy(
                            newGroupMediaEndpoints = listOf(blossom.baseUrl),
                        ),
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    secretStore = FixtureMemorySecretStore(),
                    attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                )
            Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                block(relays, blossom, marmot)
            }
        }
    }
}

/** Reads the uploaded message's persisted `imeta` tag, proves it had a locator, and parses its stripped form. */
internal fun extractLocatorlessImetaRejection(
    marmot: Marmot,
    accountLabel: String,
    sourceGroup: String,
    sentMessageId: String,
): Pair<MessageTagFfi, MediaAttachmentRejectionFfi> {
    val rawRow =
        marmot
            .timelineMessages(
                accountLabel,
                TimelineMessageQueryFfi.page(
                    groupIdHex = sourceGroup,
                    search = null,
                    before = null,
                    beforeMessageId = null,
                    after = null,
                    afterMessageId = null,
                    limit = 20u,
                ),
            ).messages
            .first { it.messageIdHex.equals(sentMessageId, ignoreCase = true) }
    val sourceEpoch = rawRow.sourceEpoch ?: 1uL
    val persistedTags = requireNotNull(marmot.timelineRowTags(accountLabel, sourceGroup, sentMessageId))
    val originalImeta = persistedTags.first { it.values.firstOrNull() == "imeta" }
    val parsedOriginal = parseMediaImetaTag(originalImeta, sourceEpoch)
    assertTrue("persisted imeta must carry a locator before stripping", parsedOriginal.locators.isNotEmpty())
    val strippedTag = stripLocatorsFromImeta(originalImeta)
    assertTrue(
        "stripping locators must remove at least one field",
        strippedTag.values.size < originalImeta.values.size,
    )
    val parsedRejection = parseLocatorlessImetaRejection(strippedTag, sourceEpoch)
    assertEquals(MediaAttachmentRejectionKindFfi.MISSING_FIELD, parsedRejection.kind)
    return strippedTag to parsedRejection
}
