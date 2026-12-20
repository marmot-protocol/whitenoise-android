package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.BulkLeaveExecutionResult
import dev.ipf.whitenoise.android.state.BulkLeavePreparation
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MarmotDispatchers
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.foldGroup
import dev.ipf.whitenoise.android.state.leaveKeepHistoryFromChatList
import dev.ipf.whitenoise.android.state.prepareBulkLeaveKeepHistory
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** Verifies bulk leave-and-keep-history eligibility, mixed selections, retries, and ownership fences (#5157). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListBulkLeaveKeepHistoryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val selfMember = AppGroupMemberRecordFfi(SELF_HEX, null, true)
    private val peerMember = AppGroupMemberRecordFfi(PEER_HEX, null, false)
    private val otherAdminMember = AppGroupMemberRecordFfi(OTHER_ADMIN_HEX, null, false)

    /** A ready result during the picker exit must not let Leave and delete submit. */
    @Test fun closeDuringPromotionSkipsLeaveAndDelete() = checkExitDuringPromotion(selected = false)

    /** Cancel also takes effect before the confirmation finishes its exit animation. */
    @Test fun cancelDuringPromotionSkipsLeaveAndDelete() = checkExitDuringPromotion(selected = true)

    /** Release the second preflight after the tap and before advancing the animation clock. */
    private fun checkExitDuringPromotion(selected: Boolean) =
        runBlocking {
            val id = "book"
            val native = FakeBulkLeaveNative()
            val members = listOf(selfMember, peerMember, otherAdminMember)
            native.putGroup(id, "Book club", members, listOf(SELF_HEX))
            val state = appState(native.proxy())
            val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
            val ui = ChatDepartureUi()
            val resume = CompletableDeferred<Unit>()
            var reads = 0
            var ready = false
            var submissions = 0
            try {
                controller.foldGroup(native.record(id))
                val prepare =
                    ui.prepare(controller, { it.departurePreparation() }) { _: String ->
                        if (++reads == 1) {
                            if (selected) listOf(peerMember) else listOf(peerMember, otherAdminMember)
                        } else {
                            resume.await()
                            ready = true
                            emptyList()
                        }
                    }
                val callbacks =
                    ChatDepartureCallbacks(
                        prepare,
                        choose = { target, candidates ->
                            val choice =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    chooseDepartureSuccessor(ui, target, candidates)
                                }
                            val decision = checkNotNull(ui.decision)
                            composeRule.setContent { WhiteNoiseTheme { ChatDepartureSuccessor(ui, state) } }
                            dismissDuringRecheck(selected, decision, resume, { ready }) {
                                composeRule.runOnIdle {
                                    controller.foldGroup(native.record(id).copy(admins = listOf(SELF_HEX, PEER_HEX)))
                                }
                                composeRule.waitForIdle()
                                assertEquals(2, reads)
                            }
                            withTimeout(5_000) { choice.await() }
                        },
                        remove = { _, _ ->
                            submissions++
                            true
                        },
                    )
                val targets = listOf(ChatDepartureTarget(id, "Book club", false))
                val result = runChatDepartureBatch(targets, { true }, callbacks)
                assertEquals(ChatDepartureOutcome.SKIPPED, result.outcomes[id])
                assertEquals(0, submissions)
                assertTrue(controller.memberSnapshotEvictions.isEmpty())
            } finally {
                resume.complete(Unit)
                composeRule.mainClock.autoAdvance = true
                ui.releaseRoster()
                controller.onCleared()
            }
        }

    /** The batch waits for the accepted exit even when the native read finishes first. */
    private fun dismissDuringRecheck(
        selected: Boolean,
        decision: ChatDepartureDecision,
        resume: CompletableDeferred<Unit>,
        ready: () -> Boolean,
        promote: () -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cancel =
            if (selected) {
                composeRule.onNodeWithTag("confirmation.cancel")
            } else {
                composeRule.onNodeWithContentDescription(context.getString(R.string.close))
            }
        cancel.assertIsDisplayed()
        promote()
        composeRule.mainClock.autoAdvance = false
        cancel.performClick()
        composeRule.runOnIdle { resume.complete(Unit) }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertTrue(ready())
            if (selected) assertFalse(decision.answer.isCompleted) else assertTrue(decision.answer.isCompleted)
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    /** A promotion can remove the handover requirement while the unselected picker is open. */
    @Test fun promotionBeforeSelectionKeepsHistory() = checkPromotion(keepHistory = true)

    /** An empty leave-and-delete preflight now means the same thing before and during the picker. */
    @Test fun promotionBeforeSelectionAllowsLeaveAndDelete() = checkPromotion(keepHistory = false)

    /** A pending leave discovered during the refresh is reported without a second submission. */
    @Test fun pendingDuringSelectionDoesNotSubmit() = checkPromotion(keepHistory = true, pending = true)

    /** Drive both real preflights off-window and intercept only the final mutation. */
    private fun checkPromotion(
        keepHistory: Boolean,
        pending: Boolean = false,
    ) = runBlocking {
        val id = "book"
        val members = listOf(selfMember, peerMember, otherAdminMember)
        val native = FakeBulkLeaveNative()
        native.putGroup(id, "Book club", members, listOf(SELF_HEX))
        // The fake returns synchronously. Keep those reads on the same clock as the picker.
        val state = appState(native.proxy(), dispatcher = Dispatchers.Unconfined)
        val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
        val ui = ChatDepartureUi()
        val targets = listOf(ChatDepartureTarget(id, "Book club", false))
        val submissions = mutableListOf<AppGroupMemberRecordFfi?>()
        try {
            controller.foldGroup(native.record(id))
            val request = PendingChatDeparture(emptyList(), controller, state, GroupTitleCopy.Default)
            val leave = bulkLeaveCallbacks(controller, ui, { true }, { false })
            val delete = departureCallbacks(request, controller, ui, { true }, { false })
            val choose = if (keepHistory) leave.choose else delete.choose
            val pick: suspend (ChatDepartureTarget, List<AppGroupMemberRecordFfi>) -> DepartureChoice? =
                { target, candidates ->
                    val choice = async(start = CoroutineStart.UNDISPATCHED) { choose(target, candidates) }
                    val decision = checkNotNull(ui.decision)
                    assertNull(ui.selected)
                    assertTrue(controller.chatRows.isEmpty())
                    composeRule.setContent { WhiteNoiseTheme { ChatDepartureSuccessor(ui, state) } }
                    composeRule.onNodeWithTag("entity.choice.$PEER_HEX").assertIsDisplayed()
                    composeRule.runOnIdle {
                        native.putGroup(id, "Book club", members, listOf(SELF_HEX, PEER_HEX), pending)
                        controller.foldGroup(native.record(id))
                        assertNotNull(decision.roster?.conflictingRoles(decision.members))
                    }
                    composeRule.waitForIdle()
                    assertTrue(decision.answer.isCompleted)
                    withTimeout(5_000) { choice.await() }
                }
            val result =
                if (keepHistory) {
                    val callbacks =
                        BulkLeaveCallbacks(leave.prepare, pick, { _, successor ->
                            submissions.add(successor)
                            BulkLeaveExecutionResult.Completed
                        })
                    runBulkLeaveKeepHistoryBatch(targets, { true }, callbacks)
                } else {
                    val callbacks = ChatDepartureCallbacks(delete.prepare, pick, { _, next -> submissions.add(next) })
                    runChatDepartureBatch(targets, { true }, callbacks)
                }
            val expected = if (pending) ChatDepartureOutcome.PENDING else ChatDepartureOutcome.COMPLETED
            assertEquals(expected, result.outcomes[id])
            assertEquals(if (pending) emptyList() else listOf(null), submissions)
            assertTrue(controller.memberSnapshotEvictions.isEmpty())
            assertTrue(native.mutatingCalls.isEmpty())
        } finally {
            controller.onCleared()
        }
    }

    @Test
    fun soleMemberOnlyAndDmOnlySelectionsStayOutsideBulkLeaveAction() {
        val dm =
            chatListItemFromProjection(
                chatRow("dm-1").copy(conversationKind = ChatConversationKindFfi.DIRECT, title = "Alice"),
                activeAccountIdHex = SELF_HEX,
            )
        val soleMember =
            chatListItemFromProjection(
                chatRow("solo-1").copy(title = "Solo club"),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember),
            )
        val alreadyLeaving =
            chatListItemFromProjection(
                chatRow("leaving-1").copy(title = "Exiting", leaveRequestPending = true),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember, peerMember),
            )
        val alreadyLeft =
            chatListItemFromProjection(
                chatRow("left-1").copy(title = "Old group", selfMembership = SelfMembershipFfi.LEFT),
                activeAccountIdHex = SELF_HEX,
            )
        val eligible =
            chatListItemFromProjection(
                chatRow("active-1").copy(title = "Book club"),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember, peerMember),
            )

        assertFalse(listOf(dm).offersBulkLeaveKeepHistory(SELF_HEX))
        assertFalse(listOf(soleMember).offersBulkLeaveKeepHistory(SELF_HEX))
        assertFalse(listOf(alreadyLeaving).offersBulkLeaveKeepHistory(SELF_HEX))
        assertFalse(listOf(alreadyLeft).offersBulkLeaveKeepHistory(SELF_HEX))
        assertFalse(listOf(dm, soleMember, alreadyLeaving, alreadyLeft).offersBulkLeaveKeepHistory(SELF_HEX))
        assertTrue(listOf(eligible, soleMember, alreadyLeaving, dm).offersBulkLeaveKeepHistory(SELF_HEX))
    }

    @Test
    fun mixedSelectionReportsCompletedPendingAndBlockedWithoutDeletingSoleMember() =
        runBlocking {
            val fixture = seedMixedSelectionFixture()
            val state = appState(fixture.proxy())
            val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
            try {
                val selected = mixedSelectionItems()
                val request =
                    requireNotNull(captureBulkLeaveKeepHistory(selected, controller, state, GroupTitleCopy.Default))

                val result =
                    runBulkLeaveKeepHistoryBatch(
                        targets = request.targets,
                        isCurrent = { true },
                        callbacks =
                            BulkLeaveCallbacks(
                                prepare = controller::prepareBulkLeaveKeepHistory,
                                // User declines selecting a successor for the last-admin group.
                                choose = { _, _ -> null },
                                leave = { target, successor ->
                                    controller.leaveKeepHistoryFromChatList(target.groupId, successor)
                                },
                            ),
                        preResolvedOutcomes = request.preResolvedOutcomes,
                        preResolvedReasons = request.preResolvedReasons,
                    )

                assertEquals(ChatDepartureOutcome.COMPLETED, result.outcomes["eligible"])
                assertEquals(ChatDepartureOutcome.BLOCKED, result.outcomes["last-admin"])
                assertEquals(BulkLeaveBlockReason.SUCCESSOR_SKIPPED, result.blockReasons["last-admin"])
                assertEquals(ChatDepartureOutcome.BLOCKED, result.outcomes["sole-member"])
                assertEquals(BulkLeaveBlockReason.SOLE_MEMBER, result.blockReasons["sole-member"])
                assertEquals(ChatDepartureOutcome.PENDING, result.outcomes["already-leaving"])
                assertEquals(1, result.completed)
                assertEquals(1, result.pending)
                assertEquals(2, result.blocked)
                assertTrue(result.outstanding.isEmpty())
                assertTrue("eligible" in controller.removedGroupIds)
                assertEquals(listOf("leaveGroup:eligible"), fixture.mutatingCalls)
            } finally {
                controller.onCleared()
            }
        }

    private fun seedMixedSelectionFixture(): FakeBulkLeaveNative =
        FakeBulkLeaveNative().apply {
            putGroup(
                id = "eligible",
                name = "Book club",
                members = listOf(selfMember, peerMember),
                admins = listOf(PEER_HEX),
                rowAfterLeave = chatRow("eligible").copy(selfMembership = SelfMembershipFfi.LEFT),
            )
            putGroup("last-admin", "Core team", listOf(selfMember, peerMember), listOf(SELF_HEX))
            putGroup("sole-member", "Solo notes", listOf(selfMember), listOf(SELF_HEX))
            putGroup(
                id = "already-leaving",
                name = "Exiting group",
                members = listOf(selfMember, peerMember),
                admins = listOf(PEER_HEX),
                leaveRequestPending = true,
            )
        }

    private fun mixedSelectionItems() =
        listOf(
            chatListItemFromProjection(
                chatRow("eligible").copy(title = "Book club"),
                activeAccountIdHex = SELF_HEX,
            ),
            chatListItemFromProjection(
                chatRow("last-admin").copy(title = "Core team"),
                activeAccountIdHex = SELF_HEX,
            ),
            chatListItemFromProjection(
                chatRow("sole-member").copy(title = "Solo notes"),
                activeAccountIdHex = SELF_HEX,
                members = listOf(selfMember),
            ),
            chatListItemFromProjection(
                chatRow("already-leaving").copy(title = "Exiting group", leaveRequestPending = true),
                activeAccountIdHex = SELF_HEX,
            ),
        )

    @Test
    fun overlappingMembershipChangesBeforeCommitSkipIneligibleGroupsWithReasons() =
        runBlocking {
            val fixture = FakeBulkLeaveNative()
            fixture.putGroup("becomes-solo", "Two-person", listOf(selfMember, peerMember), listOf(SELF_HEX, PEER_HEX))
            fixture.putGroup(
                "becomes-last-admin",
                "Two-admins",
                listOf(selfMember, otherAdminMember),
                listOf(SELF_HEX, OTHER_ADMIN_HEX),
            )
            fixture.putGroup("becomes-pending", "Pending-sync", listOf(selfMember, peerMember), listOf(PEER_HEX))

            val state = appState(fixture.proxy())
            val controller = ChatsController(state, ACCOUNT_A) { _, _ -> emptyList() }
            try {
                // All three appear eligible during preflight.
                assertEquals(BulkLeavePreparation.Ready, controller.prepareBulkLeaveKeepHistory("becomes-solo"))
                assertEquals(BulkLeavePreparation.Ready, controller.prepareBulkLeaveKeepHistory("becomes-last-admin"))
                assertEquals(BulkLeavePreparation.Ready, controller.prepareBulkLeaveKeepHistory("becomes-pending"))

                // Overlapping membership changes arrive before commit!
                fixture.putGroup("becomes-solo", "Two-person", listOf(selfMember), listOf(SELF_HEX))
                fixture.putGroup(
                    "becomes-last-admin",
                    "Two-admins",
                    listOf(selfMember, otherAdminMember),
                    listOf(SELF_HEX),
                )
                fixture.putGroup(
                    "becomes-pending",
                    "Pending-sync",
                    listOf(selfMember, peerMember),
                    listOf(PEER_HEX),
                    leaveRequestPending = true,
                )

                assertEquals(
                    BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.SOLE_MEMBER),
                    controller.leaveKeepHistoryFromChatList("becomes-solo"),
                )
                assertEquals(
                    BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.SOLE_ADMIN),
                    controller.leaveKeepHistoryFromChatList("becomes-last-admin"),
                )
                assertEquals(
                    BulkLeaveExecutionResult.Pending,
                    controller.leaveKeepHistoryFromChatList("becomes-pending"),
                )
                assertTrue("No native leave or local delete may run", fixture.mutatingCalls.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun retryPreservesCompletedAndPendingRequestsAndOnlyRetriesUnfinished() =
        runTest {
            val targets =
                listOf(
                    ChatDepartureTarget("done", "Book club", isDm = false),
                    ChatDepartureTarget("pending", "Syncing club", isDm = false),
                    ChatDepartureTarget("flaky", "Design group", isDm = false),
                    ChatDepartureTarget("solo", "Solo notes", isDm = false),
                )
            val leaveCalls = mutableListOf<String>()
            var flakySucceeds = false

            val callbacks =
                BulkLeaveCallbacks(
                    prepare = { id ->
                        when (id) {
                            "solo" -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.SOLE_MEMBER)
                            else -> BulkLeavePreparation.Ready
                        }
                    },
                    choose = { _, _ -> null },
                    leave = { target, _ ->
                        leaveCalls += target.groupId
                        when (target.groupId) {
                            "done" -> BulkLeaveExecutionResult.Completed
                            "pending" -> BulkLeaveExecutionResult.Pending
                            "flaky" ->
                                if (flakySucceeds) {
                                    BulkLeaveExecutionResult.Completed
                                } else {
                                    BulkLeaveExecutionResult.Failed
                                }
                            else -> BulkLeaveExecutionResult.Failed
                        }
                    },
                )

            val first = runBulkLeaveKeepHistoryBatch(targets, { true }, callbacks)
            assertEquals(1, first.completed)
            assertEquals(1, first.pending)
            assertEquals(1, first.blocked)
            assertEquals(setOf("flaky"), first.outstanding)
            assertEquals(listOf("done", "pending", "flaky"), leaveCalls)

            flakySucceeds = true
            val retryTargets = targets.filter { it.groupId in first.outstanding }
            val retry = runBulkLeaveKeepHistoryBatch(retryTargets, { true }, callbacks)
            val merged = first.mergedWith(retry)

            assertEquals(listOf("done", "pending", "flaky", "flaky"), leaveCalls)
            assertEquals(2, merged.completed)
            assertEquals(1, merged.pending)
            assertEquals(1, merged.blocked)
            assertEquals(BulkLeaveBlockReason.SOLE_MEMBER, merged.blockReasons["solo"])
            assertTrue(merged.outstanding.isEmpty())
        }

    @Test
    fun cancellationStopsUnstartedGroupsAndPropagates() =
        runTest {
            val started = mutableListOf<String>()
            var cancelled = false
            val job =
                launch {
                    try {
                        runBulkLeaveKeepHistoryBatch(
                            targets =
                                listOf(
                                    ChatDepartureTarget("first", "First", isDm = false),
                                    ChatDepartureTarget("second", "Second", isDm = false),
                                ),
                            isCurrent = { true },
                            callbacks =
                                BulkLeaveCallbacks(
                                    prepare = { id ->
                                        started += id
                                        awaitCancellation()
                                    },
                                    choose = { _, _ -> null },
                                    leave = { _, _ -> error("must not run after cancel") },
                                ),
                        )
                    } catch (_: CancellationException) {
                        cancelled = true
                    }
                }
            runCurrent()
            job.cancel()
            job.join()
            assertTrue(cancelled)
            assertEquals(listOf("first"), started)
        }

    @Test
    fun accountSwitchBetweenSelectionAndConfirmationDisablesAndBlocksSubmission() {
        val fixture = FakeBulkLeaveNative()
        fixture.putGroup("group-1", "Book club", listOf(selfMember, peerMember), listOf(PEER_HEX))
        val stateA = appState(fixture.proxy(), activeAccountRef = ACCOUNT_A)
        val stateB = appState(fixture.proxy(), activeAccountRef = ACCOUNT_B)
        val controller = ChatsController(stateA, ACCOUNT_A) { _, _ -> emptyList() }
        try {
            val item =
                chatListItemFromProjection(
                    chatRow("group-1").copy(title = "Book club"),
                    activeAccountIdHex = SELF_HEX,
                )
            val request =
                requireNotNull(captureBulkLeaveKeepHistory(listOf(item), controller, stateA, GroupTitleCopy.Default))
            var currentAppState by mutableStateOf(stateA)

            composeRule.setContent {
                WhiteNoiseTheme {
                    ChatDepartureBatchDialog(request, currentAppState, controller, ChatDepartureActions(onDismiss = {}))
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()

            // Switch active account between selection and confirmation.
            composeRule.runOnUiThread {
                currentAppState = stateB
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("confirmation.confirm").assertIsNotEnabled()
            composeRule.onNodeWithTag("confirmation.confirm").performClick()
            composeRule.waitForIdle()
            assertTrue("Account switch must submit nothing", fixture.mutatingCalls.isEmpty())
        } finally {
            controller.onCleared()
        }
    }

    @Test
    fun selectionBarRoutesLeaveGroupsActionSeparatelyFromLeaveAndDelete() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val leaveLabel = context.getString(R.string.chats_leave_groups_action)
        val deleteLabel = context.getString(R.string.leave_and_delete)
        var leaves = 0
        var deletes = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatListSelectionControls(
                    count = 2,
                    archiveAction = ChatListBulkArchiveAction.Archive,
                    actionsEnabled = true,
                    allVisibleSelected = false,
                    showMarkRead = false,
                    showMarkUnread = false,
                    showMovePinnedUp = false,
                    showMovePinnedDown = false,
                    onArchive = {},
                    onDelete = { deletes++ },
                    onAddToFolder = {},
                    onMarkRead = {},
                    onMarkUnread = {},
                    onMovePinned = {},
                    onSelectAll = {},
                    onDeselectAll = {},
                    deleteLabel = deleteLabel,
                    leaveLabel = leaveLabel,
                    onLeave = { leaves++ },
                )
            }
        }
        composeRule.onNodeWithContentDescription(leaveLabel).performClick()
        assertEquals(1, leaves)
        assertEquals(0, deletes)
        composeRule.onNodeWithContentDescription(deleteLabel).performClick()
        assertEquals(1, leaves)
        assertEquals(1, deletes)
    }

    @Test
    fun bulkLeaveResultContentDisplaysCompletedPendingAndBlockedGroupsByReason() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targets =
            listOf(
                ChatDepartureTarget("g1", "Book club", isDm = false),
                ChatDepartureTarget("g2", "Syncing club", isDm = false),
                ChatDepartureTarget("g3", "Core team", isDm = false),
                ChatDepartureTarget("g4", "Solo notes", isDm = false),
            )
        val result =
            ChatDepartureBatchResult(
                outcomes =
                    mapOf(
                        "g1" to ChatDepartureOutcome.COMPLETED,
                        "g2" to ChatDepartureOutcome.PENDING,
                        "g3" to ChatDepartureOutcome.BLOCKED,
                        "g4" to ChatDepartureOutcome.BLOCKED,
                    ),
                blockReasons =
                    mapOf(
                        "g3" to BulkLeaveBlockReason.SOLE_ADMIN,
                        "g4" to BulkLeaveBlockReason.SOLE_MEMBER,
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                BulkLeaveResultContent(result, targets, emptyMap())
            }
        }
        assertNotNull(result)
        composeRule
            .onNodeWithText("Book club: ${context.getString(R.string.chat_bulk_leave_outcome_completed)}")
            .assertExists()
        composeRule
            .onNodeWithText("Syncing club: ${context.getString(R.string.chat_bulk_leave_outcome_pending)}")
            .assertExists()
        composeRule
            .onNodeWithText("Core team: ${context.getString(R.string.toast_make_another_admin_before_leaving)}")
            .assertExists()
        composeRule
            .onNodeWithText("Solo notes: ${context.getString(R.string.chat_bulk_leave_reason_sole_member)}")
            .assertExists()
        composeRule.onAllNodesWithContentDescription(context.getString(R.string.retry))
    }

    private fun appState(
        native: MarmotInterface,
        activeAccountRef: String = ACCOUNT_A,
        dispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { ref -> if (ref == ACCOUNT_A) SELF_HEX else ACCOUNT_B_HEX },
            accounts =
                listOf(
                    AccountSummaryFfi(ACCOUNT_A, SELF_HEX, true, false, false, true, false),
                    AccountSummaryFfi(ACCOUNT_B, ACCOUNT_B_HEX, true, false, false, false, false),
                ),
            activeAccountRef = activeAccountRef,
            initialMarmotRuntime = AppMarmotRuntime("test", native),
            marmotIoDispatcher = dispatcher,
        )
    }

    private class FakeBulkLeaveNative {
        private data class GroupEntry(
            val row: ChatListRowFfi,
            val details: GroupDetailsFfi,
            val management: GroupManagementStateFfi,
            val rowAfterLeave: ChatListRowFfi,
        )

        private val groups = linkedMapOf<String, GroupEntry>()
        private val leftIds = mutableSetOf<String>()
        val mutatingCalls = CopyOnWriteArrayList<String>()

        fun putGroup(
            id: String,
            name: String,
            members: List<AppGroupMemberRecordFfi>,
            admins: List<String>,
            leaveRequestPending: Boolean = false,
            rowAfterLeave: ChatListRowFfi =
                chatRow(id).copy(title = name, groupName = name, leaveRequestPending = true),
        ) {
            val row =
                chatRow(id).copy(
                    title = name,
                    groupName = name,
                    leaveRequestPending = leaveRequestPending,
                )
            val mutation = testGroupMutationResult(members.map { it.memberIdHex }, admins, SELF_HEX, ACCOUNT_A)
            val record =
                mutation.details.group.copy(
                    groupIdHex = id,
                    name = name,
                    leaveRequestPending = leaveRequestPending,
                )
            val details =
                mutation.details.copy(
                    group = record,
                    mlsState = mutation.details.mlsState.copy(groupIdHex = id),
                )
            val isSelfAdmin = admins.any { it.equals(SELF_HEX, ignoreCase = true) }
            val isLastAdmin = admins.size == 1 && isSelfAdmin
            val management =
                mutation.managementState.copy(
                    isSelfAdmin = isSelfAdmin,
                    isLastAdmin = isLastAdmin,
                    canLeave = !isLastAdmin && !leaveRequestPending,
                    requiresSelfDemoteBeforeLeave = false,
                    leaveRequestPending = leaveRequestPending,
                    leaveBlocked = isLastAdmin && leaveRequestPending,
                )
            groups[id] = GroupEntry(row, details, management, rowAfterLeave)
        }

        fun record(id: String) = groups.getValue(id).details.group

        fun proxy(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, arguments ->
                handleMethod(method.name.substringBefore('-'), arguments?.getOrNull(1) as? String)
            } as MarmotInterface

        private fun handleMethod(
            name: String,
            groupId: String?,
        ): Any? =
            when (name) {
                "chatListRow" -> resolveRow(groupId)
                "groupDetails" -> groups[groupId]?.details
                "groupManagementState" -> groups[groupId]?.management
                "leaveGroup" -> {
                    mutatingCalls += "leaveGroup:$groupId"
                    if (groupId != null) leftIds += groupId
                    SendSummaryFfi(
                        published = 1u,
                        messageIds = emptyList(),
                        acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                    )
                }
                "deleteGroupLocal", "forgetGroupLocal" -> {
                    mutatingCalls += "$name:$groupId"
                    Unit
                }
                "messageDrafts" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                else -> null
            }

        private fun resolveRow(groupId: String?): ChatListRowFfi? {
            val entry = groups[groupId] ?: return null
            return if (groupId in leftIds) entry.rowAfterLeave else entry.row
        }
    }

    private companion object {
        const val ACCOUNT_A = "personal"
        const val ACCOUNT_B = "work"
        val SELF_HEX = "1".repeat(64)
        val PEER_HEX = "2".repeat(64)
        val OTHER_ADMIN_HEX = "3".repeat(64)
        val ACCOUNT_B_HEX = "4".repeat(64)
    }
}
