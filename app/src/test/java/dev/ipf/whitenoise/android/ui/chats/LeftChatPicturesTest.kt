package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.declineInviteWithConsent
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage.Companion.PICTURE_COLOR
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage.Companion.solidPicture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.STORED_PICTURE_REQUEST
import dev.ipf.whitenoise.android.ui.conversation.composer.MentionPicker
import dev.ipf.whitenoise.android.ui.conversation.messages.wideBubbleSenderPhoto
import dev.ipf.whitenoise.android.ui.conversation.saveWideDevice
import dev.ipf.whitenoise.android.ui.group.RemovalPeople
import dev.ipf.whitenoise.android.ui.group.TransferAdminSheet
import dev.ipf.whitenoise.android.ui.share.chatRow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A chat the user left or was removed from, or an invitation they declined, shows initials everywhere and asks nobody
 * for a picture (#6279). Draws every place of the chat and records the real requests, with a joined chat as control.
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class LeftChatPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val fixture get() = stage.fixture
    private val checks get() = stage.checks

    /** Releases the open chat, the private photo and the image loader. */
    @After
    fun tearDown() = stage.close()

    /** No place of a group the user left asks for the group's picture or a person's. */
    @Test
    fun aLeftGroupRequestsNoPictureAnywhere() {
        val chat = stage.open(direct = false) { left().copy(avatarUrl = GROUP_PICTURE_URL) }
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, stage.requestsOf(groupPicturePlaces, chat))
    }

    /** The same for a group another member removed the user from. */
    @Test
    fun aGroupTheUserWasRemovedFromRequestsNoPictureAnywhere() {
        val chat = stage.open(direct = false) { removed().copy(avatarUrl = GROUP_PICTURE_URL) }
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, stage.requestsOf(groupPicturePlaces, chat))
    }

    /** Somebody whose device was removed is still in the chat with another one, so nothing is withheld. */
    @Test
    fun aGroupThatOnlyThisDeviceIsGoneFromRequestsItsPictures() {
        val chat =
            stage.open(direct = false) {
                accepted().copy(avatarUrl = GROUP_PICTURE_URL, selfMembership = SelfMembershipFfi.DEVICE_REMOVED)
            }
        stage.show(chat) { stage.HeaderAndSender(it) }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
    }

    /** The same places of a joined group ask for exactly the pictures the tests above withhold. */
    @Test
    fun aJoinedGroupRequestsItsPictures() {
        val chat = stage.open(direct = false) { accepted().copy(avatarUrl = GROUP_PICTURE_URL) }
        stage.assertAllRequested(groupPicturePlaces, chat)
    }

    /** Neither the header nor chat info of a direct chat the user left asks for the other person's picture. */
    @Test
    fun aLeftDirectChatRequestsNoPicture() {
        val chat = stage.open { left() }.also { it.window.install(inviterHeader()) }
        assertEquals(directPicturePlaces.associate { it.name to NONE }, stage.requestsOf(directPicturePlaces, chat))
    }

    /** The same for a direct chat whose other person removed the user. */
    @Test
    fun aDirectChatTheUserWasRemovedFromRequestsNoPicture() {
        val chat = stage.open { removed() }.also { it.window.install(inviterHeader()) }
        assertEquals(directPicturePlaces.associate { it.name to NONE }, stage.requestsOf(directPicturePlaces, chat))
    }

    /** The header and chat info of a joined direct chat ask for the other person's picture. */
    @Test
    fun aJoinedDirectChatRequestsThePersonsPicture() {
        val chat = stage.open { accepted() }.also { it.window.install(inviterHeader()) }
        stage.assertAllRequested(directPicturePlaces, chat)
    }

    /** The photo inside a wide group bubble follows the chat: initials once left, a picture while joined. */
    @Test
    fun theInlineSenderPhotoFollowsTheChat() {
        val chat = stage.open(direct = false) { left() }
        chat.appState.saveWideDevice(true)
        stage.show(chat) { checkNotNull(wideBubbleSenderPhoto(it, it.appState, INVITER, mine = false))(20.dp) }
        checks.assertNone()

        composeRule.runOnIdle { chat.group = fixture.accepted() }
        checks.await(PICTURE_URL)
    }

    /** MDK is not asked either: it downloads neither the picture it selected for the row nor the group's own image. */
    @Test
    fun aLeftChatAsksMdkForNoPicture() {
        val chat = stage.open(direct = false) { left() }
        stage.storeInMdk(chat.group)
        val chats = stage.attachChatList(chat.group)
        var joined by mutableStateOf(false)
        stage.show(chat) {
            val group = if (joined) fixture.accepted() else fixture.left()
            Column {
                stage.RowPicture(fixture.row(group).copy(selectedAvatarAsset = inviterPicture(stored = false)))
                stage.RowPicture(fixture.row(group.copy(imageHashHex = "77".repeat(32))))
            }
        }
        checks.assertNone()

        composeRule.runOnIdle {
            stage.storeInMdk(fixture.accepted())
            chats.applyChatListRow(fixture.chatListRow(fixture.accepted()))
            chats.applyLocalGroupUpdate(fixture.accepted())
            joined = true
        }
        checks.await(STORED_PICTURE_REQUEST, GROUP_IMAGE_REQUEST)
    }

    /**
     * Leaving while the chat is open: the first frame that knows about it shows initials instead of both pictures, and
     * nothing asks for them again.
     */
    @Test
    fun leavingAnOpenChatShowsInitialsAtOnceAndStopsRequests() = assertInitialsAtOnce { left() }

    /** The same when another member removes the user while the chat is open. */
    @Test
    fun aRemovalShowsInitialsInTheOpenChatAtOnceAndStopsRequests() = assertInitialsAtOnce { removed() }

    /** Checks the open chat's first frame that knows the user is [gone], and what the chat asks for afterwards. */
    private fun assertInitialsAtOnce(gone: InvitedProfileFixture.() -> AppGroupRecordFfi) {
        val chat = stage.open(direct = false) { accepted().copy(avatarUrl = GROUP_PICTURE_URL) }
        stage.show(chat) {
            val left = it.group.selfMembership != SelfMembershipFfi.MEMBER
            Column {
                Box(Modifier.size(8.dp).background(if (left) Color(LEFT_COLOR) else Color.Transparent))
                stage.HeaderAndSender(it)
            }
        }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        assertTrue("both pictures are on the screen", stage.pixels(PICTURE_COLOR) > 0)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { chat.applyGroupState(fixture.gone().copy(avatarUrl = GROUP_PICTURE_URL)) }
        repeat(10) { if (stage.pixels(LEFT_COLOR) == 0) composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("the screen knows that the user is gone", stage.pixels(LEFT_COLOR) > 0)
        assertEquals("the first frame after that", 0, stage.pixels(PICTURE_COLOR))

        composeRule.mainClock.autoAdvance = true
        checks.startOver()
        checks.assertNone()
        assertEquals("the chat once it settled", 0, stage.pixels(PICTURE_COLOR))
    }

    /** A picture MDK already stores for a sender is not drawn either, so the chat shows initials throughout. */
    @Test
    fun aStoredSenderPictureIsNotDrawnInALeftChat() {
        val chat = stage.open(direct = false) { accepted() }
        val stored = inviterPicture(stored = true)
        chat.window.install(frameWith(stored))
        AvatarImageLoader.putCached(checkNotNull(stored.cacheKey(ACCOUNT_REF)), solidPicture())
        stage.show(chat) { stage.Sender(it) }
        assertTrue("a joined chat draws the stored picture", stage.pixels(PICTURE_COLOR) > 0)

        composeRule.runOnIdle { chat.applyGroupState(fixture.left()) }
        checks.settle()
        assertEquals(0, stage.pixels(PICTURE_COLOR))
    }

    /** A new invitation to a chat the user left still waits for the answer, and joining again loads the pictures. */
    @Test
    fun aNewInvitationWaitsAndJoiningAgainLoads() = assertJoiningAgainLoads { left() }

    /** Somebody who was removed gets their pictures back the same way, with the chat still open. */
    @Test
    fun beingAddedBackWaitsAndJoiningAgainLoads() = assertJoiningAgainLoads { removed() }

    /** Invites the user who is [gone] again with the chat open, and lets them join. */
    private fun assertJoiningAgainLoads(gone: InvitedProfileFixture.() -> AppGroupRecordFfi) {
        lateinit var invited: InvitedProfileFixture
        val group: InvitedProfileFixture.() -> AppGroupRecordFfi = { gone().copy(avatarUrl = GROUP_PICTURE_URL) }
        val chat =
            stage.open(
                direct = false,
                joined = { invited.reinvited().copy(avatarUrl = GROUP_PICTURE_URL, pendingConfirmation = false) },
                group = group,
            )
        invited = fixture
        stage.show(chat) { stage.HeaderAndSender(it) }
        checks.assertNone("before the invitation")
        composeRule.runOnIdle { chat.applyGroupState(invited.reinvited().copy(avatarUrl = GROUP_PICTURE_URL)) }
        assertTrue("the new invitation is open", chat.group.pendingConfirmation)
        checks.assertNone("an unanswered invitation")

        composeRule.runOnIdle { stage.scope.launch { chat.acceptInvite(notify = false) } }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
    }

    /** The user's own photo of a person comes from this device, so a left chat keeps it in its row and its messages. */
    @Test
    fun aPrivatePhotoStaysInALeftChat() {
        val chat = stage.open { left() }
        fixture.savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(android.graphics.Color.BLUE)))
        val photo = checkNotNull(fixture.state.contactAvatarSource(INVITER, ACCOUNT_REF))
        assertTrue(PrivateContactAvatarLoader.isPrivate(photo))
        AvatarImageLoader.clearStoredAvatars()
        var row by mutableStateOf(true)
        stage.show(chat) {
            if (row) stage.RowPicture(fixture.row(fixture.left())) else stage.Sender(it)
        }
        checks.settleUntil("the row draws the private photo") { stage.pixels(android.graphics.Color.BLUE) > 0 }
        composeRule.runOnIdle { row = false }
        checks.settleUntil("the sender draws the private photo") { stage.pixels(android.graphics.Color.BLUE) > 0 }
        checks.assertNone()
    }

    /** The row in the chat list follows MDK without a restart: removed, invited again and joined again. */
    @Test
    fun theRowLoadsAgainOnceTheUserIsBack() {
        val chat = stage.open(direct = false) { removed().copy(avatarUrl = GROUP_PICTURE_URL) }
        val chats = stage.attachChatList(chat.group)
        stage.show(chat) { (chats.items + chats.archivedItems).forEach { stage.RowPicture(it) } }
        checks.assertNone("removed")
        val invitation = fixture.reinvited().copy(avatarUrl = GROUP_PICTURE_URL)
        composeRule.runOnIdle { stage.knownFrom(invitation) }
        checks.assertNone("invited again")
        composeRule.runOnIdle { stage.knownFrom(invitation.copy(pendingConfirmation = false)) }
        checks.await(GROUP_PICTURE_URL)
    }

    /** The same person in another chat that is still joined loads as before, beside the chat the user left. */
    @Test
    fun theSamePersonInAJoinedChatStillLoads() {
        val chat = stage.open { left() }
        val joined = fixture.accepted().copy(groupIdHex = "88".repeat(32))
        stage.attachChatList(chat.group)
        composeRule.runOnIdle { stage.knownFrom(joined) }
        var other by mutableStateOf(false)
        stage.show(chat) {
            Column {
                stage.RowPicture(fixture.row(fixture.left()))
                if (other) stage.RowPicture(fixture.row(joined))
            }
        }
        checks.assertNone()

        composeRule.runOnIdle { other = true }
        checks.await(PICTURE_URL)
    }

    /**
     * Declining moves the invitation to Archived as a chat the user left. The app shows that before MDK's own record
     * of it arrives, and the row asks for no picture in between.
     */
    @Test
    fun aDeclinedInvitationRequestsNothingBeforeMdkReportsIt() {
        val invitation: InvitedProfileFixture.() -> AppGroupRecordFfi = {
            invitation().copy(avatarUrl = GROUP_PICTURE_URL)
        }
        val chat = stage.open(direct = false, group = invitation)
        val chats = ChatsController(chat.appState, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
        chat.appState.attachChatsController(chats)
        try {
            chats.applyChatListRow(
                chatRow(GROUP).copy(pendingConfirmation = true, avatarUrl = GROUP_PICTURE_URL),
            )
            chats.applyLocalGroupUpdate(chat.group)
            stage.native.group = chat.group
            stage.show(chat) { chats.archivedItems.forEach { stage.RowPicture(it) } }
            assertEquals(emptyList<ChatListItem>(), chats.archivedItems)

            composeRule.runOnIdle { stage.scope.launch { chat.declineInviteWithConsent(null) } }
            checks.settleUntil("the declined chat is in Archived") {
                composeRule.runOnIdle { chats.recompute(scheduleBackgroundEnrichment = false) }
                chats.archivedItems.isNotEmpty()
            }
            val declined = chats.archivedItems.single().group
            assertFalse(declined.pendingConfirmation)
            checks.assertNone()
            assertEquals(SelfMembershipFfi.LEFT, declined.selfMembership)
        } finally {
            chat.appState.attachChatsController(null)
            chats.onCleared()
        }
    }

    /** Every participant surface with a projected identity asks MDK, even after the profile URL is known. */
    @Test
    fun heldParticipantUsesOnlyNativeDemandOnEveryMemberRow() {
        val chat = stage.open(direct = false) { accepted().copy(admins = listOf(ACCOUNT)) }
        val held = inviterPicture(stored = false).copy(acquisition = AvatarAcquisitionStateFfi.HELD_FOR_POLICY)
        chat.window.install(frameWith(held))
        val places = memberPlaces()
        val requests = stage.requestsOf(places, chat)
        assertEquals(places.associate { it.name to setOf(STORED_PICTURE_REQUEST) }, requests)
    }

    /** A silent member with no projected target retains the existing preview, including on the poll sheet. */
    @Test
    fun memberWithoutWindowIdentityKeepsThePublicPreview() {
        val chat = stage.open(direct = false) { accepted().copy(admins = listOf(ACCOUNT)) }
        stage.assertAllRequested(memberPlaces(), chat)
    }

    /** A native selection with readable bytes is drawn on the actual member row. */
    @Test
    fun rosterShowsStoredMemberPixelsWithoutFetchingTheUrl() {
        val chat = stage.open(direct = false) { accepted() }
        val stored = inviterPicture(stored = true)
        chat.window.install(frameWith(stored))
        AvatarImageLoader.putCached(checkNotNull(stored.cacheKey(ACCOUNT_REF)), solidPicture())
        val roster = groupPicturePlaces.single { it.name == "member list" }
        stage.show(chat, roster.draw)
        stage.awaitShown(roster)
        assertTrue(stage.pixels(PICTURE_COLOR) > 0)
        checks.assertNone()
    }

    private fun memberPlaces(): List<ChatPicturePlace> {
        val candidate = MentionComposer.Candidate(INVITER, "npub1alice", "Alice", avatarUrl = PICTURE_URL)
        val member = AppGroupMemberRecordFfi(INVITER, null, false)
        val existing = setOf("member list", "shared voice message", "poll votes")
        return groupPicturePlaces.filter { it.name in existing } +
            listOf(
                ChatPicturePlace("transfer", PICTURE_URL, alice) {
                    TransferAdminSheet(it, it.appState, busy = false, onPick = {}, onDismiss = {})
                },
                ChatPicturePlace("remove", PICTURE_URL, alice) { RemovalPeople(it, listOf(member)) },
                ChatPicturePlace("mention", PICTURE_URL, alice) { MentionPicker(listOf(candidate), onPick = {}) },
            )
    }

    /** A conversation window whose sender is the inviter with the picture [stored]. */
    private fun frameWith(stored: AvatarAssetFfi) =
        MarmotWindowTestFakes.conversationFrame("Book club").copy(
            identities =
                mapOf(
                    INVITER to
                        ConversationIdentityFfi(
                            accountIdHex = INVITER,
                            displayName = "Alice",
                            avatar = SelectedAvatarFfi.Placeholder(INVITER, PresentationSourceFfi.PEER_FALLBACK),
                            hasCachedProfile = true,
                            avatarAsset = stored,
                        ),
                ),
        )

    private companion object {
        val NONE = emptySet<String>()

        // Opaque green, which a test draws once its chat is left.
        const val LEFT_COLOR = 0xFF00FF00.toInt()
    }
}
