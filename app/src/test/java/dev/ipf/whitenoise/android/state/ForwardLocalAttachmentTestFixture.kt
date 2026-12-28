@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationHeaderFfi
import dev.ipf.marmotkit.ConversationMessageFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscription
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.share.applyLocalDirectChat
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** Unchanged native attachment history version stub for unit tests. */
internal class ForwardTestAttachmentVersion : AttachmentHistoryVersion(NoPointer) {
    override fun changeSince(previous: AttachmentHistoryVersion) = AttachmentHistoryChangeFfi.UNCHANGED

    override fun close() = Unit
}

/** Allocates a native handle stub without running UniFFI's native cleaner constructor. */
@Suppress("UNCHECKED_CAST")
private fun <T> allocateNativeStub(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    return unsafeClass
        .getMethod("allocateInstance", Class::class.java)
        .invoke(field.get(null), type) as T
}

private val TEST_VERSION_CLASS = ForwardTestAttachmentVersion::class.java

/** Allocates a [ForwardTestAttachmentVersion] without running UniFFI's native cleaner constructor. */
internal fun allocateForwardTestAttachmentVersion(): AttachmentHistoryVersion = allocateNativeStub(TEST_VERSION_CLASS)

/** Observable [MessageDraftRevisionFfi] stub tracking explicit snapshot disposal in off-window lookup tests. */
internal class ForwardTestDraftRevision : MessageDraftRevisionFfi(NoPointer) {
    lateinit var destroyCount: AtomicInteger

    /** Records explicit disposal through `ConversationWindowSnapshotFfi.destroy()`. */
    override fun destroy() {
        destroyCount.incrementAndGet()
    }

    /** Delegates [close] to [destroy] for consistency with UniFFI's generated binding. */
    override fun close() {
        destroy()
    }
}

/** One-message [ConversationWindowSubscription] stub serving a scripted snapshot for off-window lookup tests. */
internal class ForwardTestMessageWindow : ConversationWindowSubscription(NoPointer) {
    @Volatile var scriptedSnapshot: ConversationWindowSnapshotFfi? = null
    lateinit var cancelCount: AtomicInteger
    lateinit var closeCount: AtomicInteger
    lateinit var draftRevision: ForwardTestDraftRevision

    /** When set, [snapshot] throws it, as an opened window that cannot be read does. */
    @Volatile var snapshotFailure: MarmotKitException? = null

    /** Returns the scripted single-message snapshot, or throws [snapshotFailure]. */
    override fun snapshot(): ConversationWindowSnapshotFfi? = snapshotFailure?.let { throw it } ?: scriptedSnapshot

    /** Records explicit subscription cancellation. */
    override suspend fun cancel() {
        cancelCount.incrementAndGet()
    }

    /** Records explicit subscription close. */
    override fun close() {
        closeCount.incrementAndGet()
    }
}

/** Allocates a [ForwardTestMessageWindow] returning [record] (or throws when null to match MDK absence). */
internal fun allocateForwardTestMessageWindow(
    record: TimelineMessageRecordFfi?,
    onAllocated: ((ForwardTestMessageWindow) -> Unit)? = null,
): ConversationWindowSubscription {
    if (record == null) throw MarmotKitException.ConversationWindowMessageNotRetained()
    val revision =
        allocateNativeStub(ForwardTestDraftRevision::class.java).apply {
            destroyCount = AtomicInteger(0)
        }
    return allocateNativeStub(ForwardTestMessageWindow::class.java).apply {
        cancelCount = AtomicInteger(0)
        closeCount = AtomicInteger(0)
        draftRevision = revision
        scriptedSnapshot = forwardTestWindowSnapshot(record, revision)
        onAllocated?.invoke(this)
    }
}

/** Builds a minimal [ConversationHeaderFfi] for off-window lookup tests. */
private fun forwardTestWindowHeader(): ConversationHeaderFfi =
    ConversationHeaderFfi(
        selected =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal("Chat"),
                avatar = SelectedAvatarFfi.Placeholder("group", PresentationSourceFfi.GROUP_FALLBACK),
                titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                peerId = null,
                resolution = PresentationResolutionFfi.FALLBACK,
            ),
        memberCount = 2uL,
        archived = false,
        epoch = 1uL,
        lifecycle = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        unrecoverable = false,
        avatarAsset = null,
        capabilities =
            ConversationCapabilitiesFfi(
                participation = ConversationParticipationFfi.ACTIVE,
                isSelfAdmin = false,
                isLastAdmin = false,
                canSend = true,
                canInvite = false,
                canEditGroup = false,
                canLeave = true,
                requiresSelfDemoteBeforeLeave = false,
                canCancelLeave = false,
                canEnableDisbanding = false,
                canDisband = false,
            ),
    )

/** Builds a minimal [ConversationWindowSnapshotFfi] wrapping [record] for off-window lookup tests. */
private fun forwardTestWindowSnapshot(
    record: TimelineMessageRecordFfi,
    draftRevision: ForwardTestDraftRevision,
): ConversationWindowSnapshotFfi =
    ConversationWindowSnapshotFfi(
        revision = ConversationWindowRevisionFfi("gen", 1uL),
        header = forwardTestWindowHeader(),
        messages =
            listOf(
                ConversationMessageFfi(
                    timeline = record,
                    references =
                        ConversationMessageReferencesFfi(
                            messageIdHex = record.messageIdHex,
                            sender = record.sender,
                            replyAuthor = null,
                            mentions = emptyList(),
                            mentionsTruncated = false,
                            mentionsViewer = false,
                            replyMentions = emptyList(),
                            replyMentionsTruncated = false,
                            system = null,
                            reactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL),
                        ),
                ),
            ),
        identities = emptyList(),
        readState =
            ConversationOpenReadStateFfi(
                initialized = true,
                lastReadMessageIdHex = null,
                lastReadTimelineAt = null,
                manuallyMarkedUnread = false,
                unreadCount = 0uL,
                unreadMentionCount = 0uL,
                firstUnreadMessageIdHex = null,
            ),
        draft = SelectedMessageDraftFfi(draftRevision, null),
        pendingConfirmation = false,
        anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 0u),
        hasMoreBefore = false,
        hasMoreAfter = false,
    )

internal val FORWARD_TEST_MEDIA_ID = "b4".repeat(32)
internal val FORWARD_TEST_SOURCE_MEDIA_ID = "c5".repeat(32)
internal val FORWARD_TEST_LOCATORLESS_PHOTO =
    MediaAttachmentReferenceFfi(
        locators = emptyList(),
        ciphertextSha256 = "e1".repeat(32),
        plaintextSha256 = "e2".repeat(32),
        nonceHex = "e3".repeat(12),
        fileName = "photo.png",
        mediaType = "image/png",
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

/** Holds references to the three mounted production forward surfaces under test. */
internal class MountedForwardSurfaces(
    val selectedMessages: androidx.compose.runtime.snapshots.SnapshotStateMap<String, BatchMessageSelection>,
    val viewerPage: MediaViewerPage,
    val viewerEligibility: MutableState<ForwardEligibility?> = mutableStateOf(null),
    val pendingRemovedIds: MutableState<Set<String>> = mutableStateOf(emptySet()),
    val viewerOpen: MutableState<Boolean> = mutableStateOf(true),
    val batchActionStates: ConversationBatchActionStates = ConversationBatchActionStates(),
    var bubbleAvailability: MessageBubbleForwardAvailability? = null,
    var viewerActions: MediaViewerForwardActions? = null,
)

/** Mounts bubble forward availability, viewer actions, and batch selection observer over [conversation]. */
internal fun ComposeContentTestRule.mountForwardFixture(conversation: ConversationController): MountedForwardSurfaces {
    val mediaItem = conversation.timeline.single { it.record.messageIdHex == FORWARD_TEST_MEDIA_ID }
    val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
    val mounted =
        MountedForwardSurfaces(
            selectedMessages = mutableStateMapOf(),
            viewerPage =
                MediaViewerPage(
                    messageIdHex = FORWARD_TEST_MEDIA_ID,
                    attachmentIndex = 0,
                    reference = FORWARD_TEST_LOCATORLESS_PHOTO,
                    mine = false,
                    sender = mediaItem.record.sender,
                    recordedAt = mediaItem.record.recordedAt,
                    groupIdHex = conversation.group.groupIdHex,
                ),
        )
    setContent {
        mounted.bubbleAvailability =
            rememberMessageBubbleForwardAvailability(
                item = mediaItem,
                editState = null,
                deleted = false,
                invalidated = false,
                persistedFailure = false,
                attachments = attachments,
                controller = conversation,
                appState = conversation.appState,
            )
        val actions = rememberMediaViewerForwardActions(conversation, conversation.appState)
        mounted.viewerActions = actions
        if (mounted.viewerOpen.value) {
            mounted.viewerEligibility.value = actions.eligibility(mounted.viewerPage)
        }
        val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
        val selectable =
            projectSelectableMessages(conversation.timeline, conversation, eligibilityNowSeconds = 10uL)
        val index = ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable))
        val removed = mounted.pendingRemovedIds.value
        val edits = conversation.editsByTarget
        LaunchedEffect(conversation, removed, edits) {
            observeBatchSelectionCache(
                controller = conversation,
                selectedMessages = mounted.selectedMessages,
                timeline = index,
                pendingTimelineRemovedMessageIds = removed,
                eligibilityNowSeconds = 10uL,
                mediaCacheRevisionState = revisionState,
                actionStates = mounted.batchActionStates,
            )
        }
    }
    return mounted
}

private val trackedForwardTestTempDirs = ConcurrentHashMap<ConversationController, File>()

/** Deletes the temporary disk-cache directory allocated for [controller]. */
internal fun cleanupForwardProbeTempDir(controller: ConversationController) {
    trackedForwardTestTempDirs.remove(controller)?.let { dir -> runCatching { dir.deleteRecursively() } }
}

/** Deletes all remaining temporary disk-cache directories allocated by [createForwardLocalProbeController]. */
internal fun cleanupForwardProbeTempDirs() {
    trackedForwardTestTempDirs.keys.toList().forEach(::cleanupForwardProbeTempDir)
}

/**
 * Creates a conversation controller backed by a clean disk cache and a proxy MarmotInterface. Without
 * [onOpenMessageWindow], MDK's one-message lookup serves the chat's own rows, which Confirm asks about for every
 * captured text (#6383), and any other id fails as an unexpected lookup.
 */
@Suppress("LongParameterList")
internal fun createForwardLocalProbeController(
    controllers: MutableList<ConversationController>,
    allMethods: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    sourceMessageIdHex: String? = null,
    extraRecords: List<TimelineMessageRecordFfi> = emptyList(),
    overrideRecords: List<TimelineMessageRecordFfi>? = null,
    overrideMarmot: MarmotInterface? = null,
    onOpenMessageWindow: ((String) -> TimelineMessageRecordFfi?)? = null,
    onWindowAllocated: ((ForwardTestMessageWindow) -> Unit)? = null,
    onAttachmentHistoryPage: (() -> AttachmentPageReadFfi)? = null,
    onLocalAssets: suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>,
): ConversationController {
    val group = conversationTimelineTestGroup()
    val allRecords =
        overrideRecords ?: run {
            val base = timelineRecord(FORWARD_TEST_MEDIA_ID, 2uL, plaintext = "")
            val mediaRecord =
                base.copy(
                    media = MessageAttachments.acceptedOutcomes(listOf(FORWARD_TEST_LOCATORLESS_PHOTO)),
                    sourceEpoch = FORWARD_TEST_LOCATORLESS_PHOTO.sourceEpoch,
                    sourceMessageIdHex = sourceMessageIdHex ?: base.sourceMessageIdHex,
                )
            listOf(mediaRecord) + extraRecords
        }
    val subscription = ScriptedConversationTimelineSubscription(timelinePage(*allRecords.toTypedArray()))
    val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
    val appState = conversationTimelineTestAppState(scripted.subscriptions)
    val tempDir = Files.createTempDirectory("forward-local-probe").toFile()
    tempDir.deleteOnExit()
    val disk =
        DiskByteCache(
            tempDir,
            maxBytes = 1024 * 1024,
            keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 9 }, "AES") },
        )
    WhiteNoiseAppState::class.java
        .getDeclaredField("diskMediaCache")
        .apply { isAccessible = true }
        .set(appState, disk)
    val boundary =
        overrideMarmot ?: buildForwardProbeMarmotBoundary(
            allMethods,
            onOpenMessageWindow ?: { id ->
                allRecords.firstOrNull { it.messageIdHex == id } ?: error("Unexpected openConversationWindow($id)")
            },
            onWindowAllocated,
            onAttachmentHistoryPage,
            onLocalAssets,
        )
    WhiteNoiseAppState::class.java
        .getDeclaredField("marmotRuntime")
        .apply { isAccessible = true }
        .set(appState, AppMarmotRuntime("forward-local-probe-test", boundary))
    val created =
        ConversationController(
            appState = appState,
            initialGroup = group,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        )
    trackedForwardTestTempDirs[created] = tempDir
    controllers += created
    awaitConversationCondition { created.timeline.size == allRecords.size }
    return created
}

/** Delegating [MarmotInterface] wrapper so checked [MarmotKitException] throws bypass Java proxy wrapping. */
private class ForwardProbeMarmotInterface(
    private val delegate: MarmotInterface,
    private val allMethods: CopyOnWriteArrayList<String>,
    private val onOpenMessageWindow: ((String) -> TimelineMessageRecordFfi?)?,
    private val onWindowAllocated: ((ForwardTestMessageWindow) -> Unit)?,
) : MarmotInterface by delegate {
    /** Serves scripted off-window records or throws [MarmotKitException.ConversationWindowMessageNotRetained]. */
    @Suppress("LongParameterList")
    override suspend fun openConversationWindow(
        accountRef: String,
        groupIdHex: String,
        mode: ConversationOpenModeFfi,
        messageIdHex: String?,
        initialRows: UInt?,
        timeoutMs: UInt,
    ): ConversationWindowSubscription {
        allMethods += "openConversationWindow"
        val resolver = onOpenMessageWindow ?: error("Unexpected openConversationWindow($messageIdHex)")
        return allocateForwardTestMessageWindow(messageIdHex?.let(resolver), onWindowAllocated)
    }
}

private fun buildForwardProbeMarmotBoundary(
    allMethods: CopyOnWriteArrayList<String>,
    onOpenMessageWindow: ((String) -> TimelineMessageRecordFfi?)?,
    onWindowAllocated: ((ForwardTestMessageWindow) -> Unit)?,
    onAttachmentHistoryPage: (() -> AttachmentPageReadFfi)?,
    onLocalAssets: suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>,
): MarmotInterface {
    val proxy =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            val name = method.name.substringBefore('-')
            allMethods += name
            when (name) {
                "displayName" -> "Fixture"
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentHistoryVersion" -> allocateForwardTestAttachmentVersion()
                "attachmentHistoryPage" ->
                    onAttachmentHistoryPage?.invoke() ?: error("Unexpected attachmentHistoryPage")
                "attachmentLocalAssets" -> {
                    @Suppress("UNCHECKED_CAST")
                    val targets = args[2] as List<AttachmentLocalTargetFfi>
                    runBlocking { onLocalAssets(targets) }
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface
    return ForwardProbeMarmotInterface(proxy, allMethods, onOpenMessageWindow, onWindowAllocated)
}

/** Advances [appState]'s runtime generation counter as occurs when the Marmot runtime is replaced. */
internal fun bumpForwardTestRuntimeGeneration(appState: WhiteNoiseAppState) {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
    field.isAccessible = true
    val state = field.get(appState) as androidx.compose.runtime.MutableIntState
    state.intValue += 1
}

/** Minimal in-memory [PendingForwardRequestStore] shared across forward local-attachment regression tests. */
internal class ForwardTestPendingStore : PendingForwardRequestStore {
    @Volatile var current: PendingForwardRequest? = null

    /** Stores [request] as the active pending forward request. */
    override fun save(request: PendingForwardRequest): Boolean = true.also { current = request }

    /** Returns the currently stored pending forward request. */
    override fun load(): PendingForwardRequest? = current

    /** Clears the stored request when its id matches [requestId]. */
    override fun remove(requestId: String) {
        if (current?.requestId == requestId) current = null
    }

    /** Clears the stored request unconditionally. */
    override fun clear() {
        current = null
    }

    companion object {
        /** Installs a main-immediate [ForwardTestPendingStore] on [conversation]. */
        fun install(conversation: ConversationController): ForwardTestPendingStore =
            ForwardTestPendingStore().also { store ->
                conversation.appState.forwardRequestPersistence.override(
                    SerializedPendingForwardRequestStore(store, ioDispatcher = Dispatchers.Main.immediate),
                )
            }

        /** Builds a Blossom locator-backed photo reference for off-window tests. */
        fun locatorPhoto(url: String): MediaAttachmentReferenceFfi =
            FORWARD_TEST_LOCATORLESS_PHOTO.copy(locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = url)))

        /** Builds a timeline record carrying one accepted media reference and optional caption. */
        fun mediaRecord(
            id: String,
            timestamp: ULong,
            reference: MediaAttachmentReferenceFfi,
            plaintext: String = "",
        ): TimelineMessageRecordFfi =
            timelineRecord(id, timestamp, plaintext = plaintext).copy(
                tags = listOf(MessageTagFfi(listOf("imeta"))),
                media = MessageAttachments.acceptedOutcomes(listOf(reference)),
                sourceEpoch = reference.sourceEpoch,
            )

        /** Builds a two-slot locator-less album timeline record. */
        fun albumRecord(
            id: String,
            ref0: MediaAttachmentReferenceFfi,
            ref1: MediaAttachmentReferenceFfi,
        ): TimelineMessageRecordFfi =
            timelineRecord(id, 3uL, plaintext = "").copy(
                tags = listOf(MessageTagFfi(listOf("imeta")), MessageTagFfi(listOf("imeta"))),
                media = MessageAttachments.acceptedOutcomes(listOf(ref0, ref1)),
                sourceEpoch = ref0.sourceEpoch,
            )

        /** Builds a pending forward request pre-targeted at [groupId]. */
        fun pendingRequest(
            requestId: String,
            conversation: ConversationController,
            payloads: List<ForwardMessagePayload>,
            groupId: String,
        ): PendingForwardRequest =
            PendingForwardRequest(
                requestId = requestId,
                sourceAccountRef = requireNotNull(conversation.boundAccountRef),
                originGroupIdHex = conversation.group.groupIdHex,
                payloads = payloads,
                destinationAccountRef = requireNotNull(conversation.boundAccountRef),
                selectedGroupIds = listOf(groupId),
            )

        /** Attaches a destination [ChatsController] populated with [groupIds] and records it in [chatsControllers]. */
        fun attachDestinationChats(
            conversation: ConversationController,
            chatsControllers: MutableList<ChatsController>,
            groupIds: List<String>,
            isLoading: Boolean = false,
        ): ChatsController {
            val accountRef = requireNotNull(conversation.boundAccountRef)
            conversation.appState.liveSubscriptionOverrides.chatList = completeRetainedChatList()
            conversation.appState.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(revision = 0uL, users = emptyList()),
                accountRef,
            )
            val chats = ChatsController(conversation.appState, accountRef) { _, _ -> emptyList() }
            chats.isLoading = isLoading
            chats.updateChatListHostStarted(true)
            groupIds.forEachIndexed { idx, groupId ->
                chats.applyLocalDirectChat(groupId, ConversationTimelineTestIds.ACCOUNT_ID, "${22 + idx}".repeat(32))
            }
            conversation.appState.attachChatsController(chats)
            chatsControllers += chats
            return chats
        }
    }
}
