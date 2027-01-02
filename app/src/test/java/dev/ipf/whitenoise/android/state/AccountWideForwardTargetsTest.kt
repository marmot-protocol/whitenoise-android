package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The scripted account-wide read: (account, includeArchived) to the rows MDK would present. */
private typealias AccountWideRead = suspend (String, Boolean) -> List<PresentedChatRowFfi>

/** Account-wide forward targets beyond the retained chat-list window (#2618). */
@RunWith(RobolectricTestRunner::class)
class AccountWideForwardTargetsTest {
    /** Rows the window already retains and invites that cannot be sent into are left out of the account-wide read. */
    @Test
    fun accountWideReadSkipsRetainedRowsAndIneligibleChats() =
        runTest {
            val reads = mutableListOf<Pair<String, Boolean>>()
            val controller =
                controllerWithAccountWideRead { account, includeArchived ->
                    reads += account to includeArchived
                    listOf(presentedRow(RETAINED), presentedRow(BEYOND), invitation(INVITE))
                }
            controller.applyChatListRow(chatRow(RETAINED))
            val beyond = controller.loadAccountWideForwardTargets()
            assertEquals(listOf(ACCOUNT_REF to true), reads)
            assertEquals(listOf(BEYOND), beyond?.items()?.map { it.group.groupIdHex })
        }

    /** A direct chat with a blocked person is not offered, and no direct chat is while the block list is unknown. */
    @Test
    fun directChatsWithBlockedPeopleAreNotOffered() =
        runTest {
            val people = mapOf(BEYOND to PEER_A, OTHER to PEER_B)
            val controller =
                rosterController(people.keys.map(::directRow)) { _, id ->
                    listOf(member(ACCOUNT_HEX, true), member(people.getValue(id), false))
                }
            try {
                val blocks = controller.appState.runtimeMirrors.blocks
                val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
                snapshot.resolveMembers(people.keys)

                blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
                assertEquals(people.keys, snapshot.offered())
                val blocked = BlockedUserFfi(PEER_A, isPrivate = false, createdAtMs = 1L)
                blocks.install(BlockListSnapshotFfi(2uL, listOf(blocked)), ACCOUNT_REF)
                assertEquals(setOf(OTHER), snapshot.offered())
                blocks.markUnavailable()
                assertEquals(emptySet<String>(), snapshot.offered())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun unreadProjectionIncludesBeyondWindowAndInvitesWithoutPickerEligibilityLoss() =
        runTest {
            val controller =
                controllerWithAccountWideRead { _, _ ->
                    listOf(presentedRow(RETAINED), presentedRow(BEYOND), invitation(INVITE))
                }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            val live = chatListItemFromProjection(chatRow(RETAINED).copy(manuallyMarkedUnread = true))
            val all = snapshot.chatListItems(listOf(live))
            assertEquals(setOf(RETAINED, BEYOND, INVITE), all.map { it.group.groupIdHex }.toSet())
            assertSame(live, all.single { it.group.groupIdHex == RETAINED })
            assertTrue(all.single { it.group.groupIdHex == RETAINED }.effectiveHasUnread(ACCOUNT_HEX))
        }

    @Test
    fun fullChatListKeepsDraftRecencyAcrossRetainedAndOffWindowRows() =
        runTest {
            val controller =
                controllerWithAccountWideRead { _, _ ->
                    listOf(presentedRow(BEYOND).let { it.copy(row = it.row.copy(activitySortAt = 10uL)) })
                }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            val retained = chatListItemFromProjection(chatRow(RETAINED).copy(activitySortAt = 5uL))
            val result =
                snapshot.chatListItems(listOf(retained)) { item ->
                    if (item.id == RETAINED) 20uL else null
                }
            assertEquals(listOf(RETAINED, BEYOND), result.map { it.id })
            assertSame(retained, result.first())
        }

    @Test
    fun localRemovalWithholdsOldExtrasButPreservesRetainedRowsAndRollback() =
        runTest {
            val controller =
                controllerWithAccountWideRead { _, _ -> listOf(presentedRow(RETAINED), presentedRow(BEYOND)) }
            try {
                controller.applyChatListRow(chatRow(RETAINED))
                val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
                // Content-only updates do not invalidate the full read or evict its useful extras.
                controller.applyChatListRow(chatRow(RETAINED).copy(manuallyMarkedUnread = true))
                assertTrue(snapshot.hasCurrentMembership)
                assertEquals(listOf(BEYOND), snapshot.items().map { it.id })
                controller.applyChatListSubscriptionUpdate(
                    ACCOUNT_REF,
                    ChatListSubscriptionUpdateFfi.RemoveRow(ChatListUpdateTriggerFfi.REMOVED, RETAINED),
                )
                assertFalse(snapshot.hasCurrentMembership)
                assertTrue(snapshot.items().isEmpty())
                val surviving = chatListItemFromProjection(chatRow(BEYOND))
                assertEquals(listOf(surviving), snapshot.chatListItems(listOf(surviving)))
                // A restored row is live again; an obsolete snapshot still cannot republish extras.
                controller.applyChatListRow(chatRow(RETAINED))
                val restored = chatListItemFromProjection(chatRow(RETAINED))
                assertEquals(listOf(restored), snapshot.chatListItems(listOf(restored)))
                assertTrue(requireNotNull(controller.loadAccountWideForwardTargets()).hasCurrentMembership)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun membershipChangeDuringNativeReadCannotPublishItsOldRows() =
        runTest {
            lateinit var controller: ChatsController
            controller =
                controllerWithAccountWideRead { _, _ ->
                    controller.applyChatListSubscriptionUpdate(
                        ACCOUNT_REF,
                        ChatListSubscriptionUpdateFfi.RemoveRow(ChatListUpdateTriggerFfi.REMOVED, RETAINED),
                    )
                    listOf(presentedRow(RETAINED), presentedRow(BEYOND))
                }
            try {
                controller.applyChatListRow(chatRow(RETAINED))
                val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
                assertFalse(snapshot.hasCurrentMembership)
                assertTrue(snapshot.items().isEmpty())
                assertTrue(snapshot.chatListItems(emptyList()).isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** A read that outlives its account binding is rejected instead of being offered under the next account. */
    @Test
    fun readFinishingAfterAccountTeardownIsRejected() =
        runTest {
            lateinit var controller: ChatsController
            controller =
                controllerWithAccountWideRead { account, _ ->
                    controller.closeLiveSubscriptionsForAccountTeardown(account)
                    listOf(presentedRow(BEYOND))
                }
            assertNull(controller.loadAccountWideForwardTargets())
        }

    /** A failed read leaves the picker with the retained rows rather than an error or an empty list. */
    @Test
    fun failedReadYieldsNoAccountWideTargets() =
        runTest {
            val controller = controllerWithAccountWideRead { _, _ -> error("storage unavailable") }
            assertNull(controller.loadAccountWideForwardTargets())
        }

    /** Retained rows keep their live projection and account-wide rows are folded in recent-first behind them. */
    @Test
    fun mergePrefersRetainedRowsAndSortsTheRest() {
        val retained = chatListItemFromProjection(chatRow(RETAINED).copy(activitySortAt = 5uL))
        val staleCopyOfRetained = chatListItemFromProjection(chatRow(RETAINED).copy(activitySortAt = 1uL))
        val beyond = chatListItemFromProjection(chatRow(BEYOND).copy(activitySortAt = 9uL))
        val merged = mergeForwardTargets(listOf(retained), listOf(staleCopyOfRetained, beyond))
        assertEquals(listOf(BEYOND, RETAINED), merged.map { it.group.groupIdHex })
        assertSame(retained, merged.single { it.group.groupIdHex == RETAINED })
        assertSame(retained, mergeForwardTargets(listOf(retained), null).single())
        assertSame(retained, mergeForwardTargets(listOf(retained), listOf(staleCopyOfRetained)).single())
    }

    /** A live retained invitation supersedes an earlier eligible account-wide row, even when not mergeable. */
    @Test
    fun retainedIneligibleRowCannotBeResurrectedBySnapshot() =
        runTest {
            val controller = controllerWithAccountWideRead { _, _ -> listOf(presentedRow(BEYOND)) }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            assertEquals(listOf(BEYOND), snapshot.items().map { it.group.groupIdHex })
            controller.applyChatListRow(invitation(BEYOND).row)
            assertTrue(snapshot.items().isEmpty())
            assertTrue(mergeForwardTargets(controller.forwardTargets(), snapshot.items()).isEmpty())
        }

    /** A successfully loaded snapshot expires with its binding and cannot publish late roster data. */
    @Test
    fun teardownDuringHydrationExpiresTheSnapshot() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val controller =
                rosterController { _, _ ->
                    started.complete(Unit)
                    release.await()
                    listOf(member(ACCOUNT_HEX, true), member(PEER_B, false))
                }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            val hydration = async { snapshot.resolveMembers(setOf(BEYOND)) }
            started.await()
            controller.closeLiveSubscriptionsForAccountTeardown(ACCOUNT_REF)
            release.complete(Unit)
            hydration.await()
            assertFalse(snapshot.isCurrent)
            assertTrue(snapshot.items().isEmpty())
        }

    /** An authoritative local update invalidates an older off-window read and the picker retries it. */
    @Test
    fun invalidatedOffWindowRosterRetriesWithoutExpandingTheWindow() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                rosterController { _, _ ->
                    reads += 1
                    if (reads == 1) {
                        started.complete(Unit)
                        release.await()
                    }
                    listOf(member(ACCOUNT_HEX, true), member(if (reads == 1) PEER_A else PEER_B, false))
                }
            controller.applyChatListRow(chatRow(RETAINED))
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            val hydration = async { snapshot.resolveMembers(setOf(BEYOND)) }
            started.await()
            controller.applyLocalGroupDetails(group(RETAINED), listOf(member(ACCOUNT_HEX, true), member(PEER_A, false)))
            release.complete(Unit)
            hydration.await()
            assertEquals(2, reads)
            val ids = requireNotNull(snapshot.items().single().memberSnapshot).foldedMemberIds
            assertTrue(PEER_B in ids)
            assertFalse(PEER_A in ids)
            assertFalse(controller.containsGroup(BEYOND))
        }

    /** Dismissing the picker releases its in-flight claim so another picker can resolve the same target. */
    @Test
    fun cancellationReleasesOffWindowHydrationOwnership() =
        runTest {
            val started = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                rosterController { _, _ ->
                    reads += 1
                    if (reads == 1) {
                        started.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    listOf(member(ACCOUNT_HEX, true), member(PEER_B, false))
                }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            val hydration = async { snapshot.resolveMembers(setOf(BEYOND)) }
            started.await()
            hydration.cancelAndJoin()
            assertNull(snapshot.items().single().memberSnapshot)
            snapshot.resolveMembers(setOf(BEYOND))
            assertTrue(snapshot.items().single().memberSnapshot != null)
            assertEquals(2, reads)
        }

    /** A retained row is not complete until its participant roster has actually published. */
    @Test
    fun fullChatListHydratesRetainedParticipantMatchesAndReportsInFlightRows() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                rosterController { _, _ ->
                    reads++
                    started.complete(Unit)
                    release.await()
                    listOf(member(ACCOUNT_HEX, true), member(PEER_B, false))
                }
            controller.applyChatListRow(chatRow(BEYOND))
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            assertTrue(controller.containsGroup(BEYOND))
            assertFalse(controller.hasMemberSnapshot(BEYOND))
            // Picker hydration intentionally leaves retained rows to their existing owner.
            assertTrue(snapshot.resolveMembersBeyondWindow(setOf(BEYOND)).isEmpty())
            assertEquals(0, reads)

            fun participantMatches(): Set<String> =
                dev.ipf.whitenoise.android.core.chatFolderChatIds(
                    items = snapshot.chatListItems(emptyList()),
                    manualChatIds = emptySet(),
                    rule = ChatFolderRule(includeMemberPubkeys = setOf(PEER_B), includeMuted = true),
                    activeAccountIdHex = ACCOUNT_HEX,
                    isMuted = { false },
                    displayTitle = { it.id },
                )
            assertTrue(participantMatches().isEmpty())
            val hydration = async { snapshot.resolveChatListMembers(setOf(BEYOND)) }
            started.await()
            assertEquals(setOf(BEYOND), snapshot.resolveChatListMembers(setOf(BEYOND)))
            assertFalse(controller.hasMemberSnapshot(BEYOND))
            release.complete(Unit)
            assertTrue(hydration.await().isEmpty())
            assertEquals(setOf(BEYOND), participantMatches())
            assertEquals(1, reads)
        }

    /** The local picker read must include a chat that arrived after the account-wide list was captured. */
    @Test
    fun aNewRetainedChatCanReadMembersBeforeTheNextCompleteList() =
        runTest {
            val controller =
                rosterController(rows = emptyList()) { _, _ ->
                    listOf(member(ACCOUNT_HEX, true), member(PEER_B, false))
                }
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            controller.applyChatListRow(chatRow(BEYOND))
            assertFalse(controller.hasMemberSnapshot(BEYOND))
            assertEquals(emptySet<String>(), snapshot.readMembersLocally(setOf(BEYOND)))
            assertTrue(controller.hasMemberSnapshot(BEYOND))
        }

    @Test
    fun failedRetainedRosterRemainsAnUnresolvedFullChatListRow() =
        runTest {
            val controller = rosterController { _, _ -> error("roster unavailable") }
            controller.applyChatListRow(chatRow(BEYOND))
            val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
            assertEquals(setOf(BEYOND), snapshot.resolveChatListMembers(setOf(BEYOND)))
            assertFalse(controller.hasMemberSnapshot(BEYOND))
        }

    @Test
    fun offWindowUnknownSelfOnlyRosterIsNotCachedAsComplete() =
        runTest {
            val row =
                presentedRow(BEYOND).let {
                    it.copy(row = it.row.copy(conversationKind = ChatConversationKindFfi.UNKNOWN, groupName = ""))
                }
            var reads = 0
            val controller =
                rosterController(row) { _, _ ->
                    reads += 1
                    if (reads == 1) {
                        listOf(member(ACCOUNT_HEX, true))
                    } else {
                        listOf(member(ACCOUNT_HEX, true), member(PEER_B, false))
                    }
                }
            try {
                val snapshot = requireNotNull(controller.loadAccountWideForwardTargets())
                snapshot.resolveMembers(setOf(BEYOND))
                assertFalse(controller.hasMemberSnapshot(BEYOND))
                snapshot.resolveMembers(setOf(BEYOND))
                assertTrue(controller.hasMemberSnapshot(BEYOND))
                assertEquals(2, reads)
            } finally {
                controller.onCleared()
            }
        }

    /** Uses a real controller lifetime with a scripted local roster reader and one off-window native row. */
    private fun rosterController(
        row: PresentedChatRowFfi = presentedRow(BEYOND),
        roster: suspend (String, String) -> List<AppGroupMemberRecordFfi>,
    ): ChatsController = rosterController(listOf(row), roster)

    /** The same with several off-window rows. */
    private fun rosterController(
        rows: List<PresentedChatRowFfi>,
        roster: suspend (String, String) -> List<AppGroupMemberRecordFfi>,
    ): ChatsController {
        val state = emptyAppState()
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> rows },
            )
        return ChatsController(state, ACCOUNT_REF, memberSnapshotLoader = roster)
    }

    /** Builds a bound controller whose account-wide read is [read]; no live windows are opened. */
    private fun controllerWithAccountWideRead(read: AccountWideRead): ChatsController {
        val appState = emptyAppState()
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window in this test") },
                openChats = { _, _ -> error("no live window in this test") },
                presentedChatList = read,
            )
        return ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
    }

    /** A pending invitation row: present account-wide, never a forward target. */
    private fun invitation(groupIdHex: String): PresentedChatRowFfi {
        val presented = presentedRow(groupIdHex)
        return presented.copy(row = presented.row.copy(pendingConfirmation = true))
    }

    /** The row of a direct chat. */
    private fun directRow(groupIdHex: String): PresentedChatRowFfi {
        val presented = presentedRow(groupIdHex)
        return presented.copy(row = presented.row.copy(conversationKind = ChatConversationKindFfi.DIRECT))
    }

    /** The chats that a picker offers without saying anything about blocks. */
    private fun AccountWideForwardTargets.offered() = items().map { it.group.groupIdHex }.toSet()

    private companion object {
        val RETAINED = "d1".repeat(32)
        val BEYOND = "d2".repeat(32)
        val INVITE = "d3".repeat(32)
        val OTHER = "d4".repeat(32)
    }
}
