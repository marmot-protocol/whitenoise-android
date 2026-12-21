package dev.ipf.whitenoise.android.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.SecretStore
import dev.ipf.marmotkit.TimelineMessageQueryFfi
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
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

internal const val PHASE_TIMEOUT_MS = 120_000L
internal const val UI_TIMEOUT_MS = 30_000L
internal const val ONE_PIXEL_PNG_BASE64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

/**
 * Read-only [MarmotInterface] observer used only in the negative test to wait until `MessageBubble`'s own live
 * `attachmentLocalAssets` probe completes before asserting `Forward` stays disabled. Never adapts any timeline row,
 * asset, or verification result.
 */
internal class ReadOnlyAttachmentProbeObserverMarmot(
    private val delegate: MarmotInterface,
    private val targetGroupIdHex: String,
) : MarmotInterface by delegate {
    /** Counts completed native `attachmentLocalAssets` calls targeting [targetGroupIdHex]. */
    val localAssetProbeCompletions = AtomicInteger(0)

    /** Delegates verbatim to [delegate] and records completion when targeting [targetGroupIdHex]. */
    override suspend fun attachmentLocalAssets(
        accountRef: String,
        groupIdHex: String,
        targets: List<AttachmentLocalTargetFfi>,
    ): List<AttachmentLocalAssetFfi> {
        val result = delegate.attachmentLocalAssets(accountRef, groupIdHex, targets)
        if (groupIdHex.equals(targetGroupIdHex, ignoreCase = true)) {
            localAssetProbeCompletions.incrementAndGet()
        }
        return result
    }
}

/** Captures the identifiers of a freshly seeded native database ready to reopen with stripped locators. */
internal data class NativeLocatorlessDatabaseSeed(
    val accountLabel: String,
    val accountIdHex: String,
    val sourceGroup: String,
    val destinationGroup: String,
    val sentMessageId: String,
    val sourceMessageId: String,
)

/**
 * Seeds a real account, source group, destination group, and retained PNG via packaged `libmarmotkit.so`, closes the
 * runtime cleanly, and strips the remote locator from the closed synthetic `session.sqlite` so the reopened unwrapped
 * `Marmot` natively projects a `Rejected(MISSING_FIELD)` timeline row paired with real retained bytes.
 */
@Suppress("LongParameterList")
internal suspend fun seedClosedNativeLocatorlessDatabase(
    root: File,
    relays: List<String>,
    blossom: LoopbackBlossomServer,
    secretStore: FixtureMemorySecretStore,
    pngBytes: ByteArray,
    createDestinationGroup: Boolean,
): NativeLocatorlessDatabaseSeed {
    lateinit var seed: NativeLocatorlessDatabaseSeed
    openLoopbackMediaMarmot(root, relays, blossom, secretStore).use { marmot ->
        try {
            marmot.start()
            val account = marmot.createIdentity(relays, relays)
            val sourceGroup = marmot.createGroup(account.label, "Source", emptyList(), null).requireCreatedGroupId()
            val destinationGroup =
                if (createDestinationGroup) {
                    marmot.createGroup(account.label, "Dest", emptyList(), null).requireCreatedGroupId()
                } else {
                    ""
                }
            val uploaded =
                marmot.uploadMedia(
                    account.label,
                    sourceGroup,
                    MediaUploadRequestFfi(
                        attachments =
                            listOf(
                                MediaUploadAttachmentRequestFfi(
                                    fileName = "legacy.png",
                                    mediaType = "image/png",
                                    plaintext = pngBytes,
                                    dim = "1x1",
                                    thumbhash = null,
                                ),
                            ),
                        caption = "Retained legacy",
                        send = true,
                        blossomServer = null,
                    ),
                )
            val sentMessageId = requireNotNull(uploaded.sent).messageIds.single()
            val sourceMessageId = awaitNativeRetainedSourceId(marmot, account.label, sourceGroup, sentMessageId)
            seed =
                NativeLocatorlessDatabaseSeed(
                    accountLabel = account.label,
                    accountIdHex = account.accountIdHex,
                    sourceGroup = sourceGroup,
                    destinationGroup = destinationGroup,
                    sentMessageId = sentMessageId,
                    sourceMessageId = sourceMessageId,
                )
        } finally {
            withContext(NonCancellable) { marmot.shutdownAndClose() }
        }
    }
    val secretKeyHex = secretStore.loadSecret(seed.accountLabel, seed.accountIdHex)
    RetainedSessionSqlCipherFixture.stripMessageLocators(
        root = root,
        accountLabel = seed.accountLabel,
        accountIdHex = seed.accountIdHex,
        secretKeyHex = secretKeyHex,
        groupIdHex = seed.sourceGroup,
        messageIdHex = seed.sentMessageId,
    )
    return seed
}

/** Polls native timeline and `attachmentLocalAssets` until [sentMessageId] has a confirmed retained native slot. */
private suspend fun awaitNativeRetainedSourceId(
    marmot: Marmot,
    accountLabel: String,
    sourceGroup: String,
    sentMessageId: String,
): String {
    while (true) {
        val row =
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
                .firstOrNull { it.messageIdHex.equals(sentMessageId, ignoreCase = true) }
        val sourceId = row?.sourceMessageIdHex
        if (sourceId != null) {
            val asset =
                marmot
                    .attachmentLocalAssets(
                        accountLabel,
                        sourceGroup,
                        listOf(AttachmentLocalTargetFfi(sentMessageId, sourceId, 0u)),
                    ).single()
            if (asset.reference != null) return sourceId
        }
        delay(50L)
    }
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

/** Keeps generated fixture credentials out of the Android platform keychain across close/reopen cycles. */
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

/** Opens a real packaged `Marmot` runtime configured against loopback [relays], [blossom], and [secretStore]. */
internal fun openLoopbackMediaMarmot(
    root: File,
    relays: List<String>,
    blossom: LoopbackBlossomServer,
    secretStore: FixtureMemorySecretStore,
): Marmot {
    val options =
        MarmotOptions(
            deployment =
                marmotDeploymentWhiteNoise().copy(
                    newGroupMediaEndpoints = listOf(blossom.baseUrl),
                ),
            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
            secretStore = secretStore,
            attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
        )
    return Marmot.newWithConfiguration(root.absolutePath, relays, options)
}

/** Runs [block] with an isolated loopback Nostr relay, Blossom server, and shared in-memory secret store. */
internal fun runWithLoopbackServers(block: (List<String>, LoopbackBlossomServer, FixtureMemorySecretStore) -> Unit) {
    LoopbackNostrRelay().use { relay ->
        LoopbackBlossomServer().use { blossom ->
            block(listOf(relay.url), blossom, FixtureMemorySecretStore())
        }
    }
}
