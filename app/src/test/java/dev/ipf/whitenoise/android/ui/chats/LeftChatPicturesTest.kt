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
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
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
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.STORED_PICTURE_REQUEST
import dev.ipf.whitenoise.android.ui.conversation.messages.wideBubbleSenderPhoto
import dev.ipf.whitenoise.android.ui.conversation.saveWideDevice
import dev.ipf.whitenoise.android.ui.share.chatRow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A chat the user left, or an invitation they declined, shows initials everywhere and asks nobody for a picture
 * (#6279). Draws every place of the chat and records the real requests, with a joined chat as the control.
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

    /** The same places of a joined group ask for exactly the pictures the test above withholds. */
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
            chat.group = fixture.accepted()
            joined = true
        }
        checks.await(STORED_PICTURE_REQUEST, GROUP_IMAGE_REQUEST)
    }

    /**
     * Leaving while the chat is open: the first frame that knows about it shows initials instead of both pictures, and
     * nothing asks for them again.
     */
    @Test
    fun leavingAnOpenChatShowsInitialsAtOnceAndStopsRequests() {
        val chat = stage.open(direct = false) { accepted().copy(avatarUrl = GROUP_PICTURE_URL) }
        stage.show(chat) {
            val left = it.group.selfMembership == SelfMembershipFfi.LEFT
            Column {
                Box(Modifier.size(8.dp).background(if (left) Color(LEFT_COLOR) else Color.Transparent))
                stage.HeaderAndSender(it)
            }
        }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        assertTrue("both pictures are on the screen", stage.pixels(PICTURE_COLOR) > 0)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { chat.applyGroupState(fixture.left().copy(avatarUrl = GROUP_PICTURE_URL)) }
        repeat(10) { if (stage.pixels(LEFT_COLOR) == 0) composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("the screen knows that the user left", stage.pixels(LEFT_COLOR) > 0)
        assertEquals("the first frame after leaving", 0, stage.pixels(PICTURE_COLOR))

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
    fun aNewInvitationWaitsAndJoiningAgainLoads() {
        lateinit var invited: InvitedProfileFixture
        val group: InvitedProfileFixture.() -> AppGroupRecordFfi = { left().copy(avatarUrl = GROUP_PICTURE_URL) }
        val chat =
            stage.open(
                direct = false,
                joined = { invited.reinvited().copy(avatarUrl = GROUP_PICTURE_URL, pendingConfirmation = false) },
                group = group,
            )
        invited = fixture
        stage.show(chat) { stage.HeaderAndSender(it) }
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
        stage.show(chat) {
            Column {
                stage.RowPicture(fixture.row(fixture.left()))
                stage.Sender(it)
            }
        }
        repeat(20) { if (AvatarImageLoader.peek(photo) == null) checks.settle() }
        assertNotNull(AvatarImageLoader.peek(photo))
        checks.assertNone()
    }

    /** The same person in another chat that is still joined loads as before, beside the chat the user left. */
    @Test
    fun theSamePersonInAJoinedChatStillLoads() {
        val chat = stage.open { left() }
        var other by mutableStateOf(false)
        stage.show(chat) {
            Column {
                stage.RowPicture(fixture.row(fixture.left()))
                if (other) stage.RowPicture(fixture.row(fixture.accepted().copy(groupIdHex = "88".repeat(32))))
            }
        }
        checks.assertNone()

        composeRule.runOnIdle { other = true }
        checks.await(PICTURE_URL)
    }

    /** A chat another member removed the user from is not part of this rule and loads as before. */
    @Test
    fun aChatTheUserWasRemovedFromIsUnchanged() {
        val chat = stage.open(direct = false) { removed() }
        stage.show(chat) { stage.Sender(it) }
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
            repeat(20) {
                checks.settle()
                composeRule.runOnIdle { chats.recompute(scheduleBackgroundEnrichment = false) }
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
