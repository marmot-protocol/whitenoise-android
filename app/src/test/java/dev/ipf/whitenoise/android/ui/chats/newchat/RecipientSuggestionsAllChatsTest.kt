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
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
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
import dev.ipf.whitenoise.android.state.replacePresentedChatRows
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.LOADED
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OTHER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OTHER_REF
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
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
    private val fixture = RecipientSuggestionsFixture()
    private var suggestions = emptyList<RecipientSearch.Candidate>()
    private lateinit var suggestionPictures: PicturePermission

    /** Stops the controller and state scopes a test started. */
    @After
    fun releaseFixtureOwners() = fixture.close()

    /** Loaded chats answer at once, and an older chat adds its members when their local read finishes. */
    @Test
    fun anOlderChatAddsItsMembersWithoutHoldingBackTheLoadedOnes() {
        val olderRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        collect(fixture.suggestionsState(olderRoster = olderRoster::await))
        assertEquals(listOf(PEER_A), suggestedPeople())

        olderRoster.complete(fixture.roster(PEER_B))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())
        assertEquals(1, fixture.listReads)
    }

    /** An older direct chat suggests its peer and names the chat, so picking them revalidates it by ID. */
    @Test
    fun anOlderDirectChatSuggestsItsPeerAndNamesTheChat() {
        collect(fixture.suggestionsState(olderName = ""))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        val peer = suggestions.single { it.accountIdHex == PEER_B }
        assertEquals(RecipientSearch.Source.InDm, peer.source)
        assertEquals(OLDER, peer.existingDmGroupIdHex)
    }

    /** Archived chats suggest nobody, whether or not the chat list has loaded them. */
    @Test
    fun anArchivedOlderChatSuggestsNobody() {
        collect(fixture.suggestionsState(olderArchived = true))
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** An open picker follows archive and unarchive without either action moving the chat into the window. */
    @Test
    fun archivingAndUnarchivingAnOlderChatRefreshesAnOpenPicker() {
        var archived = false
        val archiveRead = CompletableDeferred<Unit>()
        val state =
            fixture.suggestionsState(
                presented = {
                    if (archived) archiveRead.await()
                    listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived))
                },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }
        val revision = controller.materializedGroupsRevision

        composeRule.runOnIdle {
            archived = true
            controller.applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 2 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
        composeRule.runOnIdle { archiveRead.complete(Unit) }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            archived = false
            controller.applyLocalArchiveUpdate(group(OLDER))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 3 && suggestedPeople() == listOf(PEER_A, PEER_B) }
        assertEquals(revision, controller.materializedGroupsRevision)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** A failed read leaves the loaded chats' people in place. */
    @Test
    fun aFailedReadKeepsTheLoadedPeople() {
        collect(fixture.suggestionsState(presented = { error("read failed") }))
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** While the chat list still belongs to the previous account, no read runs until the new account attaches. */
    @Test
    fun anotherAccountsChatsSuggestNobody() {
        val state = fixture.suggestionsState(activeAccountRef = OTHER_REF)
        collect(state)
        composeRule.waitForIdle()
        assertEquals(0, fixture.listReads)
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
            ).also(fixture.controllers::add)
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
            fixture.listReads == 1
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            suggestedPeople().contains(PEER_B)
        }
        assertEquals(1, fixture.listReads)
    }

    /** A chat entering the live window while the list is hidden keeps its members and their picture permission. */
    @Test
    fun aChatEnteringTheLiveWindowWhileHiddenStillSuggestsItsMembers() {
        val state = fixture.suggestionsState()
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        composeRule.runOnIdle {
            val queuedPermission = suggestionPictures
            assertTrue("older chat allowed the picture", queuedPermission.allows(PEER_B))
            controller.setChatListVisible(false)
            controller.applyChatListRow(chatRow(OLDER))
            controller.applyLocalGroupDetails(group(OLDER), fixture.roster(PEER_B))
            assertTrue(controller.containsGroup(OLDER))
            assertTrue(state.chatListItems.none { it.group.groupIdHex == OLDER })
            assertTrue("the same queued permission follows the live row", queuedPermission.allows(PEER_B))
        }
        composeRule.waitForIdle()
        assertEquals(setOf(PEER_A, PEER_B), suggestedPeople().toSet())
        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertTrue("recomposed permission follows the live row", permission.allows(PEER_B))
            controller.applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            assertFalse("an archived chat no longer allows the picture", permission.allows(PEER_B))
            controller.applyLocalArchiveUpdate(group(OLDER))
            controller.applyLocalGroupDetails(group(OLDER), fixture.roster(PEER_B))
            assertTrue("an active chat allows the picture again", permission.allows(PEER_B))
            controller.foldGroupRecordForTest(group(OLDER).copy(selfMembership = SelfMembershipFfi.LEFT))
            assertFalse("a departed chat no longer allows the picture", permission.allows(PEER_B))
        }
    }

    /** A cold direct chat uses the current native peer for pictures before its roster settles. */
    @Test
    fun aRetainedDirectChatAllowsItsPresentedPeersPictureBeforeTheRosterArrives() {
        val roster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val state = fixture.suggestionsState(retainedRoster = roster::await)
        val controller = fixture.controllers.single()
        val row = presentedRow(LOADED)
        val direct =
            row.copy(
                row = row.row.copy(groupName = "", conversationKind = ChatConversationKindFfi.DIRECT),
                presentation = row.presentation.copy(peerId = PEER_C),
            )
        composeRule.runOnIdle {
            controller.replacePresentedChatRows(listOf(direct))
            controller.invalidateMemberCacheForGroup(LOADED)
        }
        collect(state)

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertFalse(controller.hasMemberSnapshot(LOADED))
            assertTrue("the native direct peer allows its picture", permission.allows(PEER_C))
            val replacement = direct.copy(presentation = direct.presentation.copy(peerId = PEER_A))
            controller.replacePresentedChatRows(listOf(replacement))
            assertFalse("the previous peer loses queued permission", permission.allows(PEER_C))
            assertTrue("the replacement peer allows its picture", permission.allows(PEER_A))
            controller.applyLocalArchiveUpdate(group(LOADED).copy(archived = true))
            assertFalse("an archived chat no longer allows the picture", permission.allows(PEER_A))
        }
    }

    /** A cold direct chat beyond the retained window can also prove its native peer. */
    @Test
    fun anOlderDirectChatAllowsItsPresentedPeersPictureBeforeTheRosterArrives() {
        val rosterRequested = CompletableDeferred<Unit>()
        val roster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val older = fixture.olderRow("", archived = false)
        val direct = older.copy(presentation = older.presentation.copy(peerId = PEER_B))
        val state =
            fixture.suggestionsState(
                olderName = "",
                presented = { listOf(presentedRow(LOADED), direct) },
                olderRoster = {
                    rosterRequested.complete(Unit)
                    roster.await()
                },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { rosterRequested.isCompleted }

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertFalse(controller.hasMemberSnapshot(OLDER))
            assertTrue("the native older direct peer allows its picture", permission.allows(PEER_B))
            controller.applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            assertFalse("an archived chat no longer allows the picture", permission.allows(PEER_B))
        }
    }

    /** A native join can refresh the suggestions even when the newly joined chat stays outside the window. */
    @Test
    fun aNativeJoinOutsideTheWindowAddsItsPeople() {
        var joined = false
        val state =
            fixture.suggestionsState(presented = {
                if (joined) {
                    listOf(presentedRow(LOADED), fixture.olderRow("Joined", archived = false))
                } else {
                    listOf(presentedRow(LOADED))
                }
            })
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 1 }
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
            val joined = events.revision == eventRevision + 1
            joined && fixture.listReads == 2 && suggestedPeople() == listOf(PEER_A, PEER_B)
        }
        assertEquals(retainedRevision, controller.materializedGroupsRevision)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** Several off-window changes across separate frames reread the whole list once, after the burst settles. */
    @Test
    fun anOffWindowBurstRefreshesTheOpenPickerOnce() {
        var joined = false
        val state =
            fixture.suggestionsState(presented = {
                if (joined) {
                    listOf(presentedRow(LOADED), fixture.olderRow("Joined", archived = false))
                } else {
                    listOf(presentedRow(LOADED))
                }
            })
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { fixture.listReads == 1 && suggestedPeople() == listOf(PEER_A) }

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
                composeRule.runOnIdle { assertEquals(1, fixture.listReads) }
            }
            composeRule.mainClock.advanceTimeBy(OFF_WINDOW_SETTLE_MS)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }
        assertEquals(2, fixture.listReads)
        assertFalse(controller.containsGroup(OLDER))
    }

    /** Retained chats suggest people even when an invite, departure or cold block list bars forwarding. */
    @Test
    fun retainedSuggestionsDoNotDependOnForwardEligibility() {
        val direct = chatRow(LOADED).copy(conversationKind = ChatConversationKindFfi.DIRECT, groupName = "")
        val state = fixture.suggestionsState(olderArchived = true, retainedRow = direct)
        val controller = fixture.controllers.single()
        val left = group(LEFT).copy(selfMembership = SelfMembershipFfi.REMOVED, welcomerAccountIdHex = PEER_B)
        val invite = group(INVITED).copy(pendingConfirmation = true, welcomerAccountIdHex = PEER_C)
        controller.applyChatListRow(chatRow(LEFT).copy(conversationKind = ChatConversationKindFfi.GROUP))
        controller.applyLocalGroupDetails(left, fixture.roster(PEER_B))
        controller.applyChatListRow(
            chatRow(INVITED).copy(conversationKind = ChatConversationKindFfi.GROUP, pendingConfirmation = true),
        )
        controller.applyLocalGroupDetails(invite, fixture.roster(PEER_C))
        state.runtimeMirrors.blocks.stop()
        assertTrue(state.runtimeMirrors.blocks.isBlockedOrUnresolved(ACCOUNT_REF, PEER_A))
        assertEquals(emptyList<String>(), controller.forwardTargets().map { it.group.groupIdHex })

        collect(state)
        assertEquals(setOf(PEER_A, PEER_B, PEER_C), suggestedPeople().toSet())
    }

    /** An unrelated block can withhold an unknown forward target without hiding its known message sender. */
    @Test
    fun anOlderSelfOnlyDmSuggestsItsSenderWhenSomeoneElseIsBlocked() {
        val older = fixture.olderRow(name = "", archived = false)
        val dm = older.copy(row = older.row.copy(lastMessage = messagePreview(PEER_B, 2uL)))
        val state =
            fixture.suggestionsState(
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
            fixture.suggestionsState(
                olderRosterById = { if (it == LEFT) fixture.roster(PEER_B) else fixture.roster(PEER_C) },
                presented = {
                    listOf(
                        departed.copy(row = departed.row.copy(selfMembership = SelfMembershipFfi.REMOVED)),
                        invited.copy(row = invited.row.copy(pendingConfirmation = true)),
                    )
                },
            )

        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_A, PEER_B, PEER_C) }
        composeRule.runOnIdle {
            assertFalse(suggestionPictures.allows(PEER_B))
            assertFalse(suggestionPictures.allows(PEER_C))
        }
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
        val state = fixture.suggestionsState(profileRefresh = { requests.add(it) }, presented = { rows })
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

    /** Share user fills a retained roster invalidated behind it while the chat list stays hidden. */
    @Test
    fun aHiddenRetainedChatSuggestsItsReplacementRoster() {
        val retainedRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        var retainedReads = 0
        val state =
            fixture.suggestionsState(
                retainedRoster = {
                    retainedReads++
                    retainedRoster.await()
                },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.setChatListVisible(false)
            controller.invalidateMemberCacheForGroup(LOADED)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) { retainedReads == 1 && suggestedPeople() == listOf(PEER_B) }
        composeRule.runOnIdle { retainedRoster.complete(fixture.roster(PEER_C)) }
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().toSet() == setOf(PEER_B, PEER_C) }
        assertEquals(1, fixture.listReads)
        assertEquals(1, retainedReads)
    }

    /** A hidden chat list may keep its old rows while Share user follows the current archive state. */
    @Test
    fun shareUserDropsTheContactOfARetainedChatArchivedWhileListIsHidden() {
        val state = fixture.suggestionsState()
        val controller = fixture.controllers.single()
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
        var older = fixture.roster(PEER_B)
        val state = fixture.suggestionsState(olderRoster = { older })
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        older = fixture.roster(PEER_C)
        composeRule.runOnIdle {
            controller.foldGroupRecordForTest(group(OLDER).copy(name = "Older group"))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            suggestedPeople() == listOf(PEER_A, PEER_C)
        }
        assertEquals(1, fixture.listReads)
    }

    /** Older-chat suggestions stay visible while a window change triggers a fresh account-wide read. */
    @Test
    fun olderPeopleStaySuggestedDuringAReread() {
        val secondRead = CompletableDeferred<List<PresentedChatRowFfi>>()
        val state =
            fixture.suggestionsState(
                presented = {
                    if (fixture.listReads == 1) {
                        listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived = false))
                    } else {
                        secondRead.await()
                    }
                },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.removeChatRow("c4".repeat(32), removal = MembershipRemoval.LocalDeletion)
            controller.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            fixture.listReads == 2
        }
        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())

        secondRead.complete(listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived = false)))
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
            fixture.suggestionsState(
                olderRoster = {
                    if (++reads == 1) error("temporary first roster read failure")
                    fixture.roster(PEER_B)
                },
            )
        val controller = fixture.controllers.single()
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
            fixture.suggestionsState(
                olderRoster = {
                    reads++
                    when (reads) {
                        1 -> fixture.roster(PEER_B)
                        2 -> reread.await()
                        else -> fixture.roster(PEER_C)
                    }
                },
            )
        val controller = fixture.controllers.single()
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
            fixture.suggestionsState(
                presented = {
                    if (fixture.listReads == 1) {
                        listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived = false))
                    } else {
                        secondRead.await()
                    }
                },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestedPeople() == listOf(PEER_A, PEER_B) }

        composeRule.runOnIdle {
            controller.removeChatRow(OLDER, removal = removal)
            controller.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            fixture.listReads == 2 && suggestedPeople() == listOf(PEER_A)
        }

        secondRead.completeExceptionally(IllegalStateException("read failed"))
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** Renders the suggestions as every people picker does. */
    private fun collect(state: WhiteNoiseAppState) {
        composeRule.setContent {
            val result = rememberRecipientSuggestions(state, state.activeAccount?.accountIdHex)
            suggestions = result.candidates
            suggestionPictures = result.pictures
        }
        composeRule.waitForIdle()
    }

    private fun suggestedPeople() = suggestions.map { it.accountIdHex }

    private companion object {
        const val WAIT_MS = 5_000L
        val LEFT = "c4".repeat(32)
        val INVITED = "c5".repeat(32)
        val PEER_C = "d7".repeat(32)
    }
}
