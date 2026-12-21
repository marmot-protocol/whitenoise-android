package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.test.runTest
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
            assertNotEquals(groupChanged, controller.groupPendingCommitRevision())
        } finally {
            controller.onCleared()
        }
    }

    /** Entering, leaving and failing a local mutation each wakes the pending record read. */
    @Test
    fun mutationProgressAndFailureChangeTheReadRevision() =
        runTest {
            val controller = controller(appState())
            try {
                val idle = controller.groupPendingCommitRevision()
                controller.mutationPresentation.runIfIdle(Unit) {
                    assertNotEquals(idle, controller.groupPendingCommitRevision())
                }
                assertEquals(idle, controller.groupPendingCommitRevision())
                controller.lastMutationError = ErrorPresentation(AppText.Plain("Failed"), "test failure")
                assertNotEquals(idle, controller.groupPendingCommitRevision())
                controller.clearLastMutationError()
                assertEquals(idle, controller.groupPendingCommitRevision())
            } finally {
                controller.onCleared()
            }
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
    private fun controller(state: WhiteNoiseAppState) =
        ConversationController(
            appState = state,
            initialGroup = conversationTimelineTestGroup(),
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            accountRefOverride = ACCOUNT,
        )

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
        val GROUP = ConversationTimelineTestIds.GROUP_ID
    }
}
