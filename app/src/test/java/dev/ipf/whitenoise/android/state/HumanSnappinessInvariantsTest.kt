package dev.ipf.whitenoise.android.state

import android.app.Application
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic startup, controller, and subscription concurrency invariants backing human-visible
 * latency reductions. Every concurrency check uses barriers rather than wall-clock sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class HumanSnappinessInvariantsTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Verifies external signer callbacks re-register concurrently across accounts before startup finishes. */
    @Test
    fun externalSignersRestoreConcurrentlyAcrossAccountsBeforeReady() =
        runBlocking {
            val bothResuming = CountDownLatch(2)
            val overlapped = AtomicBoolean(false)
            val sawReadyEarly = AtomicBoolean(false)
            val accounts =
                listOf(
                    AccountSummaryFfi("acct-1", "11".repeat(32), false, true, false, true, false),
                    AccountSummaryFfi("acct-2", "22".repeat(32), false, true, false, true, false),
                )
            lateinit var fixtureRef: NotificationBootstrapTestFixture
            NotificationBootstrapTestFixture(
                context = context,
                accounts = accounts,
                initialActiveAccountRef = "acct-1",
                emitStartupNotification = false,
                onNip46Resume = {
                    if (fixtureRef.appState.phase is AppPhase.Ready) sawReadyEarly.set(true)
                    bothResuming.countDown()
                    if (bothResuming.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                    false
                },
            ).use { fixture ->
                fixtureRef = fixture
                fixture.bootstrap()
                assertTrue("external signer resumes must run concurrently across accounts", overlapped.get())
                assertFalse(
                    "app must not publish Ready before external signers finish registering",
                    sawReadyEarly.get(),
                )
                assertTrue(
                    "app must publish Ready after bootstrap completes",
                    fixture.appState.phase is AppPhase.Ready,
                )
            }
        }

    /** Verifies account-switch preload overlaps avatar decode with member/profile reads. */
    @Test
    fun accountSwitchPreloadOverlapsAvatarsWithMemberReads() =
        runBlocking {
            val bothEntered = CountDownLatch(2)
            val overlapped = AtomicBoolean(false)
            val rows =
                (0 until 2).map { i ->
                    val gid = "%064x".format(i + 1)
                    val base = presentedRow(gid)
                    base.copy(
                        row = base.row.copy(groupName = "", title = ""),
                        avatarAsset =
                            AvatarAssetFfi(
                                target = gid,
                                reference = "avatar-$i",
                                availability = AvatarAvailabilityFfi.READY,
                                acquisition = AvatarAcquisitionStateFfi.IDLE,
                                contentRevision = (i + 1).toULong(),
                                byteCount = 64uL,
                            ),
                    )
                }
            NotificationBootstrapTestFixture(
                context = context,
                accounts =
                    listOf(
                        AccountSummaryFfi("acct-1", "11".repeat(32), true, false, false, true, false),
                        AccountSummaryFfi("acct-2", "22".repeat(32), true, false, false, true, false),
                    ),
                initialActiveAccountRef = "acct-1",
                emitStartupNotification = false,
                onPresentedRows = { rows },
                onReadAvatarAssets = { _, _ ->
                    bothEntered.countDown()
                    if (bothEntered.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                    emptyList()
                },
                onGroupMemberIdsPage = { ids ->
                    bothEntered.countDown()
                    if (bothEntered.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                    ids.map { AppGroupMemberIdsFfi(it, listOf("22".repeat(32), "99".repeat(32)), emptyList()) }
                },
                onUserProfile = { null },
            ).use { fixture ->
                fixture.bootstrap()
                val generation = fixture.appState.accountSwitchHandoff.beginRequest("acct-2")
                val plan =
                    accountSwitchPreloadPlan(
                        switchingAccounts = true,
                        activationStillWanted = true,
                        preloadPolicy = AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT,
                    )
                fixture.appState.loadAccountSwitchLocalSnapshot("acct-2", generation, plan)
                fixture.appState.accountSwitchHandoff.finishRequest(generation)
                assertTrue("avatar prewarm and member-id reads must overlap during account switch", overlapped.get())
            }
        }

    /** Verifies chat-list bind opens window and group-record streams concurrently. */
    @Test
    fun chatsControllerBindOpensStreamsConcurrently() =
        runBlocking {
            val bothOpened = CountDownLatch(2)
            val overlapped = AtomicBoolean(false)
            val keepOpen = CompletableDeferred<Unit>()
            val row = presentedRow(GROUP_A)
            val group = UiOtherFixtures.groupRecord(GROUP_A, "nostr-a")
            val appState =
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                )
            appState.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, view ->
                        withContext(Dispatchers.IO) {
                            bothOpened.countDown()
                            if (bothOpened.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                        }
                        object : ChatListWindowHandle {
                            private var sent = false

                            private fun snap(): ChatListWindowSnapshotFfi =
                                ChatListWindowSnapshotFfi(
                                    subscriptionGeneration = "gen-1",
                                    sequence = 1uL,
                                    view = view,
                                    rows = if (view == ChatListViewFfi.CHATS) listOf(row) else emptyList(),
                                    hasMoreBefore = false,
                                    hasMoreAfter = false,
                                    anchor = ChatListAnchorOutcomeFfi.Top,
                                )

                            override fun snapshot(): ChatListWindowSnapshotFfi? {
                                if (sent) return null
                                sent = true
                                return snap()
                            }

                            override suspend fun next(): ChatListWindowSnapshotFfi? {
                                keepOpen.await()
                                return null
                            }

                            override suspend fun page(
                                sequence: ULong,
                                direction: ChatListPageDirectionFfi,
                                count: UInt,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun setVisibleAnchor(
                                sequence: ULong,
                                groupIdHex: String,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snap()

                            override fun close() = Unit
                        }
                    },
                    openChats = { _, _ ->
                        withContext(Dispatchers.IO) {
                            bothOpened.countDown()
                            if (bothOpened.await(5, TimeUnit.SECONDS)) overlapped.set(true)
                        }
                        object : ChatsSubscriptionHandle {
                            override fun snapshot(): List<AppGroupRecordFfi> = listOf(group)

                            override suspend fun next(): AppGroupRecordFfi? {
                                keepOpen.await()
                                return null
                            }

                            override fun close() = Unit
                        }
                    },
                )
            val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
            val bindJob = launch(Dispatchers.Default) { controller.bind(ACCOUNT_REF) }
            withTimeout(5_000L) {
                while (!controller.hasLoadedLocalSnapshot || controller.isLoading) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(2L)
                }
            }
            keepOpen.complete(Unit)
            bindJob.cancel()
            controller.onCleared()
            assertTrue("chat-list and group streams must open concurrently", overlapped.get())
        }

    /** Verifies conversation start overlaps timeline and group-state opens plus recovery and roster reads. */
    @Test
    fun conversationControllerOverlapsStreamOpensAndMetadataReads() =
        runBlocking {
            val streamsEntered = CountDownLatch(2)
            val streamsOverlapped = AtomicBoolean(false)
            val metadataEntered = CountDownLatch(2)
            val metadataOverlapped = AtomicBoolean(false)
            val keepOpen = CompletableDeferred<Unit>()
            val group = UiOtherFixtures.groupRecord(GROUP_A, "nostr-a").copy(name = "Team")
            val message =
                StateRecords.timelineRecord(
                    messageIdHex = "01".repeat(32),
                    groupIdHex = GROUP_A,
                    timelineAt = 1_700_000_000uL,
                    receivedAt = 1_700_000_000uL,
                    reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                    plaintext = "Hello",
                )
            val appState =
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                )
            appState.liveSubscriptionOverrides.conversation =
                overlappingConversationSubscriptions(group, message, keepOpen, streamsEntered, streamsOverlapped)
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group,
                    groupRosterReader = { _, _ ->
                        awaitOverlapBarrier(metadataEntered, metadataOverlapped)
                        singleMemberRoster()
                    },
                    groupRecoveryStatusReader = { _, _ ->
                        awaitOverlapBarrier(metadataEntered, metadataOverlapped)
                        GroupRecoveryStatusFfi(GROUP_A, false, 0u, 0u, emptyList())
                    },
                    groupConvergenceParkedReader = { _, _ -> false },
                )
            controller.start()
            withTimeout(5_000L) {
                while (!controller.hasPublishedAuthoritativeTimeline || controller.isLoading) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(2L)
                }
            }
            keepOpen.complete(Unit)
            controller.onCleared()
            assertTrue("timeline and group-state streams must open concurrently", streamsOverlapped.get())
            assertTrue("group recovery status and roster refresh must run concurrently", metadataOverlapped.get())
        }

    private suspend fun awaitOverlapBarrier(
        latch: CountDownLatch,
        overlapped: AtomicBoolean,
    ) {
        withContext(Dispatchers.IO) {
            latch.countDown()
            if (latch.await(5, TimeUnit.SECONDS)) overlapped.set(true)
        }
    }

    private fun overlappingConversationSubscriptions(
        group: AppGroupRecordFfi,
        message: dev.ipf.marmotkit.TimelineMessageRecordFfi,
        keepOpen: CompletableDeferred<Unit>,
        entered: CountDownLatch,
        overlapped: AtomicBoolean,
    ): ConversationLiveSubscriptions =
        ConversationLiveSubscriptions(
            openTimeline = { _, _, _ ->
                awaitOverlapBarrier(entered, overlapped)
                singleMessageTimelineHandle(message, keepOpen)
            },
            openGroupState = { _, _ ->
                awaitOverlapBarrier(entered, overlapped)
                staticGroupStateHandle(group, keepOpen)
            },
        )

    private fun singleMessageTimelineHandle(
        message: dev.ipf.marmotkit.TimelineMessageRecordFfi,
        keepOpen: CompletableDeferred<Unit>,
    ): ConversationTimelineSubscriptionHandle =
        object : ConversationTimelineSubscriptionHandle {
            private var sent = false

            override fun snapshot(): TimelinePageFfi? {
                if (sent) return null
                sent = true
                return TimelinePageFfi(listOf(message), hasMoreBefore = false, hasMoreAfter = false)
            }

            override suspend fun nextWindow(): TimelinePageFfi? {
                keepOpen.await()
                return null
            }

            override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome =
                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)

            override suspend fun paginateForwards(count: UInt): TimelinePageOutcome =
                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)

            override fun close() = Unit
        }

    private fun staticGroupStateHandle(
        group: AppGroupRecordFfi,
        keepOpen: CompletableDeferred<Unit>,
    ): ConversationGroupStateSubscriptionHandle =
        object : ConversationGroupStateSubscriptionHandle {
            override fun snapshot(): AppGroupRecordFfi = group

            override suspend fun next(): AppGroupRecordFfi? {
                keepOpen.await()
                return null
            }

            override fun close() = Unit
        }

    private fun singleMemberRoster(): GroupRosterFfi =
        GroupRosterFfi(
            groupIdHex = GROUP_A,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = SELF_HEX,
                        account = ACCOUNT_REF,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-self",
                        displayName = "Self",
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 1u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** Verifies timeline record index helpers keep invalidation and edit lookup sets consistent. */
    @Test
    fun timelineRecordIndexHelpersTrackInvalidationAndEdits() {
        val group = UiOtherFixtures.groupRecord(GROUP_A, "nostr-a")
        val appState =
            UiOtherFixtures.appState(
                context,
                ACCOUNT_REF,
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
            )
        val controller = ConversationController(appState = appState, initialGroup = group)
        val msgA = "01".repeat(32)
        val msgB = "02".repeat(32)
        val invalidatedAndEdited =
            StateRecords.timelineRecord(
                messageIdHex = msgA,
                groupIdHex = GROUP_A,
                timelineAt = 10uL,
                receivedAt = 10uL,
                reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                invalidationStatus = "stale",
                edit = TimelineEditSummaryFfi(1uL, "edit-a", 11uL),
            )
        controller.putTimelineRecord(msgA, invalidatedAndEdited)
        assertEquals(setOf(msgA), controller.invalidatedTimelineRecordIds)
        assertEquals(setOf(msgA), controller.editedTimelineRecordIds)

        controller.putTimelineRecord(msgA, invalidatedAndEdited.copy(invalidationStatus = null, edit = null))
        assertTrue(controller.invalidatedTimelineRecordIds.isEmpty())
        assertTrue(controller.editedTimelineRecordIds.isEmpty())

        val editedOnly =
            StateRecords.timelineRecord(
                messageIdHex = msgB,
                groupIdHex = GROUP_A,
                timelineAt = 12uL,
                receivedAt = 12uL,
                reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                edit = TimelineEditSummaryFfi(1uL, "edit-b", 13uL),
            )
        controller.putTimelineRecord(msgB, editedOnly)
        assertEquals(setOf(msgB), controller.editedTimelineRecordIds)

        controller.removeTimelineRecord(msgB)
        assertTrue(controller.editedTimelineRecordIds.isEmpty())

        controller.putTimelineRecord(msgA, invalidatedAndEdited)
        controller.clearTimelineRecords()
        assertTrue(controller.timelineRecords.isEmpty())
        assertTrue(controller.invalidatedTimelineRecordIds.isEmpty())
        assertTrue(controller.editedTimelineRecordIds.isEmpty())
        controller.onCleared()
    }

    /** Verifies failed group snapshots preserve validated chat rows and close stream handles once. */
    @Test
    fun chatsControllerPreservesValidatedRowsWhenGroupSnapshotFailsAndClosesHandlesOnce() =
        runBlocking {
            val row = presentedRow(GROUP_A)
            val windows = WindowReleases()
            val chatsOpened = AtomicInteger(0)
            val chatsClosed = AtomicInteger(0)
            val appState =
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                )
            appState.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, view ->
                        val recordClose = windows.open()
                        object : ChatListWindowHandle {
                            private var sent = false

                            private fun snap(): ChatListWindowSnapshotFfi =
                                ChatListWindowSnapshotFfi(
                                    subscriptionGeneration = "gen-1",
                                    sequence = 1uL,
                                    view = view,
                                    rows = if (view == ChatListViewFfi.CHATS) listOf(row) else emptyList(),
                                    hasMoreBefore = false,
                                    hasMoreAfter = false,
                                    anchor = ChatListAnchorOutcomeFfi.Top,
                                )

                            override fun snapshot(): ChatListWindowSnapshotFfi? {
                                if (sent) return null
                                sent = true
                                return snap()
                            }

                            override suspend fun next(): ChatListWindowSnapshotFfi? = null

                            override suspend fun page(
                                sequence: ULong,
                                direction: ChatListPageDirectionFfi,
                                count: UInt,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun setVisibleAnchor(
                                sequence: ULong,
                                groupIdHex: String,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snap()

                            override fun close() {
                                recordClose()
                            }
                        }
                    },
                    openChats = { _, _ ->
                        chatsOpened.incrementAndGet()
                        object : ChatsSubscriptionHandle {
                            override fun snapshot(): List<AppGroupRecordFfi> = error("transient group snapshot error")

                            override suspend fun next(): AppGroupRecordFfi? = null

                            override fun close() {
                                chatsClosed.incrementAndGet()
                            }
                        }
                    },
                )
            val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
            val bindJob = launch(Dispatchers.Default) { controller.bind(ACCOUNT_REF) }
            withTimeout(5_000L) {
                while (controller.error == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(2L)
                }
            }
            val observedError = controller.error
            val observedRowCount = controller.chatRows.size
            bindJob.cancel()
            bindJob.join()
            controller.onCleared()
            assertEquals("validated chat-list rows must survive group snapshot failure", 1, observedRowCount)
            assertTrue(
                "group snapshot failure after validated rows must report refresh rather than initial load",
                observedError?.report?.contains("CHAT_LIST_REFRESH") == true,
            )
            assertEquals("every opened chat stream must close once", chatsOpened.get(), chatsClosed.get())
            windows.assertReleasedOnce()
        }

    /** Verifies account-switch teardown closes chat streams even while a group snapshot blocks. */
    @Test
    fun chatsControllerAccountTeardownClosesStreamsDuringBlockedGroupSnapshot() =
        runBlocking {
            val row = presentedRow(GROUP_A)
            val snapshotEntered = CountDownLatch(1)
            val snapshotUnblocked = CountDownLatch(1)
            val windows = WindowReleases()
            val chatsClosed = AtomicInteger(0)
            val appState =
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                )
            appState.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, view ->
                        val recordClose = windows.open()
                        object : ChatListWindowHandle {
                            private var sent = false

                            private fun snap(): ChatListWindowSnapshotFfi =
                                ChatListWindowSnapshotFfi(
                                    subscriptionGeneration = "gen-1",
                                    sequence = 1uL,
                                    view = view,
                                    rows = if (view == ChatListViewFfi.CHATS) listOf(row) else emptyList(),
                                    hasMoreBefore = false,
                                    hasMoreAfter = false,
                                    anchor = ChatListAnchorOutcomeFfi.Top,
                                )

                            override fun snapshot(): ChatListWindowSnapshotFfi? {
                                if (sent) return null
                                sent = true
                                return snap()
                            }

                            override suspend fun next(): ChatListWindowSnapshotFfi? = null

                            override suspend fun page(
                                sequence: ULong,
                                direction: ChatListPageDirectionFfi,
                                count: UInt,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun setVisibleAnchor(
                                sequence: ULong,
                                groupIdHex: String,
                            ): ChatListWindowSnapshotFfi = snap()

                            override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = snap()

                            override fun close() {
                                recordClose()
                            }
                        }
                    },
                    openChats = { _, _ ->
                        object : ChatsSubscriptionHandle {
                            override fun snapshot(): List<AppGroupRecordFfi> {
                                snapshotEntered.countDown()
                                snapshotUnblocked.await(5, TimeUnit.SECONDS)
                                return emptyList()
                            }

                            override suspend fun next(): AppGroupRecordFfi? = null

                            override fun close() {
                                chatsClosed.incrementAndGet()
                                snapshotUnblocked.countDown()
                            }
                        }
                    },
                )
            val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
            val bindJob = launch(Dispatchers.Default) { controller.bind(ACCOUNT_REF) }
            assertTrue("group snapshot must start", snapshotEntered.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) {
                controller.closeLiveSubscriptionsForAccountTeardown(ACCOUNT_REF)
            }
            bindJob.join()
            controller.onCleared()
            assertEquals("chat stream must close exactly once during teardown", 1, chatsClosed.get())
            windows.assertReleasedOnce()
        }

    /** A bind can finish before the IO cleanup job closes the native windows it detached. */
    private class WindowReleases {
        private val releases = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
        private val closes = AtomicInteger()

        /** Give each handle its own signal so a duplicate close cannot mask a leaked sibling. */
        fun open(): () -> Unit {
            val released = CompletableDeferred<Unit>()
            releases.add(released)
            return {
                closes.incrementAndGet()
                released.complete(Unit)
            }
        }

        /** Wait for the callbacks after the bind has joined, then check their exact count. */
        suspend fun assertReleasedOnce() {
            assertTrue("expected a chat-list window", releases.isNotEmpty())
            withTimeout(5_000L) { releases.forEach { it.await() } }
            assertEquals("every opened window handle must close once", releases.size, closes.get())
        }
    }

    private companion object {
        const val ACCOUNT_REF = "acct-1"
        val SELF_HEX = "11".repeat(32)
        val GROUP_A = "aa".repeat(32)
    }
}
