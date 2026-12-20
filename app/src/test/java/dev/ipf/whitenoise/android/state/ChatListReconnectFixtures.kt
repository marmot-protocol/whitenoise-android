package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.AutomaticStreamRetryCase
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.RestartingChatListSubscriptions
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.TerminatingChatListSubscription
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.awaitControlledChatList
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.presentedRow
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.testChatsController
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.windowSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Advances Robolectric frames and coroutine delays while waiting for a chat-list projection. */
internal fun awaitChatListCondition(condition: () -> Boolean) {
    repeat(250) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        if (condition()) return
        Thread.sleep(10)
    }
    throw AssertionError("Chat-list condition not met within 5 simulated seconds")
}

/** Waits up to five seconds of wall time for [opened] to count a window handle, then asserts one opened. */
internal fun awaitWindowHandleOpened(opened: AtomicInteger) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (opened.get() == 0 && System.nanoTime() < deadline) Thread.sleep(2)
    assertTrue("a window set must open before teardown", opened.get() > 0)
}

/**
 * Retired window sets close their handles on an IO cleanup job, after `close()` or `onCleared()` returns.
 * Waits up to five seconds for [closed] to reach [opened], then asserts the two counts are equal.
 */
internal fun assertWindowHandleCloses(
    message: String,
    opened: AtomicInteger,
    closed: AtomicInteger,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (closed.get() < opened.get() && System.nanoTime() < deadline) Thread.sleep(2)
    assertEquals(message, opened.get(), closed.get())
}

/** Builds an app state whose live chat-list sources are fully controlled by this test. */
internal fun chatListTestAppState(
    diagnostics: NotificationNetworkRecoveryDiagnostics,
    chatList: ChatListWindowHandle,
    chats: ChatsSubscriptionHandle,
): WhiteNoiseAppState =
    chatListTestAppState(
        diagnostics = diagnostics,
        liveSubscriptions =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, view ->
                    if (view == ChatListViewFfi.CHATS) chatList else TerminatingChatListSubscription(view)
                },
                openChats = { _, _ -> chats },
            ),
    )

/** Builds an app state with lifecycle-aware live sources and optional catch-up observation. */
internal fun chatListTestAppState(
    diagnostics: NotificationNetworkRecoveryDiagnostics,
    liveSubscriptions: ChatListLiveSubscriptions,
    marmotAccessObserver: (() -> Unit)? = null,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext<Context>(),
        draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
        accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
        accounts =
            listOf(
                StateRecords.accountSummary(
                    label = ConversationTimelineTestIds.ACCOUNT_REF,
                    accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                ),
            ),
        activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        notificationNetworkRecoveryDiagnostics = diagnostics,
        marmotAccessObserver = marmotAccessObserver,
    ).also { state ->
        state.liveSubscriptionOverrides.chatList = liveSubscriptions
    }

internal class ScriptedChatListSubscription(
    private val initialRows: List<ChatListRowFfi>,
    private val view: ChatListViewFfi = ChatListViewFfi.CHATS,
) : ChatListWindowHandle {
    constructor(initialRow: ChatListRowFfi) : this(listOf(initialRow))

    private val updates = Channel<ChatListWindowSnapshotFfi>(Channel.UNLIMITED)
    private var sequence = 0uL
    private var current = windowSnapshot(initialRows, sequence, view)
    var commandRows: List<ChatListRowFfi>? = null
    var beforeCommand: suspend () -> Unit = {}
    val nextUpdateStarted = CompletableDeferred<Unit>()

    @Volatile var closed = false

    /** Returns the local projection present before reconnect. */
    override fun snapshot(): ChatListWindowSnapshotFfi = current

    /** Waits for the test-controlled authoritative recovery replacement. */
    override suspend fun next(): ChatListWindowSnapshotFfi? {
        nextUpdateStarted.complete(Unit)
        return updates.receiveCatching().getOrNull()?.also { current = it }
    }

    /** Commands echo the installed replacement; the recovery test never pages. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ): ChatListWindowSnapshotFfi = command(sequence)

    /** Anchor reports echo the installed replacement. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ): ChatListWindowSnapshotFfi = command(sequence)

    /** Return-to-top echoes the installed replacement. */
    override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = command(sequence)

    private suspend fun command(sequence: ULong): ChatListWindowSnapshotFfi {
        check(!closed) { "destroyed window before command" }
        beforeCommand()
        check(!closed) { "destroyed window during command" }
        val rows = commandRows ?: return current
        current = windowSnapshot(rows, sequence + 1uL, view)
        this.sequence = current.sequence
        return current
    }

    /** Delivers one authoritative update without blocking the test thread. */
    fun emit(update: ChatListSubscriptionUpdateFfi) {
        val rows =
            when (update) {
                is ChatListSubscriptionUpdateFfi.Row -> listOf(update.row)
                is ChatListSubscriptionUpdateFfi.Snapshot -> update.rows
                is ChatListSubscriptionUpdateFfi.RemoveRow -> emptyList()
            }
        emitRows(rows)
    }

    /** Delivers a native frame with either a top or a retained viewport anchor. */
    fun emitRows(
        rows: List<ChatListRowFfi>,
        anchor: ChatListAnchorOutcomeFfi = ChatListAnchorOutcomeFfi.Top,
        hasMoreBefore: Boolean = false,
    ) {
        sequence += 1uL
        val update = windowSnapshot(rows, sequence, view).copy(anchor = anchor, hasMoreBefore = hasMoreBefore)
        check(updates.trySend(update).isSuccess)
    }

    /** Ends the scripted stream. */
    override fun close() {
        closed = true
        updates.close()
    }
}

/** Stable companion group subscription that lives until the controller closes it. */
internal class ScriptedChatsSubscription : ChatsSubscriptionHandle {
    private val closed = CompletableDeferred<Unit>()
    var closeCalls = 0
        private set
    var wasClosed = false
        private set

    /** Ends only this input, normally or with a fixture failure. */
    fun terminate(failed: Boolean) {
        if (failed) {
            closed.completeExceptionally(IllegalStateException("fixture stream failure"))
        } else {
            closed.complete(Unit)
        }
    }

    /** No group-state row is needed for the named chat-list fixture. */
    override fun snapshot(): List<AppGroupRecordFfi> = emptyList()

    /** Holds the paired stream open until teardown. */
    override suspend fun next(): AppGroupRecordFfi? {
        closed.await()
        return null
    }

    /** Releases the paired stream. */
    override fun close() {
        closeCalls += 1
        wasClosed = true
        closed.complete(Unit)
    }
}

/** Fixtures private to the chat-list reconnect integration tests. */
internal object ChatListReconnectFixtures {
    /** Runs only already-due main-thread work while waiting, so a debounced projection stays pending. */
    fun awaitWithoutAdvancingTime(condition: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Condition not met without advancing the main-thread clock")
    }

    /** Builds the controller used by lifecycle-only subscription tests. */
    fun testChatsController(appState: WhiteNoiseAppState): ChatsController =
        ChatsController(
            appState = appState,
            initialAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            memberSnapshotRetryDelay = { Long.MAX_VALUE },
            memberSnapshotLoader = { _, _ -> emptyList() },
        )

    /** Two successive complete windows with a keyed MDK row that can confirm or disprove a removal. */
    class DroppedChatSubscriptions(
        pinned: ChatListRowFfi,
        group: ChatListRowFfi,
        secondRows: List<ChatListRowFfi> = listOf(pinned, group),
    ) {
        val first = ScriptedChatListSubscription(listOf(pinned, group))
        val second = ScriptedChatListSubscription(secondRows)
        val archived = ScriptedChatListSubscription(emptyList(), ChatListViewFfi.ARCHIVED)
        val activeOpenCount = AtomicInteger()
        private val archivedOpenCount = AtomicInteger()

        @Volatile var pinnedProjection: ChatListRowFfi? = pinned

        @Volatile var groupProjection: ChatListRowFfi? = group
        var beforeKeyedLookup: (() -> Unit)? = null
        var suspendBeforeKeyedLookup: (suspend () -> Unit)? = null
        private val groupId = group.groupIdHex
        private val pinnedId = pinned.groupIdHex
        private val otherWindows = CopyOnWriteArrayList<TerminatingChatListSubscription>()
        private val groupStreams = CopyOnWriteArrayList<ScriptedChatsSubscription>()
        val liveSubscriptions =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, view ->
                    if (view == ChatListViewFfi.CHATS) {
                        if (activeOpenCount.getAndIncrement() == 0) first else second
                    } else if (view == ChatListViewFfi.ARCHIVED && archivedOpenCount.getAndIncrement() == 0) {
                        archived
                    } else {
                        TerminatingChatListSubscription(view).also(otherWindows::add)
                    }
                },
                openChats = { _, _ -> ScriptedChatsSubscription().also(groupStreams::add) },
                presentedRowByGroup = { _, id ->
                    beforeKeyedLookup?.invoke()
                    suspendBeforeKeyedLookup?.invoke()
                    when (id) {
                        pinnedId -> pinnedProjection?.let(::presentedRow)
                        groupId -> groupProjection?.let(::presentedRow)
                        else -> null
                    }
                },
            )

        fun closeAll() {
            first.close()
            second.close()
            archived.close()
            otherWindows.forEach(TerminatingChatListSubscription::close)
            groupStreams.forEach(ScriptedChatsSubscription::close)
        }
    }

    /** Factory that exposes each controller reopen as a separately terminable stream. */
    class RestartingChatListSubscriptions {
        private val chatListStreams = CopyOnWriteArrayList<TerminatingChatListSubscription>()
        private val chatStreams = CopyOnWriteArrayList<ScriptedChatsSubscription>()

        val liveSubscriptions =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, view ->
                    TerminatingChatListSubscription(view).also { stream ->
                        if (view == ChatListViewFfi.CHATS) chatListStreams.add(stream)
                    }
                },
                openChats = { _, _ ->
                    ScriptedChatsSubscription().also(chatStreams::add)
                },
            )

        /** Reports whether the numbered active-chats stream reached its consumer loop. */
        fun hasStarted(index: Int): Boolean = chatListStreams.getOrNull(index)?.nextUpdateStarted?.isCompleted == true

        /** Ends the numbered chat-list stream to force a controller reopen. */
        fun terminate(
            index: Int,
            failed: Boolean = false,
        ) {
            checkNotNull(chatListStreams.getOrNull(index)).terminate(failed)
        }

        /** Ends the paired group stream independently of its chat-list window. */
        fun terminateChats(
            index: Int,
            failed: Boolean = false,
        ) {
            checkNotNull(chatStreams.getOrNull(index)).terminate(failed)
        }

        val activeOpenCount: Int get() = chatListStreams.size

        /** Reports paired retirement before the controlled retry deadline is advanced. */
        fun retired(index: Int): Boolean =
            chatListStreams.getOrNull(index)?.wasClosed == true &&
                chatStreams.getOrNull(index)?.wasClosed == true

        /** Releases every stream created by this factory. */
        fun closeAll() {
            chatListStreams.forEach(TerminatingChatListSubscription::close)
            chatStreams.forEach(ScriptedChatsSubscription::close)
        }
    }

    /** Window whose termination is explicitly controlled by its test. */
    class TerminatingChatListSubscription(
        private val view: ChatListViewFfi = ChatListViewFfi.CHATS,
    ) : ChatListWindowHandle {
        private val terminated = CompletableDeferred<Unit>()
        var wasClosed = false
            private set
        val nextUpdateStarted = CompletableDeferred<Unit>()

        /** Returns the empty initial replacement for this handle. */
        override fun snapshot(): ChatListWindowSnapshotFfi = windowSnapshot(emptyList(), 0uL, view)

        /** Waits until the test ends this stream normally. */
        override suspend fun next(): ChatListWindowSnapshotFfi? {
            nextUpdateStarted.complete(Unit)
            terminated.await()
            return null
        }

        /** Commands echo the empty replacement. */
        override suspend fun page(
            sequence: ULong,
            direction: ChatListPageDirectionFfi,
            count: UInt,
        ): ChatListWindowSnapshotFfi = snapshot()

        /** Anchor reports echo the empty replacement. */
        override suspend fun setVisibleAnchor(
            sequence: ULong,
            groupIdHex: String,
        ): ChatListWindowSnapshotFfi = snapshot()

        /** Return-to-top echoes the empty replacement. */
        override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snapshot()

        /** Completes the stream normally. */
        fun terminate(failed: Boolean = false) {
            if (failed) {
                terminated.completeExceptionally(IllegalStateException("fixture stream failure"))
            } else {
                terminated.complete(Unit)
            }
        }

        /** Ends any pending wait during fixture teardown. */
        override fun close() {
            wasClosed = true
            terminate()
        }
    }

    /** Complete window replacement matching MarmotKit 0.10.0's chat-list window contract. */
    fun windowSnapshot(
        rows: List<ChatListRowFfi>,
        sequence: ULong,
        view: ChatListViewFfi = ChatListViewFfi.CHATS,
    ) = ChatListWindowSnapshotFfi(
        subscriptionGeneration = "test-generation",
        sequence = sequence,
        view = view,
        rows = rows.map(::presentedRow),
        hasMoreBefore = false,
        hasMoreAfter = false,
        anchor = ChatListAnchorOutcomeFfi.Top,
    )

    /** Pairs a chat row with deterministic selected title and avatar values. */
    fun presentedRow(row: ChatListRowFfi) =
        PresentedChatRowFfi(
            draftVersion = null,
            preview = emptyChatRowPreview(),
            actions = noChatRowActions(),
            row = row,
            avatarAsset = null,
            presentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal(row.title.ifBlank { "Chat" }),
                    avatar = SelectedAvatarFfi.Placeholder(row.groupIdHex, PresentationSourceFfi.GROUP_FALLBACK),
                    titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                    avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
        )

    /** Live-source fixture that fails its first chat-list open and holds the second open. */
    class FailFirstChatListSubscriptions {
        val openAttempts = AtomicInteger()
        private val stableChatList = TerminatingChatListSubscription()
        private val chatStreams = CopyOnWriteArrayList<ScriptedChatsSubscription>()

        val liveSubscriptions =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, view ->
                    if (view == ChatListViewFfi.CHATS && openAttempts.incrementAndGet() == 1) {
                        error("scripted initial open failure")
                    }
                    if (view == ChatListViewFfi.CHATS) stableChatList else TerminatingChatListSubscription(view)
                },
                openChats = { _, _ ->
                    ScriptedChatsSubscription().also(chatStreams::add)
                },
            )

        /** Reports whether the successful reopen reached its consumer loop. */
        fun hasStableStreamStarted(): Boolean = stableChatList.nextUpdateStarted.isCompleted

        /** Releases all successfully opened streams. */
        fun closeAll() {
            stableChatList.close()
            chatStreams.forEach(ScriptedChatsSubscription::close)
        }
    }

    enum class AutomaticStreamRetryCase { Window, Chats, Both }

    /** Exercises the actual paired controller loop with an explicitly advanced Android Main clock. */
    fun assertAutomaticStreamRetry(
        source: AutomaticStreamRetryCase,
        failed: Boolean,
    ) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        PerformanceDiagnostics.stop()
        assertTrue(PerformanceDiagnostics.start().active)
        val calls = AtomicInteger()
        val subscriptions = RestartingChatListSubscriptions()
        val appState =
            chatListTestAppState(
                diagnostics = testRecoveryDiagnostics(),
                liveSubscriptions = subscriptions.liveSubscriptions,
                marmotAccessObserver = { calls.incrementAndGet() },
            )
        val controller = testChatsController(appState)
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitControlledChatList { subscriptions.hasStarted(0) && calls.get() == 2 }
            val initialAttempt = controller.connectionState.sessionAttemptId
            if (source != AutomaticStreamRetryCase.Chats) subscriptions.terminate(0, failed)
            if (source != AutomaticStreamRetryCase.Window) subscriptions.terminateChats(0, failed)
            awaitControlledChatList {
                subscriptions.retired(0) &&
                    PerformanceDiagnostics.exportLines().any { "phase=connection_retry_wait " in it }
            }
            val retry = PerformanceDiagnostics.exportLines().single { "phase=connection_retry_wait " in it }
            assertTrue(retry.contains("duration_ms=$LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS"))
            assertEquals(1, subscriptions.activeOpenCount)
            mainLooper.idleFor(Duration.ofMillis(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS - 1))
            assertEquals("no retry before its declared deadline", 1, subscriptions.activeOpenCount)
            mainLooper.idleFor(Duration.ofMillis(1))
            awaitControlledChatList { subscriptions.hasStarted(1) }
            assertEquals("simultaneous input termination owns one reopen", 2, subscriptions.activeOpenCount)
            assertTrue(controller.connectionState.sessionAttemptId > initialAttempt)
            assertEquals("reopen cannot amplify account-wide catch-up", 2, calls.get())
            val boundaries =
                if (failed) {
                    listOf("connection_subscription_failed")
                } else {
                    listOf("connection_chat_list_completed", "connection_chats_completed")
                }
            assertTrue(PerformanceDiagnostics.exportLines().any { line -> boundaries.any { "phase=$it " in line } })
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            mainLooper.idle()
            PerformanceDiagnostics.stop()
        }
    }

    /** Waits for an external IO event while advancing only ready jobs, never guessing a sleep or retry duration. */
    fun awaitControlledChatList(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.yield()
        }
        error("controlled chat-list event did not arrive")
    }
}
