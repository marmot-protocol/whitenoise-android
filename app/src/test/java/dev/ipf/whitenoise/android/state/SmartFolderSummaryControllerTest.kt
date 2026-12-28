package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real [ChatsController] tests for pending-send summary demand gating, stopped-host deferral, and events (#5968). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SmartFolderSummaryControllerTest {
    /**
     * ProjectionUpdated refreshes pending sends only when a folder uses the field and the host is started;
     * updates while stopped defer cleanly until host resume.
     */
    @Test
    fun projectionUpdatedRespectsFolderDemandAndHostStartedState() {
        val pendingReads = AtomicInteger()
        val currentPending = AtomicReference(listOf("aa"))
        SummaryControllerFixture(
            readPendingSends = {
                pendingReads.incrementAndGet()
                currentPending.get()
            },
        ).use { fixture ->
            fixture.start()
            awaitSummaryCondition { fixture.controller.hasLoadedLocalSnapshot }
            // No saved pending-send folder yet: bind + ProjectionUpdated must not query folderPendingSends.
            fixture.emitProjectionUpdated()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertEquals(0, pendingReads.get())
            assertNull(fixture.appState.smartFolderAccountFacts(fixture.account).pendingSendGroupIds)

            // Save a Smart Folder using PENDING_SEND while the host is stopped: events must not read yet.
            fixture.savePendingSendFolder()
            fixture.controller.setChatListHostStarted(false)
            fixture.emitProjectionUpdated()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertEquals(0, pendingReads.get())

            // Resuming the host flushes the deferred summary refresh and hydrates pending sends.
            fixture.controller.setChatListHostStarted(true)
            awaitSummaryCondition {
                fixture.appState.smartFolderAccountFacts(fixture.account).pendingSendGroupIds == setOf("aa")
            }
            assertEquals(1, pendingReads.get())

            // While started, a subsequent ProjectionUpdated refreshes to the latest pending-send set.
            currentPending.set(listOf("bb"))
            fixture.emitProjectionUpdated()
            awaitSummaryCondition {
                fixture.appState.smartFolderAccountFacts(fixture.account).pendingSendGroupIds == setOf("bb")
            }
            assertEquals(2, pendingReads.get())
        }
    }
}

/** Real [ChatsController] bound to a synthetic account with injectable `folderPendingSends`. */
private class SummaryControllerFixture(
    readPendingSends: suspend (String) -> List<String>,
) : AutoCloseable {
    val account = "summary-controller-fixture"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val subscriptions =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, view -> SummaryFixtureWindow(view) },
            openChats = { _, _ -> SummaryFixtureGroups() },
            folderPendingSends = readPendingSends,
        )
    val appState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { "summary-controller-id" },
            accounts = listOf(AccountSummaryFfi(account, "summary-controller-id", true, false, false, true, false)),
            activeAccountRef = account,
        ).also { it.liveSubscriptionOverrides.chatList = subscriptions }
    val controller =
        ChatsController(appState, account, { Long.MAX_VALUE }) { _, _ -> emptyList() }
            .also { appState.attachChatsController(it) }

    /** Starts binding the controller to [account]. */
    fun start() {
        scope.launch { controller.bind(account) }
    }

    /** Creates a saved Smart Folder referencing [FolderField.PENDING_SEND] for [account]. */
    fun savePendingSendFolder() {
        val filter =
            SmartFolderCodec.encode(
                SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.PENDING_SEND))),
            )
        appState.chatFolderPreferences.commitFolderDraft(
            accountRef = account,
            folderId = null,
            name = "Pending",
            description = "",
            manualChatIds = emptySet(),
            rule = ChatFolderRule(smartFilter = filter),
        )
    }

    /** Delivers a runtime `ProjectionUpdated` event for [account]. */
    fun emitProjectionUpdated() {
        appState.refreshSmartFolderSummaryForEvent(
            MarmotEventFfi.ProjectionUpdated(
                RuntimeProjectionUpdateFfi(
                    accountIdHex = "summary-controller-id",
                    accountLabel = account,
                    update =
                        TimelineProjectionUpdateFfi(
                            groupIdHex = "aa",
                            messages = emptyList(),
                            changes = emptyList(),
                            chatListRow = null,
                            chatListTrigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
                        ),
                ),
            ),
        )
    }

    /** Detaches and clears the controller and its test scope. */
    override fun close() {
        appState.attachChatsController(null)
        controller.onCleared()
        scope.cancel()
    }
}

/** Empty chat-list window that stays live until closed. */
private class SummaryFixtureWindow(
    view: ChatListViewFfi,
) : ChatListWindowHandle {
    private val ended = CompletableDeferred<Unit>()
    private val frame =
        ChatListWindowSnapshotFfi(
            subscriptionGeneration = "summary-fixture",
            sequence = 0uL,
            view = view,
            rows = emptyList(),
            hasMoreBefore = false,
            hasMoreAfter = false,
            anchor = ChatListAnchorOutcomeFfi.Top,
        )

    /** Returns the empty initial snapshot. */
    override fun snapshot(): ChatListWindowSnapshotFfi = frame

    /** Suspends until closed. */
    override suspend fun next(): ChatListWindowSnapshotFfi? {
        ended.await()
        return null
    }

    /** Returns the empty snapshot unchanged. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ) = frame

    /** Returns the empty snapshot unchanged. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ) = frame

    /** Returns the empty snapshot unchanged. */
    override suspend fun returnToTop(sequence: ULong) = frame

    /** Ends the stream. */
    override fun close() {
        ended.complete(Unit)
    }
}

/** Empty group stream that stays live until closed. */
private class SummaryFixtureGroups : ChatsSubscriptionHandle {
    private val ended = CompletableDeferred<Unit>()

    /** Returns an empty group list. */
    override fun snapshot(): List<AppGroupRecordFfi> = emptyList()

    /** Suspends until closed. */
    override suspend fun next(): AppGroupRecordFfi? {
        ended.await()
        return null
    }

    /** Ends the stream. */
    override fun close() {
        ended.complete(Unit)
    }
}

/** Advances Android's main looper until [condition] holds. */
private fun awaitSummaryCondition(condition: () -> Boolean) {
    repeat(250) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (condition()) return
        Thread.sleep(10)
    }
    throw AssertionError("Smart folder summary condition did not hold")
}
