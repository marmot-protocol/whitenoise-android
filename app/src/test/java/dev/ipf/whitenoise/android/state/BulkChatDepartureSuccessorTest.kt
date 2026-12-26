package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureDecision
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureTarget
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureUi
import dev.ipf.whitenoise.android.ui.chats.DepartureRoster
import dev.ipf.whitenoise.android.ui.chats.PendingChatDeparture
import dev.ipf.whitenoise.android.ui.chats.bulkLeaveCallbacks
import dev.ipf.whitenoise.android.ui.chats.departureCallbacks
import dev.ipf.whitenoise.android.ui.chats.departurePreparation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise both production preflights and choosers without committing either bulk action. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class BulkChatDepartureSuccessorTest : ComposerExpansionDestructiveLifecycleFixture() {
    private val target = ChatDepartureTarget(GROUP_ID, "Group", false)
    private val extra = AppGroupMemberRecordFfi("c3".repeat(32), null, false)

    /** Leave with history must discard a projection that overlapped the membership read. */
    @Test fun leaveOrdersRosterChangesAroundNativeRead() = checkOrdering(keepHistory = true)

    /** Leave and delete must obey the same ordering before a handover. */
    @Test fun leaveAndDeleteOrdersRosterChangesAroundNativeRead() = checkOrdering(keepHistory = false)

    /** Deliver a stale addition before groupDetails reads its roster and a real removal after the read. */
    private fun checkOrdering(keepHistory: Boolean) {
        val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
        val chats = fixture.seededChatsController()
        val ui = ChatDepartureUi()
        val started = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        fixture.calls.onChatListRow = {
            started.complete(Unit)
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            runBlocking {
                val titles = GroupTitleCopy("", { "" }, "Group")
                val request = PendingChatDeparture(emptyList(), chats, fixture.appState, titles)
                val leave = bulkLeaveCallbacks(chats, ui, { true }, { false })
                val delete = departureCallbacks(request, chats, ui, { true }, { false })
                val read =
                    async {
                        if (keepHistory) {
                            (leave.prepare(GROUP_ID) as BulkLeavePreparation.NeedsSuccessor).candidates
                        } else {
                            delete.prepare(GROUP_ID)
                        }
                    }
                withTimeout(10_000) { started.await() }
                chats.applyLocalGroupDetails(fixture.groupRecord, members() + extra)
                resume.countDown()
                val prepared = withTimeout(10_000) { read.await() }
                assertTrue(fixture.calls.chatListRow.get() >= 2)
                val choose = if (keepHistory) leave.choose else delete.choose
                val choice = async(start = CoroutineStart.UNDISPATCHED) { choose(target, prepared) }
                val decision = checkNotNull(ui.decision)
                assertEquals(listOf(PEER_ID), decision.candidates().map { it.memberIdHex })
                assertEquals(PEER_ID, ui.selected?.memberIdHex)
                checkQueuedRename(chats, fixture, decision, prepared.single())
                chats.applyLocalGroupDetails(fixture.groupRecord, members().take(1))
                assertNull(decision.current(prepared.single()))
                decision.answer.complete(null)
                assertNull(choice.await())
                assertTrue(fixture.calls.order.isEmpty())
            }
        } finally {
            resume.countDown()
            chats.onCleared()
        }
    }

    /** Both production choosers must repeat their own native preflight before discarding a selection. */
    private suspend fun checkQueuedRename(
        chats: ChatsController,
        fixture: LifecycleFixture,
        decision: ChatDepartureDecision,
        selected: AppGroupMemberRecordFfi,
    ) {
        val reads = fixture.calls.chatListRow.get()
        chats.foldGroup(fixture.groupRecord.copy(name = "Delayed", admins = listOf(ACCOUNT_ID, PEER_ID)))
        assertNull(decision.current(selected))
        withTimeout(10_000) { decision.settle(selected) { true } }
        assertEquals(reads + 1, fixture.calls.chatListRow.get())
        assertEquals(PEER_ID, decision.current(selected)?.memberIdHex)
        assertTrue(!decision.answer.isCompleted)
    }

    /** A removal queued by the refresh can be evicted before the awaiting chooser resumes. */
    @Test fun evictionDuringRefreshKeepsTheRemoval() {
        val group = group().copy(admins = listOf(ACCOUNT_ID))
        val chats = fixture(groupRecord = group).seededChatsController()
        val ui = ChatDepartureUi()
        try {
            runBlocking {
                val prepared = listOf(members().last(), extra)
                var reads = 0
                var evicted = false
                val read =
                    ui.prepare(chats, { it.departurePreparation() }) { _: String ->
                        if (++reads == 2) {
                            launch {
                                chats.applyLocalGroupDetails(group, members())
                                chats.foldGroup(group.copy(name = "Later rename"))
                                evicted = true
                            }
                        }
                        prepared
                    }
                val initial = read(GROUP_ID)
                val callbacks = bulkLeaveCallbacks(chats, ui, { true }, { false })
                val choice = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, initial) }
                val decision = checkNotNull(ui.decision)
                try {
                    chats.foldGroup(group.copy(admins = listOf(ACCOUNT_ID, extra.memberIdHex)))
                    assertTrue(decision.refreshCandidates { true })
                    assertTrue(evicted)
                    assertNull(chats.memberCacheByGroup[GROUP_ID])
                    assertEquals(listOf(PEER_ID), decision.candidates().map { it.memberIdHex })
                } finally {
                    decision.answer.complete(null)
                }
                assertNull(choice.await())
                assertTrue(chats.memberSnapshotEvictions.isEmpty())
            }
        } finally {
            ui.releaseRoster()
            chats.onCleared()
        }
    }

    /** A case-only change in the admin list is not a demotion. */
    @Test fun adminHexCasingDoesNotRequestAnotherRead() {
        val group = group().copy(admins = listOf(ACCOUNT_ID, extra.memberIdHex))
        val chats = fixture(groupRecord = group).seededChatsController()
        try {
            chats.groupRecordsById = mapOf(GROUP_ID to group)
            val roster = DepartureRoster(chats, GROUP_ID) { error("A rename should not need another read") }
            chats.foldGroup(group.copy(name = "Renamed", admins = group.admins.map { it.uppercase() }))
            assertNull(roster.conflictingRoles(listOf(members().last())))
        } finally {
            chats.onCleared()
        }
    }

    /** Lose the chooser after the read, before a refreshed result, selection or skip can complete it. */
    @Test fun dismissalBeforeResumeBlocksEveryAnswer() {
        val chats = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID))).seededChatsController()
        try {
            runBlocking {
                val initial = listOf(members().last())
                val results =
                    listOf(
                        BulkLeavePreparation.Ready,
                        BulkLeavePreparation.NeedsSuccessor(listOf(extra)),
                        BulkLeavePreparation.NeedsSuccessor(initial),
                    )
                for (result in results) {
                    var open = true
                    val roster =
                        DepartureRoster(chats, GROUP_ID) {
                            launch { open = false }
                            result
                        }
                    val decision = ChatDepartureDecision(target, initial, roster)
                    decision.confirmationRequested = true
                    decision.settle(extra) { open }
                    assertTrue(!open)
                    if (result is BulkLeavePreparation.NeedsSuccessor) assertEquals(result.candidates, decision.members)
                    assertTrue(!decision.answer.isCompleted)
                }
            }
        } finally {
            chats.onCleared()
        }
    }

    /** A user dismissal wins even if a promotion finishes loading just afterwards. */
    @Test fun dismissalDuringPromotionStillSkipsTheGroup() {
        val chats = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID))).seededChatsController()
        try {
            runBlocking {
                val started = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val roster =
                    DepartureRoster(chats, GROUP_ID) {
                        started.complete(Unit)
                        resume.await()
                        BulkLeavePreparation.Ready
                    }
                val decision = ChatDepartureDecision(target, listOf(members().last(), extra), roster)
                val refresh = async { decision.refreshCandidates { !decision.answer.isCompleted } }
                withTimeout(5_000) { started.await() }
                decision.answer.complete(null)
                resume.complete(Unit)
                assertTrue(!refresh.await())
                assertNull(decision.answer.await())
            }
        } finally {
            chats.onCleared()
        }
    }

    /** A preflight with no question or a disposed picker must leave no eviction listener behind. */
    @Test fun skippedChooserReleasesTheRoster() {
        val chats = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID))).seededChatsController()
        try {
            runBlocking {
                val ui = ChatDepartureUi()
                var eligible = emptyList<AppGroupMemberRecordFfi>()
                val read = ui.prepare(chats, { it.departurePreparation() }) { _: String -> eligible }
                read(GROUP_ID)
                assertTrue(chats.memberSnapshotEvictions.isEmpty())
                eligible = listOf(members().last())
                val prepared = read(GROUP_ID)
                assertEquals(1, chats.memberSnapshotEvictions.size)
                ui.active = false
                val callbacks = bulkLeaveCallbacks(chats, ui, { true }, { false })
                assertNull(callbacks.choose(target, prepared))
                assertTrue(chats.memberSnapshotEvictions.isEmpty())
            }
        } finally {
            chats.onCleared()
        }
    }

    /** Invalidation retains the last published roster, including removals, until another refresh. */
    @Test fun refreshedRosterExcludesExistingAdminAndSurvivesInvalidation() {
        val group = group().copy(admins = listOf(ACCOUNT_ID, extra.memberIdHex))
        val chats = fixture(groupRecord = group).seededChatsController()
        try {
            chats.applyLocalGroupDetails(group, members())
            runBlocking {
                val ui = ChatDepartureUi()
                val read = ui.prepare(chats, { it.departurePreparation() }) { _: String -> listOf(members().last()) }
                val prepared = read(GROUP_ID)
                val callbacks = bulkLeaveCallbacks(chats, ui, { true }, { false })
                val result = async(start = CoroutineStart.UNDISPATCHED) { callbacks.choose(target, prepared) }
                val decision = checkNotNull(ui.decision)
                try {
                    chats.applyLocalGroupDetails(group, members() + extra)
                    assertEquals(listOf(PEER_ID), decision.candidates().map { it.memberIdHex })
                    chats.foldGroup(group.copy(name = "Renamed"))
                    assertNull(chats.memberCacheByGroup[GROUP_ID])
                    assertEquals(listOf(PEER_ID), decision.candidates().map { it.memberIdHex })
                    // No candidate read between the removal and the eviction.
                    chats.applyLocalGroupDetails(group, members().take(1))
                    chats.foldGroup(group.copy(name = "Renamed again"))
                    assertTrue(decision.candidates().isEmpty())
                } finally {
                    decision.answer.complete(null)
                }
                assertNull(result.await())
                assertTrue(chats.memberSnapshotEvictions.isEmpty())
            }
        } finally {
            chats.onCleared()
        }
    }

    /** A stale admin projection cannot overrule the newer native read when only the roster changes. */
    @Test fun rosterOnlyRefreshPreservesNativeEligibilityUntilNewRolesArrive() {
        val group = group().copy(admins = listOf(ACCOUNT_ID, PEER_ID))
        val chats = fixture(groupRecord = group).seededChatsController()
        try {
            chats.applyLocalGroupDetails(group, members())
            val roster = DepartureRoster(chats, GROUP_ID)
            val prepared = listOf(members().last())
            chats.applyLocalGroupDetails(group, members() + extra)
            assertEquals(listOf(PEER_ID, extra.memberIdHex), roster.candidates(prepared).map { it.memberIdHex })
            chats.foldGroup(group.copy(admins = listOf(ACCOUNT_ID, PEER_ID, extra.memberIdHex)))
            assertTrue(roster.candidates(prepared).isEmpty())
        } finally {
            chats.onCleared()
        }
    }

    /** A seat without its account mapping must never make the caller their own successor. */
    @Test fun idOnlyRefreshKeepsTheOtherLocalAccountAndExcludesTheActorSeat() {
        val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
        val chats = fixture.seededChatsController()
        try {
            val actor = extra.copy(account = ACCOUNT_ID, local = true)
            val peer = members().last().copy(local = true)
            chats.applyLocalGroupDetails(fixture.groupRecord, listOf(actor, peer))
            val roster = DepartureRoster(chats, GROUP_ID)
            val ids = memberRecordsFromIds(listOf(actor.memberIdHex, peer.memberIdHex), ACCOUNT_ID)
            chats.applyLocalGroupDetails(fixture.groupRecord, ids)
            assertEquals(listOf(PEER_ID), roster.candidates(listOf(peer)).map { it.memberIdHex })
        } finally {
            chats.onCleared()
        }
    }
}
