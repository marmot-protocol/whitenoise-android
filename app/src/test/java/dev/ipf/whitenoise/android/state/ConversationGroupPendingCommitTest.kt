package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pending group changes stay with the conversation account, group, runtime and presentation lifetime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationGroupPendingCommitTest {
    /** A matching owner is accepted, but another account, group or captured runtime is rejected. */
    @Test
    fun readsRequireThePinnedConversationOwner() {
        val state = appState()
        val controller = controller(state)
        try {
            val runtime = state.runtimeGeneration
            assertTrue(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, runtime))
            assertFalse(controller.ownsGroupPendingCommitRead("other-account", GROUP, runtime))
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, "other-group", runtime))
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, runtime + 1))
        } finally {
            controller.onCleared()
        }
    }

    /** A retained controller hides pending changes while another account is active or selection is cleared. */
    @Test
    fun activeAccountSelectionMustStillMatch() {
        val state = appState("other-account")
        val controller = controller(state)
        try {
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
            state.clearActiveAccountForPendingSetup("other-account")
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
        } finally {
            controller.onCleared()
        }
    }

    /** Clearing the active account invalidates a read that its retained controller previously owned. */
    @Test
    fun clearingTheActiveAccountRetiresTheReadOwner() {
        val state = appState()
        val controller = controller(state)
        try {
            assertTrue(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
            state.clearActiveAccountForPendingSetup(ACCOUNT)
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
        } finally {
            controller.onCleared()
        }
    }

    /** A replaced runtime invalidates both its captured reads and fresh requests from an old controller. */
    @Test
    fun runtimeReplacementRejectsOldAndNewRuntimeTokens() {
        val state = appState()
        val controller = controller(state)
        try {
            val captured = state.runtimeGeneration
            assertTrue(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, captured))
            replaceConversationTestRuntimeOwner(state)
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, captured))
            assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
        } finally {
            controller.onCleared()
        }
    }

    /** Account teardown retires read ownership even before the screen controller is cleared. */
    @Test
    fun teardownRejectsPendingCommitPublication() =
        runTest {
            val state = appState()
            val controller = controller(state)
            try {
                assertTrue(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
                controller.closeLiveSubscriptionsForAccountTeardown(ACCOUNT)
                assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
            } finally {
                controller.onCleared()
            }
        }

    /** Screen disposal rejects late reads while the account and runtime themselves remain unchanged. */
    @Test
    fun clearedControllerRejectsPendingCommitPublication() {
        val state = appState()
        val controller = controller(state)
        assertTrue(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
        controller.onCleared()
        assertFalse(controller.ownsGroupPendingCommitRead(ACCOUNT, GROUP, state.runtimeGeneration))
    }

    /** Native group and management changes both invalidate an otherwise unchanged pending record. */
    @Test
    fun groupAndManagementChangesAdvanceTheReadRevision() {
        val controller = controller(appState())
        try {
            val initial = controller.groupPendingCommitRevision()
            assertEquals(initial, controller.groupPendingCommitRevision())
            controller.accountDevicesGroupRevision++
            val groupChanged = controller.groupPendingCommitRevision()
            assertNotEquals(initial, groupChanged)
            controller.managementState =
                testGroupMutationResult(listOf(ACCOUNT_ID), listOf(ACCOUNT_ID)).managementState
            val managementChanged = controller.groupPendingCommitRevision()
            assertNotEquals(groupChanged, managementChanged)
            controller.group = controller.group.copy(name = "Renamed")
            assertNotEquals(managementChanged, controller.groupPendingCommitRevision())
        } finally {
            controller.onCleared()
        }
    }

    /** Each settled mutation leaves a new revision, even though its in-flight flag returns to idle. */
    @Test
    fun mutationProgressAndFailureChangeTheReadRevision() =
        runTest {
            val controller = controller(appState())
            try {
                val idle = controller.groupPendingCommitRevision()
                controller.mutationPresentation.runIfIdle(Unit) {
                    assertNotEquals(idle, controller.groupPendingCommitRevision())
                }
                assertFalse(controller.mutationInFlight)
                val settled = controller.groupPendingCommitRevision()
                assertNotEquals(idle, settled)
                runCatching { controller.mutationPresentation.runIfIdle(Unit) { error("native failure") } }
                val failedSettle = controller.groupPendingCommitRevision()
                assertNotEquals(settled, failedSettle)
                controller.lastMutationError = ErrorPresentation(AppText.Plain("Failed"), "test failure")
                assertNotEquals(failedSettle, controller.groupPendingCommitRevision())
                controller.clearLastMutationError()
                assertEquals(failedSettle, controller.groupPendingCommitRevision())
            } finally {
                controller.onCleared()
            }
        }

    /**
     * The recovery event loop, which runs whenever the conversation host is started, turns recovery, both give-up
     * events and the epoch change that settles a replayed queued intent into one read revision each. An unrelated
     * event in between does not advance it.
     */
    @Test
    fun recoveryEventsAdvanceThePendingCommitRevision() =
        runBlocking {
            val events = Channel<MarmotEventFfi>(Channel.UNLIMITED)
            val controller = controller(appState(), events)
            val loop =
                CoroutineScope(Job() + Dispatchers.Default).launch {
                    controller.groupRecovery.runGroupConvergenceEventLoop(ACCOUNT, awaitOpen = {}, retryMillis = 1L)
                }
            try {
                // Opening the stream invalidates once, since an edge may pass before the stream exists.
                awaitRevision(controller, 1L)
                listOf(
                    GroupEventKindFfi.PendingCommitRecovered(1uL),
                    GroupEventKindFfi.GroupChangeNotDelivered("commit", "update_group_data", "timeout"),
                    GroupEventKindFfi.QueuedIntentRefused("intent", "update_group_data", "refused", null, null),
                    GroupEventKindFfi.EpochChanged(1uL, 2uL),
                ).forEachIndexed { index, change ->
                    val before = controller.groupPendingCommitRevision()
                    events.send(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ACCOUNT, GROUP, GroupEventKindFfi.GroupCreated))
                    events.send(MarmotEventFfi.GroupEvent(ACCOUNT_ID, ACCOUNT, GROUP.uppercase(), change))
                    awaitRevision(controller, index + 2L)
                    assertNotEquals(before, controller.groupPendingCommitRevision())
                }
            } finally {
                loop.cancel()
                loop.join()
                controller.onCleared()
            }
        }

    /** Waits until the loop has applied exactly [expected] invalidations, failing on any extra one. */
    private suspend fun awaitRevision(
        controller: ConversationController,
        expected: Long,
    ) {
        withTimeout(EVENT_TIMEOUT_MILLIS) {
            while (controller.accountDevicesGroupRevision < expected) delay(POLL_MILLIS)
        }
        assertEquals(expected, controller.accountDevicesGroupRevision)
    }

    /** A read can confirm no pending record; a record from another group never becomes visible. */
    @Test
    fun pendingRecordMappingFiltersTheGroupWithoutTreatingAbsenceAsFailure() {
        val record = pendingCommitFixture(groupId = GROUP)
        assertEquals(PendingCommitRead.Known(record), pendingCommitRead(record, GROUP.uppercase()))
        assertEquals(PendingCommitRead.Known(null), pendingCommitRead(record, "other-group"))
        assertEquals(PendingCommitRead.Known(null), pendingCommitRead(null, GROUP))
    }

    /** Only recovery and direct or queued refusal events for this exact account and group trigger a read. */
    @Test
    fun pendingCommitEventsFilterTheirAccountGroupAndKind() {
        val changes =
            listOf(
                GroupEventKindFfi.PendingCommitRecovered(1uL),
                GroupEventKindFfi.GroupChangeNotDelivered("commit", "update_group_data", "timeout"),
                GroupEventKindFfi.QueuedIntentRefused("intent", "update_group_data", "refused", null, null),
            )
        changes.forEach { change ->
            val event = MarmotEventFfi.GroupEvent(ACCOUNT_ID, ACCOUNT, GROUP.uppercase(), change)
            assertTrue(event.isGroupPendingCommitChange(ACCOUNT, GROUP))
            assertFalse(event.isGroupPendingCommitChange("other-account", GROUP))
            assertFalse(event.isGroupPendingCommitChange(ACCOUNT, "other-group"))
        }
        val unrelated = MarmotEventFfi.GroupEvent(ACCOUNT_ID, ACCOUNT, GROUP, GroupEventKindFfi.GroupCreated)
        assertFalse(unrelated.isGroupPendingCommitChange(ACCOUNT, GROUP))
        val history = MarmotEventFfi.HistoryNoticesChanged(ACCOUNT_ID, ACCOUNT)
        assertFalse(history.isGroupPendingCommitChange(ACCOUNT, GROUP))
    }

    /** Uses the controller's existing fixture account without starting a native runtime. */
    private fun appState(activeAccount: String = ACCOUNT) =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = emptyList(),
            activeAccountRef = activeAccount,
        )

    /** Pins the fixture conversation independently of whichever account is currently active. */
    private fun controller(
        state: WhiteNoiseAppState,
        events: Channel<MarmotEventFfi>? = null,
    ) = ConversationController(
        appState = state,
        initialGroup = conversationTimelineTestGroup(),
        initialMemberSnapshot = conversationTimelineMemberSnapshot(),
        accountRefOverride = ACCOUNT,
        groupConvergenceReader = { _, _ -> GroupConvergenceState(parked = false) },
        runtimeEventStreamOpener = {
            object : RuntimeEventStream {
                override suspend fun next(): MarmotEventFfi? = checkNotNull(events) { "no event stream" }.receive()

                override fun destroy() = Unit
            }
        },
    )

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
        val GROUP = ConversationTimelineTestIds.GROUP_ID
        const val EVENT_TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
    }
}
