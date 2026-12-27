package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.MembershipRemoval
import dev.ipf.whitenoise.android.state.OFF_WINDOW_SETTLE_MS
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyLocalArchiveUpdate
import dev.ipf.whitenoise.android.state.applyLocalGroupProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.invalidateMemberCacheForGroup
import dev.ipf.whitenoise.android.state.noteOffWindowChange
import dev.ipf.whitenoise.android.state.noteOffWindowChatEvent
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.state.removeChatRow
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/** New chat and the people pickers suggest people from chats the loaded chat list does not hold (#6403). */
@RunWith(RobolectricTestRunner::class)
class RecipientSuggestionsAllChatsTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private var listReads = 0
    private var suggestions = emptyList<RecipientSearch.Candidate>()

    /** Stops the controller and state scopes a test started. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
            it.profileScope.cancel()
        }
    }

    /** Loaded chats answer at once, and an older chat adds its members when their local read finishes. */
    @Test
    fun anOlderChatAddsItsMembersWithoutHoldingBackTheLoadedOnes() {
        val olderRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        collect(suggestionsState(olderRoster = olderRoster::await))
        assertEquals(listOf(PEER_A), suggestedPeople())

        olderRoster.complete(roster(PEER_B))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())
        assertEquals(1, listReads)
    }

    /** An older direct chat suggests its peer and names the chat, so picking them revalidates it by ID. */
    @Test
    fun anOlderDirectChatSuggestsItsPeerAndNamesTheChat() {
        collect(suggestionsState(olderName = ""))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        val peer = suggestions.single { it.accountIdHex == PEER_B }
        assertEquals(RecipientSearch.Source.InDm, peer.source)
        assertEquals(OLDER, peer.existingDmGroupIdHex)
    }

    /** Archived chats suggest nobody, whether or not the chat list has loaded them. */
    @Test
    fun anArchivedOlderChatSuggestsNobody() {
        collect(suggestionsState(olderArchived = true))
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** An open picker follows archive and unarchive without either action moving the chat into the window. */
    @Test
    fun archivingAndUnarchivingAnOlderChatRefreshesAnOpenPicker() {
        var archived = false
        val archiveRead = CompletableDeferred<Unit>()
        val state =
            suggestionsState(
                presented = {
                    if (archived) archiveRead.await()
                    listOf(presentedRow(LOADED), olderRow("Older group", archived))
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }
        val revision = controller.materializedGroupsRevision

        composeRule.runOnIdle {
            archived = true
            controller.applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { listReads == 2 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
        composeRule.runOnIdle { archiveRead.complete(Unit) }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            archived = false
            controller.applyLocalArchiveUpdate(group(OLDER))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { listReads == 3 && suggestedPeople() == listOf(PEER_A, PEER_B) }
        assertEquals(revision, controller.materializedGroupsRevision)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** A failed read leaves the loaded chats' people in place. */
    @Test
    fun aFailedReadKeepsTheLoadedPeople() {
        collect(suggestionsState(presented = { error("read failed") }))
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** While the chat list still belongs to the previous account, no read runs until the new account attaches. */
    @Test
    fun anotherAccountsChatsSuggestNobody() {
        val state = suggestionsState(activeAccountRef = OTHER_REF)
        collect(state)
        composeRule.waitForIdle()
        assertEquals(0, listReads)
        assertEquals(emptyList<String>(), suggestedPeople())

        val otherController =
            ChatsController(
                state,
                initialAccountRef = OTHER_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        OTHER_REF,
                        OTHER_HEX,
                        emptyList(),
                        listOf(group(OLDER).copy(name = "Older group")),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, _ ->
                    listOf(member(OTHER_HEX, local = true), member(PEER_B, local = false))
                },
            ).also(controllers::add)
        otherController.applyChatListRow(chatRow(LOADED))
        otherController.applyLocalGroupDetails(
            group(LOADED),
            listOf(member(OTHER_HEX, local = true), member(PEER_A, local = false)),
        )
        composeRule.runOnIdle {
            state.attachChatsController(otherController)
            otherController.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            listReads == 1
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            suggestedPeople().contains(PEER_B)
        }
        assertEquals(1, listReads)
    }

    /** A chat that enters the live window while the chat list is hidden still suggests its members. */
    @Test
    fun aChatEnteringTheLiveWindowWhileHiddenStillSuggestsItsMembers() {
        val state = suggestionsState()
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        composeRule.runOnIdle {
            controller.setChatListVisible(false)
            controller.applyChatListRow(chatRow(OLDER))
            controller.applyLocalGroupDetails(group(OLDER), roster(PEER_B))
        }
        composeRule.waitForIdle()
        assertEquals(setOf(PEER_A, PEER_B), suggestedPeople().toSet())
    }

    /** A native join can refresh the suggestions even when the newly joined chat stays outside the window. */
    @Test
    fun aNativeJoinOutsideTheWindowAddsItsPeople() {
        var joined = false
        val state =
            suggestionsState(presented = {
                if (joined) {
                    listOf(presentedRow(LOADED), olderRow("Joined", archived = false))
                } else {
                    listOf(presentedRow(LOADED))
                }
            })
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        assertEquals(listOf(PEER_A), suggestedPeople())
        val retainedRevision = controller.materializedGroupsRevision
        val events = state.runtimeMirrors.offWindowEvents
        val eventRevision = events.revision
        composeRule.runOnIdle {
            joined = true
            state.noteOffWindowChatEvent(MarmotEventFfi.GroupJoined(ACCOUNT_HEX, ACCOUNT_REF, OLDER))
        }

        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            events.revision == eventRevision + 1 && listReads == 2 && suggestedPeople() == listOf(PEER_A, PEER_B)
        }
        assertEquals(retainedRevision, controller.materializedGroupsRevision)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** Several off-window changes across separate frames reread the whole list once, after the burst settles. */
    @Test
    fun anOffWindowBurstRefreshesTheOpenPickerOnce() {
        var joined = false
        val state =
            suggestionsState(presented = {
                if (joined) {
                    listOf(presentedRow(LOADED), olderRow("Joined", archived = false))
                } else {
                    listOf(presentedRow(LOADED))
                }
            })
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { listReads == 1 && suggestedPeople() == listOf(PEER_A) }

        composeRule.mainClock.autoAdvance = false
        try {
            repeat(3) { change ->
                composeRule.runOnUiThread {
                    joined = change == 2
                    controller.noteOffWindowChange(OLDER)
                    Snapshot.sendApplyNotifications()
                }
                // Give each change its own recomposition before the next change arrives.
                composeRule.mainClock.advanceTimeBy(32L)
                composeRule.runOnIdle { assertEquals(1, listReads) }
            }
            composeRule.mainClock.advanceTimeBy(OFF_WINDOW_SETTLE_MS)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }
        assertEquals(2, listReads)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** Retained chats suggest people even when an invite, departure or cold block list bars forwarding. */
    @Test
    fun retainedSuggestionsDoNotDependOnForwardEligibility() {
        val direct = chatRow(LOADED).copy(conversationKind = ChatConversationKindFfi.DIRECT, groupName = "")
        val state = suggestionsState(olderArchived = true, retainedRow = direct)
        val controller = controllers.single()
        val left = group(LEFT).copy(selfMembership = SelfMembershipFfi.REMOVED, welcomerAccountIdHex = PEER_B)
        val invite = group(INVITED).copy(pendingConfirmation = true, welcomerAccountIdHex = PEER_C)
        controller.applyChatListRow(chatRow(LEFT).copy(conversationKind = ChatConversationKindFfi.GROUP))
        controller.applyLocalGroupDetails(left, roster(PEER_B))
        controller.applyChatListRow(
            chatRow(INVITED).copy(conversationKind = ChatConversationKindFfi.GROUP, pendingConfirmation = true),
        )
        controller.applyLocalGroupDetails(invite, roster(PEER_C))
        state.runtimeMirrors.blocks.stop()
        assertTrue(state.runtimeMirrors.blocks.isBlockedOrUnresolved(ACCOUNT_REF, PEER_A))
        assertEquals(emptyList<String>(), controller.forwardTargets().map { it.group.groupIdHex })

        collect(state)
        assertEquals(setOf(PEER_A, PEER_B, PEER_C), suggestedPeople().toSet())
    }

    /** An unrelated block can withhold an unknown forward target without hiding its known message sender. */
    @Test
    fun anOlderSelfOnlyDmSuggestsItsSenderWhenSomeoneElseIsBlocked() {
        val older = olderRow(name = "", archived = false)
        val dm = older.copy(row = older.row.copy(lastMessage = messagePreview(PEER_B, 2uL)))
        val state =
            suggestionsState(
                olderName = "",
                olderRoster = { listOf(member(ACCOUNT_HEX, local = true)) },
                presented = { listOf(dm) },
            )
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER_C, isPrivate = false, createdAtMs = 1L))),
            ACCOUNT_REF,
        )

        collect(state)
        composeRule.waitUntil(WAIT_MS) { PEER_B in suggestedPeople() }
        val peer = suggestions.single { it.accountIdHex == PEER_B }
        assertEquals(OLDER, peer.existingDmGroupIdHex)
    }

    /** Off-window pending and departed groups still contribute their locally stored people. */
    @Test
    fun olderPendingAndDepartedGroupsSuggestTheirRoster() {
        val departed = presentedRow(LEFT)
        val invited = presentedRow(INVITED)
        val state =
            suggestionsState(
                olderRosterById = { if (it == LEFT) roster(PEER_B) else roster(PEER_C) },
                presented = {
                    listOf(
                        departed.copy(row = departed.row.copy(selfMembership = SelfMembershipFfi.REMOVED)),
                        invited.copy(row = invited.row.copy(pendingConfirmation = true)),
                    )
                },
            )

        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_A, PEER_B, PEER_C) }
    }

    /** New chat's real list can open with cold avatars without discovering off-screen contacts on relays. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun openingNewChatDoesNotRefreshOffscreenProfiles() = browseColdAvatars(newGroup = false)

    /** New group's real list keeps browsing on local profile data. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun openingNewGroupDoesNotRefreshOffscreenProfiles() = browseColdAvatars(newGroup = true)

    private fun browseColdAvatars(newGroup: Boolean) {
        val requests = ConcurrentLinkedQueue<String>()
        val visible = mutableStateOf(true)
        val people = (1..24).map { (32 + it).toString(16).repeat(32) }
        val rows =
            people.mapIndexed { index, peer ->
                val row = presentedRow((96 + index).toString(16).repeat(32))
                val activityAt = (index + 2).toULong()
                val latest = messagePreview(peer, activityAt)
                row.copy(row = row.row.copy(lastMessage = latest, activitySortAt = activityAt))
            }
        val state = suggestionsState(profileRefresh = { requests.add(it) }, presented = { rows })
        composeRule.setContent {
            WhiteNoiseTheme {
                if (visible.value) {
                    if (newGroup) {
                        NewGroupRecipientPickerScreen(state, remember { mutableStateListOf() }, {}, {})
                    } else {
                        NewMessageScreen(state, {}, {}, { _, _ -> })
                    }
                }
            }
        }
        val prefix = if (newGroup) "new_group" else "creation"
        val newestTag = "$prefix.person.${people.last()}"
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithTag(newestTag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("$prefix.person.${people.first()}").assertDoesNotExist()
        composeRule.runOnIdle { visible.value = false }
        composeRule.waitForIdle()

        assertFalse(
            "Opening the picker requested local suggestions from relays: $requests",
            requests.any { it in people },
        )
    }

    private fun messagePreview(
        sender: String,
        at: ULong,
    ) = StateRecords.chatListPreview(
        messageIdHex = "message-$sender",
        sender = sender,
        plaintext = "Hello",
        timelineAt = at,
    )

    /** Older suggestions hydrate local names without queuing a relay refresh for every unseen contact. */
    @Test
    fun anOlderSuggestionHydratesItsNameWithoutUsingRelays() {
        val requests = mutableSetOf<String>()
        val state = suggestionsState(profileRefresh = { requests += it })
        collect(state)

        composeRule.waitUntil(WAIT_MS) {
            suggestions.any { it.accountIdHex == PEER_B && it.displayName == "Older peer" }
        }
        composeRule.runOnIdle { assertFalse(PEER_B in requests) }
    }

    /** Share user fills a retained roster invalidated behind it while the chat list stays hidden. */
    @Test
    fun aHiddenRetainedChatSuggestsItsReplacementRoster() {
        val retainedRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        var retainedReads = 0
        val state =
            suggestionsState(
                retainedRoster = {
                    retainedReads++
                    retainedRoster.await()
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.setChatListVisible(false)
            controller.invalidateMemberCacheForGroup(LOADED)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { retainedReads == 1 && suggestedPeople() == listOf(PEER_B) }
        composeRule.runOnIdle { retainedRoster.complete(roster(PEER_C)) }
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_B, PEER_C) }
        assertEquals(1, listReads)
        assertEquals(1, retainedReads)
    }

    /** A hidden chat list may keep its old rows while Share user follows the current archive state. */
    @Test
    fun shareUserDropsTheContactOfARetainedChatArchivedWhileListIsHidden() {
        val state = suggestionsState()
        val controller = controllers.single()
        composeRule.setUiOtherContent {
            ContactPickerScreen(state, "Share user", remember { mutableStateListOf() }, {}, {})
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithText("Retained peer").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithText("Older peer").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.runOnIdle {
            controller.setChatListVisible(false)
            controller.applyLocalGroupProjection(group(LOADED).copy(archived = true), members = null)
            assertFalse(
                state.chatListItems
                    .single()
                    .group.archived,
            )
        }

        composeRule.onNodeWithText("Retained peer").assertDoesNotExist()
        composeRule.onNodeWithText("Older peer").assertExists()
    }

    /** Someone joining or leaving an older chat while the picker is open updates the people it suggests. */
    @Test
    fun aChangedOlderRosterUpdatesTheOpenSuggestions() {
        var older = roster(PEER_B)
        val state = suggestionsState(olderRoster = { older })
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        older = roster(PEER_C)
        composeRule.runOnIdle {
            controller.foldGroupRecordForTest(group(OLDER).copy(name = "Older group"))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            suggestedPeople() == listOf(PEER_A, PEER_C)
        }
        assertEquals(1, listReads)
    }

    /** Older-chat suggestions stay visible while a window change triggers a fresh account-wide read. */
    @Test
    fun olderPeopleStaySuggestedDuringAReread() {
        val secondRead = CompletableDeferred<List<PresentedChatRowFfi>>()
        val state =
            suggestionsState(
                presented = {
                    if (listReads == 1) {
                        listOf(presentedRow(LOADED), olderRow("Older group", archived = false))
                    } else {
                        secondRead.await()
                    }
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.removeChatRow("c4".repeat(32), removal = MembershipRemoval.LocalDeletion)
            controller.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            listReads == 2
        }
        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())

        secondRead.complete(listOf(presentedRow(LOADED), olderRow("Older group", archived = false)))
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())
    }

    /** A person from a deleted older chat leaves at once, even when the replacement read then fails. */
    @Test
    fun aDeletedOlderChatStopsSuggestingItsPeople() = deletingTheOlderChat(MembershipRemoval.LocalDeletion)

    /** A removal that does not say which chat left withholds every older chat until a read succeeds. */
    @Test
    fun anUnexplainedRemovalWithholdsOlderPeopleUntilARead() = deletingTheOlderChat(MembershipRemoval.Ambiguous)

    /** The next live group update recovers even when a roster has never loaded in this picker. */
    @Test
    fun theFirstFailedOlderRosterRetriesOnALiveGroupUpdate() {
        var reads = 0
        val state =
            suggestionsState(
                olderRoster = {
                    if (++reads == 1) error("temporary first roster read failure")
                    roster(PEER_B)
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { reads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())

        composeRule.runOnIdle {
            controller.foldGroupRecordForTest(group(OLDER).copy(name = "Older group"))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }
        assertEquals(2, reads)
    }

    /** A roster whose reread failed is read again after a second invalidation and suggests the new member. */
    @Test
    fun aFailedRereadOfAnInvalidatedOlderRosterRetriesOnTheNextInvalidation() {
        var reads = 0
        val reread = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val state =
            suggestionsState(
                olderRoster = {
                    reads++
                    when (reads) {
                        1 -> roster(PEER_B)
                        2 -> reread.await()
                        else -> roster(PEER_C)
                    }
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.invalidateMemberCacheForGroup(OLDER)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { reads == 2 && suggestedPeople() == listOf(PEER_A) }
        reread.completeExceptionally(IllegalStateException("temporary roster read failure"))
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())

        composeRule.runOnIdle {
            controller.invalidateMemberCacheForGroup(OLDER)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            suggestedPeople() == listOf(PEER_A, PEER_C)
        }
        assertEquals(3, reads)
    }

    /** Removes the older chat, holds the replacement read, then fails it. */
    private fun deletingTheOlderChat(removal: MembershipRemoval) {
        val secondRead = CompletableDeferred<List<PresentedChatRowFfi>>()
        val state =
            suggestionsState(
                presented = {
                    if (listReads == 1) {
                        listOf(presentedRow(LOADED), olderRow("Older group", archived = false))
                    } else {
                        secondRead.await()
                    }
                },
            )
        val controller = controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.removeChatRow(OLDER, removal = removal)
            controller.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            listReads == 2 && suggestedPeople() == listOf(PEER_A)
        }

        secondRead.completeExceptionally(IllegalStateException("read failed"))
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** Renders the suggestions as every people picker does. */
    private fun collect(state: WhiteNoiseAppState) {
        composeRule.setContent { suggestions = rememberRecipientCandidates(state, state.activeAccount?.accountIdHex) }
        composeRule.waitForIdle()
    }

    private fun suggestedPeople() = suggestions.map { it.accountIdHex }

    /** One loaded group with [PEER_A] and one older chat with [PEER_B] that only the complete list holds. */
    private fun suggestionsState(
        activeAccountRef: String = ACCOUNT_REF,
        olderName: String = "Older group",
        olderArchived: Boolean = false,
        olderRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_B) },
        retainedRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_A) },
        olderRosterById: suspend (String) -> List<AppGroupMemberRecordFfi> = { olderRoster() },
        retainedRow: ChatListRowFfi = chatRow(LOADED),
        profileRefresh: suspend (String) -> Unit = {},
        presented: suspend () -> List<PresentedChatRowFfi> = {
            listOf(presentedRow(LOADED), olderRow(olderName, olderArchived))
        },
    ): WhiteNoiseAppState {
        val state =
            emptyAppState(
                profiles = mutableMapOf(PEER_A to profile("Retained peer"), PEER_B to profile("Older peer")),
                profileRefresh = profileRefresh,
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, OTHER_HEX)),
                activeAccountRef = activeAccountRef,
            ).also(states::add)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listReads++
                    presented()
                },
            )
        val older = group(OLDER).copy(name = olderName, archived = olderArchived)
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(older),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, id -> if (id == LOADED) retainedRoster() else olderRosterById(id) },
            ).also(controllers::add)
        controller.applyChatListRow(retainedRow)
        controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        // The list publishes after a delay on the main looper, which nothing advances here.
        controller.recompute(scheduleBackgroundEnrichment = false)
        assertEquals(listOf(LOADED), state.chatListItems.map { it.group.groupIdHex })
        return state
    }

    private fun olderRow(
        name: String,
        archived: Boolean,
    ): PresentedChatRowFfi {
        val presented = presentedRow(OLDER)
        val kind = if (name.isEmpty()) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP
        return presented.copy(
            row = presented.row.copy(groupName = name, conversationKind = kind, archived = archived),
        )
    }

    /** The account itself and [peer]. */
    private fun roster(peer: String) = listOf(member(ACCOUNT_HEX, local = true), member(peer, local = false))

    private companion object {
        const val WAIT_MS = 5_000L
        const val OTHER_REF = "bob"
        val OTHER_HEX = "b0".repeat(32)
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
        val LEFT = "c4".repeat(32)
        val INVITED = "c5".repeat(32)
        val PEER_C = "d7".repeat(32)
    }
}
