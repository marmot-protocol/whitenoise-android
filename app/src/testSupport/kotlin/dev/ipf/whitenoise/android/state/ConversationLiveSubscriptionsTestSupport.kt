@file:Suppress("MagicNumber", "TooManyFunctions") // One shared FFI fixture family; fixed schema/example values.

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Scriptable bounded-window subscription with observable lifecycle calls. */
@Suppress("LongParameterList") // Each optional input scripts a distinct native operation boundary.
internal class ScriptedConversationTimelineSubscription(
    private val snapshotPage: TimelinePageFfi?,
    private val backwardsPage: TimelinePageFfi = emptyTimelinePage(),
    private val forwardsPage: TimelinePageFfi = emptyTimelinePage(),
    /** Outcomes handed to successive backward pages; the configured window is used once it runs dry. */
    private val backwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
    /** Outcomes handed to successive forward pages; the configured window is used once it runs dry. */
    private val forwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
    /** Exact-message jump results handed to successive navigation attempts. */
    private val jumpOutcomes: MutableList<ConversationJumpOutcome> = mutableListOf(),
    /** Optional unmodeled jump failure used to verify the controller keeps loaded content. */
    private val jumpFailure: Throwable? = null,
    private val anchorPage: TimelinePageFfi? = null,
) : ConversationTimelineSubscriptionHandle {
    private val lifecycleEvents = CopyOnWriteArrayList<String>()
    private val windows = Channel<TimelinePageFfi>(Channel.UNLIMITED)
    private val anchorCalls = CopyOnWriteArrayList<String>()

    /** Holds a page reply while the receive loop commits an independently delivered replacement. */
    var beforeBackwardsReply: suspend () -> Unit = {}

    /** Holds a forward reply while the test checks the viewport before that page lands. */
    var beforeForwardsReply: suspend () -> Unit = {}

    /** Blocks the initial window read, which runs off the main thread, so a test can delay the first page. */
    @Volatile var beforeSnapshotReply: () -> Unit = {}

    /** Holds an anchor reply while its controller retires the visible window owner. */
    var beforeAnchorReply: suspend () -> Unit = {}

    /** Holds an exact-message window reply while the published page can still lay out. */
    var beforeJumpReply: suspend () -> Unit = {}

    /** The newest window a test installed, which a controller commits in place of the page it was handed. */
    @Volatile var installedWindow: InstalledConversationWindow? = null

    /** Returns [installedWindow], as a real window handle returns its newest installed replacement. */
    override fun latestInstalledWindow(): InstalledConversationWindow? = installedWindow

    /** Optional command outcomes, including a null native timeout/not-ready reply. */
    val anchorReplies = mutableListOf<TimelinePageFfi?>()

    /** Signals normal EOF without relying on a fixed sleep in lifecycle regressions. */
    val windowEndObserved = CompletableDeferred<Unit>()

    /** Observes controller settlement at the exact handle-close boundary. */
    var onClose: () -> Unit = {}

    /** Scripts a native cancellation failure after recording the call. */
    var onCancel: () -> Unit = {}

    val lifecycleEventOrder: List<String>
        get() = lifecycleEvents.toList()

    /** Native release calls in observation order, separate from read and command calls. */
    val releaseCallOrder: List<String>
        get() = lifecycleEvents.filter { it == "cancel" || it == "close" }

    val snapshotCallCount: Int
        get() = lifecycleEvents.count { it == "snapshot" }

    val nextWindowCallCount: Int
        get() = lifecycleEvents.count { it == "nextWindow" }

    val closeCallCount: Int
        get() = lifecycleEvents.count { it == "close" }

    /** Records and returns the configured initial authoritative window. */
    override fun snapshot(): TimelinePageFfi? {
        lifecycleEvents += "snapshot"
        beforeSnapshotReply()
        return snapshotPage
    }

    /** Suspends until a scripted complete window arrives or the stream ends. */
    override suspend fun nextWindow(): TimelinePageFfi? {
        lifecycleEvents += "nextWindow"
        return windows.receiveCatching().getOrNull().also { window ->
            if (window == null) windowEndObserved.complete(Unit)
        }
    }

    /** Ends live delivery so controller retry paths can be exercised. */
    fun endWindows() {
        windows.close()
    }

    /** Enqueues one authoritative live window for the controller pump. */
    fun emitWindow(page: TimelinePageFfi) {
        check(windows.trySend(page).isSuccess) { "timeline window channel is closed" }
    }

    val backwardsCallCount: Int
        get() = lifecycleEvents.count { it == "paginateBackwards" }

    val anchorReports: List<String>
        get() = anchorCalls.toList()

    val jumpCallCount: Int
        get() = lifecycleEvents.count { it == "jumpToMessage" }

    /** Returns the next scripted backward outcome, or the configured window once the script runs dry. */
    override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome {
        lifecycleEvents += "paginateBackwards"
        beforeBackwardsReply()
        return backwardsOutcomes.removeFirstOrNull() ?: Advanced(backwardsPage)
    }

    /** Records the row reported as the window anchor and leaves the window where it is. */
    override suspend fun setVisibleAnchor(messageIdHex: String): TimelinePageFfi? {
        lifecycleEvents += "setVisibleAnchor"
        anchorCalls += messageIdHex
        beforeAnchorReply()
        return if (anchorReplies.isEmpty()) anchorPage else anchorReplies.removeAt(0)
    }

    val forwardsCallCount: Int
        get() = lifecycleEvents.count { it == "paginateForwards" }

    /** Returns the next scripted forward outcome, or the configured window once the script runs dry. */
    override suspend fun paginateForwards(count: UInt): TimelinePageOutcome {
        lifecycleEvents += "paginateForwards"
        beforeForwardsReply()
        return forwardsOutcomes.removeFirstOrNull() ?: Advanced(forwardsPage)
    }

    /** Windows for successive returns to the latest; a null entry, or a dry script, is a native not-ready reply. */
    val latestReplies = mutableListOf<InstalledConversationWindow?>()

    /** Optional explicit outcomes for [returnToLatestOutcome], exercising retryable `NOT_READY`/`SUPERSEDED` paths. */
    val latestOutcomes = mutableListOf<TimelinePageOutcome>()

    val returnToLatestCallCount: Int
        get() = lifecycleEvents.count { it == "returnToLatest" }

    /** Holds a return to the latest, as a slow engine answer does, while the screen keeps drawing. */
    var beforeLatestReply: suspend () -> Unit = {}

    /** Installs the next scripted latest window or outcome, preserving retryable delay reasons when scripted. */
    override suspend fun returnToLatest(): TimelinePageOutcome {
        lifecycleEvents += "returnToLatest"
        beforeLatestReply()
        return if (latestOutcomes.isNotEmpty()) {
            latestOutcomes.removeFirst().also { outcome ->
                if (outcome is Advanced) {
                    latestReplies.removeFirstOrNull()?.let { installedWindow = it }
                }
            }
        } else {
            val latest = latestReplies.removeFirstOrNull()
            if (latest == null) {
                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TERMINAL, latestInstalledPage)
            } else {
                installedWindow = latest
                Advanced(latest.page)
            }
        }
    }

    /** Returns the next scripted exact-message jump result. */
    override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome {
        lifecycleEvents += "jumpToMessage"
        jumpFailure?.let { throw it }
        val outcome = jumpOutcomes.removeFirstOrNull() ?: ConversationJumpOutcome.Unsupported
        beforeJumpReply()
        return outcome
    }

    /** Records native cancellation before the handle can close. */
    override suspend fun cancel() {
        lifecycleEvents += "cancel"
        onCancel()
    }

    /** Records closure and unblocks any pending live-window read. */
    override fun close() {
        onClose()
        lifecycleEvents += "close"
        windows.close()
    }
}

/** Holds independent group-state delivery until its paired controller retires the handle. */
internal class ScriptedConversationGroupStateSubscription(
    private val group: AppGroupRecordFfi,
) : ConversationGroupStateSubscriptionHandle {
    private val closed = CompletableDeferred<Unit>()

    /** Exposes the fixed group snapshot before the independently held group stream. */
    override fun snapshot(): AppGroupRecordFfi = group

    /** Holds enrichment independently until the test or controller closes this handle. */
    override suspend fun next(): AppGroupRecordFfi? {
        closed.await()
        return null
    }

    /** Releases the pending group reader without producing an additional update. */
    override fun close() {
        closed.complete(Unit)
    }
}

/** Opens only the supplied timeline attempts and exposes accidental extra reopens. */
internal class ScriptedConversationLiveSubscriptions(
    timelineScripts: List<ScriptedConversationTimelineSubscription>,
    group: AppGroupRecordFfi,
) {
    private val timelineOpenIndex = AtomicInteger(0)

    val subscriptions: ConversationLiveSubscriptions =
        ConversationLiveSubscriptions(
            openTimeline = { _, _, _ ->
                val index = timelineOpenIndex.getAndIncrement()
                require(index < timelineScripts.size) {
                    "unexpected timeline subscription open index=$index"
                }
                timelineScripts[index]
            },
            openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
        )

    val timelineScripts: List<ScriptedConversationTimelineSubscription> = timelineScripts

    val timelineSubscriptionOpenCount: Int
        get() = timelineOpenIndex.get()
}

/** Builds an authoritative empty window with neither pagination direction available. */
internal fun emptyTimelinePage(): TimelinePageFfi =
    TimelinePageFfi(
        messages = emptyList(),
        hasMoreBefore = false,
        hasMoreAfter = false,
    )

/** Builds one complete bounded replacement from explicitly ordered fixture rows. */
internal fun timelinePage(vararg messages: TimelineMessageRecordFfi): TimelinePageFfi =
    TimelinePageFfi(
        messages = messages.toList(),
        hasMoreBefore = false,
        hasMoreAfter = false,
    )

/** Builds a received protocol row with stable ownership and no media or enrichment dependency. */
internal fun timelineRecord(
    messageId: String,
    timelineAt: ULong,
    plaintext: String = "body-$messageId",
): TimelineMessageRecordFfi =
    TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = messageId,
        sourceMessageIdHex = messageId,
        direction = "received",
        groupIdHex = ConversationTimelineTestIds.GROUP_ID,
        sender = ConversationTimelineTestIds.SENDER_ID,
        plaintext = plaintext,
        contentTokens = emptyMarkdown(),
        kind = 9uL,
        tags = emptyList(),
        timelineAt = timelineAt,
        receivedAt = timelineAt,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = emptyList(),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

/**
 * Builds an isolated live-subscription state with explicit conversation-account ownership. A test that answers native
 * calls passes its [marmotRuntime], and may give them a private [marmotIoDispatcher] so work other tests left blocked
 * on the shared IO pool cannot starve them. Share routing tests without native draft persistence can set
 * [inMemoryShareDrafts] to merge each inbound text into this state’s own draft store. Device tests that change
 * settings can pass [preferences] for a store separate from the installed app's preferences.
 */
internal fun conversationTimelineTestAppState(
    liveSubscriptions: ConversationLiveSubscriptions,
    recoveryDiagnostics: NotificationNetworkRecoveryDiagnostics = NotificationNetworkRecoveryDiagnostics(),
    accountRef: String = ConversationTimelineTestIds.ACCOUNT_REF,
    additionalAccounts: List<AccountSummaryFfi> = emptyList(),
    marmotRuntime: AppMarmotRuntime? = null,
    marmotIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    inMemoryShareDrafts: Boolean = false,
    preferences: SharedPreferences? = null,
): WhiteNoiseAppState {
    val drafts = DraftStore(ConversationTimelineTestDraftPersistence())
    return WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext<Context>(),
        draftStore = drafts,
        inboundShareTextStager = if (inMemoryShareDrafts) drafts::mergeText else null,
        accountIdHexResolver = { ref ->
            additionalAccounts.firstOrNull { it.label == ref }?.accountIdHex ?: ConversationTimelineTestIds.ACCOUNT_ID
        },
        accounts =
            listOf(
                AccountSummaryFfi(
                    label = accountRef,
                    accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                ),
            ) + additionalAccounts,
        activeAccountRef = accountRef,
        preferences = preferences,
        initialMarmotRuntime = marmotRuntime,
        marmotIoDispatcher = marmotIoDispatcher,
        notificationNetworkRecoveryDiagnostics = recoveryDiagnostics,
    ).also { state ->
        state.liveSubscriptionOverrides.conversation = liveSubscriptions
    }
}

/** Builds a stable consented conversation matching the disposable fixture account and group. */
internal fun conversationTimelineTestGroup(): AppGroupRecordFfi =
    AppGroupRecordFfi(
        groupIdHex = ConversationTimelineTestIds.GROUP_ID,
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        endpoint = "wss://relay.example",
        profilePresent = true,
        name = "Timeline group",
        description = "",
        admins = listOf(ConversationTimelineTestIds.ACCOUNT_ID),
        relays = emptyList(),
        nostrGroupIdHex = "04".repeat(32),
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia =
            AppGroupEncryptedMediaComponentFfi(
                componentId = 0x8008u,
                component = "marmot.group.encrypted-media.v1",
                required = true,
                version = EncryptedMediaVersionFfi.V1,
                mediaFormat = "encrypted-media-v1",
                allowedLocatorKinds = listOf("blossom-v1"),
                defaultBlobEndpoints =
                    listOf(
                        AppBlobEndpointFfi(
                            locatorKind = "blossom-v1",
                            baseUrl = "https://blossom.example",
                        ),
                    ),
            ),
        disappearingMessageSecs = 0uL,
        archived = false,
        pendingConfirmation = false,
        unrecoverable = false,
        selfMembership = SelfMembershipFfi.MEMBER,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = false,
        disbandRequest = null,
        disbanded = false,
        reinitialized = false,
        successorGroupIdHex = null,
        successorStatus = null,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )

/** Provides known membership so roster enrichment cannot become a transcript disclosure prerequisite. */
internal fun conversationTimelineMemberSnapshot(): GroupMemberSnapshot =
    GroupMemberSnapshot(
        listOf(
            AppGroupMemberRecordFfi(
                memberIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                account = ConversationTimelineTestIds.ACCOUNT_REF,
                local = true,
            ),
        ),
    )

/** Returns the independently releasable roster reply for the same known fixture members. */
internal fun conversationTimelineGroupRoster(): GroupRosterFfi =
    GroupRosterFfi(
        groupIdHex = ConversationTimelineTestIds.GROUP_ID,
        members =
            listOf(
                GroupMemberDetailsFfi(
                    memberIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                    account = ConversationTimelineTestIds.ACCOUNT_REF,
                    local = true,
                    isAdmin = true,
                    isSelf = true,
                    npub = "npub-self",
                    displayName = null,
                ),
            ),
        epoch = 0uL,
        rosterRevision = 0uL,
        selfMembership = SelfMembershipFfi.MEMBER,
        memberCount = 1u,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
    )

/** Builds the native preview for the background B message without changing its authoritative row. */
internal fun notifiedMessagePreview(): ChatListMessagePreviewFfi =
    ChatListMessagePreviewFfi(
        retentionSeconds = null,
        retentionExpiresAt = null,
        messageIdHex = ConversationTimelineTestIds.MESSAGE_B,
        sender = ConversationTimelineTestIds.SENDER_ID,
        senderDisplayName = "Peer",
        plaintext = "notified body",
        contentTokens = emptyMarkdown(),
        kind = 9uL,
        timelineAt = 2uL,
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        attachmentKind = null,
        attachmentCount = 0u,
        groupSystem = null,
        deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
        sticker = null,
    )

/** Builds the unread native chat-list projection used to correlate a notification with bounded content. */
internal fun notificationChatListRow(): ChatListRowFfi =
    ChatListRowFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        unreadMentionCount = 0uL,
        unreadMention = false,
        groupIdHex = ConversationTimelineTestIds.GROUP_ID,
        archived = false,
        pendingConfirmation = false,
        title = "Timeline group",
        groupName = "Timeline group",
        avatarUrl = null,
        avatar = null,
        lastMessage = notifiedMessagePreview(),
        unreadCount = 1uL,
        hasUnread = true,
        firstUnreadMessageIdHex = ConversationTimelineTestIds.MESSAGE_B,
        lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_A,
        lastReadTimelineAt = 1uL,
        conversationCreatedAt = 0uL,
        activitySortAt = 2uL,
        updatedAt = 2uL,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        manuallyMarkedUnread = false,
        conversationKind = ChatConversationKindFfi.GROUP,
        muted = false,
        mutedUntilMs = null,
        pinned = false,
        pinnedPosition = null,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
    )

/** Returns the bounded authoritative message keys without confusing them with presentation keys. */
internal fun timelineMessageIds(controller: ConversationController): List<String> =
    controller.timeline.map {
        it.record.messageIdHex
    }

/** Keeps markdown enrichment absent while timeline ownership and ordering are exercised. */
private fun emptyMarkdown(): MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        truncated = false,
        blocks = emptyList(),
        blankLinesBefore = ByteArray(0),
    )

/** Keeps fixture draft writes disposable and independent of the device app database. */
internal class ConversationTimelineTestDraftPersistence : DraftPersistence {
    /** Starts each fixture without a retained draft from another test. */
    override fun read(): Map<String, String> = emptyMap()

    /** Accepts editor writes without storing synthetic draft text on the device. */
    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

internal data class ConversationTimelineReconnectFixtures(
    val firstSubscription: ScriptedConversationTimelineSubscription,
    val replacementSubscription: ScriptedConversationTimelineSubscription,
    val scriptedSubscriptions: ScriptedConversationLiveSubscriptions,
)

/** Creates an initial A window and an A+B replacement with no subsequent live event required. */
internal fun conversationTimelineReconnectFixtures(): ConversationTimelineReconnectFixtures {
    val firstSubscription =
        ScriptedConversationTimelineSubscription(
            timelinePage(
                timelineRecord(
                    messageId = ConversationTimelineTestIds.MESSAGE_A,
                    timelineAt = 1uL,
                ),
            ),
        )
    val replacementSubscription =
        ScriptedConversationTimelineSubscription(
            timelinePage(
                timelineRecord(
                    messageId = ConversationTimelineTestIds.MESSAGE_A,
                    timelineAt = 1uL,
                ),
                timelineRecord(
                    messageId = ConversationTimelineTestIds.MESSAGE_B,
                    timelineAt = 2uL,
                    plaintext = "notified body",
                ),
            ),
        )
    return ConversationTimelineReconnectFixtures(
        firstSubscription = firstSubscription,
        replacementSubscription = replacementSubscription,
        scriptedSubscriptions =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(firstSubscription, replacementSubscription),
                group = conversationTimelineTestGroup(),
            ),
    )
}

internal typealias ScriptedTimelineSubscription = ScriptedConversationTimelineSubscription

/** Asserts the controller consumes the snapshot before awaiting its first live window. */
internal fun assertTimelineSubscriptionSnapshotBeforeFirstNextWindow(subscription: ScriptedTimelineSubscription) {
    assertEquals("expected exactly one snapshot read", 1, subscription.snapshotCallCount)
    assertTrue(
        "expected at least one nextWindow read, got ${subscription.nextWindowCallCount}",
        subscription.nextWindowCallCount >= 1,
    )
    val events = subscription.lifecycleEventOrder
    val snapshotIndex = events.indexOf("snapshot")
    val nextWindowIndex = events.indexOf("nextWindow")
    assertTrue(
        "snapshot must be consumed before the first nextWindow, got $events",
        snapshotIndex >= 0 && nextWindowIndex > snapshotIndex,
    )
}

internal object ConversationTimelineTestIds {
    const val ACCOUNT_REF = "alice"
    val ACCOUNT_ID = "aa".repeat(32)
    val GROUP_ID = "bb".repeat(32)
    val SENDER_ID = "cc".repeat(32)
    val MESSAGE_A = "d1".repeat(32)
    val MESSAGE_B = "d2".repeat(32)
}
