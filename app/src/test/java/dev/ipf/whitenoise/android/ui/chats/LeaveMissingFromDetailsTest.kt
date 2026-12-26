package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.encryptedGroupIdentityLoader
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.setArchived
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.state.withLeaveOf
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * MDK leaves a leave request out when it answers a read of a group's details or a change of the group, whether the
 * request waits for the relays or is held back. Only its rows and its streams report the request, so such an answer
 * neither starts nor stops the chat's pictures (#6279). [PendingInviteAvatarFetchGuardTest] is the gate that owns the
 * rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class LeaveMissingFromDetailsTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val fixture get() = stage.fixture
    private val native get() = stage.native
    private val checks get() = stage.checks

    /** Releases the open chat, its chat list and the image loader. */
    @After
    fun tearDown() = stage.close()

    /**
     * The leave of the only admin is held back, so the user is still a member. Chat info reads the details, which only
     * say that they left. Every place still loads its picture afterwards, the member list included, and also when chat
     * info was opened a second time.
     */
    @Test
    fun aHeldBackLeaveKeepsEveryPictureAfterChatInfoWasOpened() {
        val chat = stage.open(direct = false) { leaveHeldBack().withPicture() }
        stage.attachChatList(chat.group)
        native.group = fixture.left().withPicture()
        repeat(2) {
            openChatInfo(chat)
            stage.assertAllRequested(groupPicturePlaces, chat)
        }
    }

    /** The hold can be reported while chat info is open, after it has read the details. The pictures come back then. */
    @Test
    fun aHoldReportedAfterChatInfoWasOpenedBringsThePicturesBack() {
        val chat = stage.open(direct = false) { published().withPicture() }
        val chats = stage.attachChatList(chat.group)
        native.group = fixture.left().withPicture()
        openChatInfo(chat)
        assertNothingRequested(chat)

        val held = fixture.leaveHeldBack().withPicture()
        composeRule.runOnIdle {
            chat.applyGroupState(held)
            chats.applyChatListRow(fixture.chatListRow(held))
            chats.foldGroupRecordForTest(held)
        }
        openChatInfo(chat)
        stage.assertAllRequested(groupPicturePlaces, chat)
    }

    /**
     * MDK keeps the user a member while their leave waits for the relays, so without the request the details look like
     * those of a joined chat. The open page still asks for nothing, also when the chat list has not loaded this chat.
     */
    @Test
    fun aWaitingLeaveStaysSilentAfterChatInfoWasOpened() {
        val chat = stage.open(direct = false) { leaving().withPicture() }
        native.group = fixture.accepted().withPicture()
        openChatInfo(chat)
        assertNothingRequested(chat)
    }

    /**
     * MDK answers an archive with the record it keeps in memory, which can still call the user a member after they
     * left. The page asks for nothing until MDK's stream reports the group again.
     */
    @Test
    fun archivingALeftChatRequestsNothing() {
        val chat = stage.open(direct = false) { left().withPicture() }
        native.group = fixture.accepted().withPicture()
        archive(chat)
        assertNothingRequested(chat)
    }

    /** The same answer without the held-back leave takes no picture away, on the page and in the chat list. */
    @Test
    fun archivingAChatWhoseLeaveIsHeldBackKeepsItsPictures() {
        val chat = stage.open(direct = false) { leaveHeldBack().withPicture() }
        val chats = stage.attachChatList(chat.group)
        native.group = fixture.left().withPicture()
        archive(chat)
        composeRule.runOnIdle { chats.recompute(scheduleBackgroundEnrichment = false) }
        val row = chats.archivedItems.single()
        assertTrue("the row still shows the held-back leave", row.group.leaveBlocked)
        stage.assertAllRequested(groupPicturePlaces, chat)
    }

    /**
     * A notification can arrive while no chat list is loaded. The group's own picture on its card follows MDK's row,
     * because the details would say that a waiting leave is a joined chat and a held-back one a left chat.
     */
    @Test
    fun aNotificationLoadsTheGroupsPictureByMdksRow() {
        val withImage: AppGroupRecordFfi.() -> AppGroupRecordFfi = { copy(imageHashHex = "77".repeat(32)) }
        stage.open(direct = false) { accepted() }
        val joined = fixture.accepted().withImage()
        val left = fixture.left().withImage()
        assertEquals("joined", GROUP_IMAGE, cardRequests(details = joined, row = joined))
        assertEquals("the leave waits", NONE, cardRequests(details = joined, row = fixture.leaving().withImage()))
        assertEquals("held back", GROUP_IMAGE, cardRequests(details = left, row = fixture.leaveHeldBack().withImage()))
        assertEquals("left", NONE, cardRequests(details = left, row = left))
        assertEquals("the row cannot be read", NONE, cardRequests(details = joined, row = null))
    }

    /** An unanswered invitation reported by the row must also be reflected in the adopted group. */
    @Test
    fun adoptingAnInvitationKeepsPicturesWithheld() {
        stage.open(direct = false) { accepted() }
        val joined = fixture.accepted()
        val invitation = joined.withLeaveOf(fixture.chatListRow(fixture.invitation()))
        assertTrue(invitation.pendingConfirmation)
        assertEquals(joined, invitation.withLeaveOf(fixture.chatListRow(joined)))
    }

    /** MDK can remove a user after preparing the card, while no page or list is observing the chat. */
    @Test
    fun aCardChecksMembershipAgainWhenItsPictureIsRequested() {
        stage.open(direct = false) { accepted() }
        val loader = preparedCard()
        native.row = { fixture.chatListRow(fixture.removed()) }
        runBlocking { loader() }
        checks.assertNone()
    }

    /** A page that heard of the departure before the list still vetoes the card after the page closes. */
    @Test
    fun aCardRemembersTheDepartureOfItsClosedPage() {
        val chat = stage.open(direct = false) { accepted() }
        stage.attachChatList(chat.group)
        fixture.state.attachConversationController(chat)
        val loader = preparedCard()
        composeRule.runOnIdle {
            chat.applyGroupState(fixture.left())
            fixture.state.detachConversationController(chat)
            chat.onCleared()
        }
        runBlocking { loader() }
        checks.assertNone()
    }

    /** Constructs the real late loader while the notification's group is still joined. */
    private fun preparedCard(): suspend () -> android.graphics.Bitmap? {
        stage.storeInMdk(fixture.accepted().copy(imageHashHex = "77".repeat(32)))
        val update = stateBNotificationUpdate().copy(accountRef = ACCOUNT_REF, groupIdHex = GROUP, isDm = false)
        return checkNotNull(runBlocking { fixture.state.encryptedGroupIdentityLoader(update) })
    }

    /** What the late picture of a card asks for while MDK answers with [details] and [row], or has no row. */
    private fun cardRequests(
        details: AppGroupRecordFfi,
        row: AppGroupRecordFfi?,
    ): Set<String> {
        stage.storeInMdk(details, row ?: details)
        if (row == null) native.row = { null }
        checks.startOver()
        val update = stateBNotificationUpdate().copy(accountRef = ACCOUNT_REF, groupIdHex = GROUP, isDm = false)
        runBlocking { fixture.state.encryptedGroupIdentityLoader(update)?.invoke() }
        checks.settle()
        return checks.all()
    }

    /** Draws the real chat info of [chat] until it has read the details. */
    private fun openChatInfo(chat: ConversationController) {
        val before = native.detailsReads.get()
        stage.requestsOf(groupPicturePlaces.filter { it.name == "chat info" }, chat)
        checks.settleUntil("chat info read the details") { native.detailsReads.get() > before }
        assertNotNull("the answer was applied", chat.managementState)
    }

    /** Checks that no place of [chat] asks for a picture. */
    private fun assertNothingRequested(chat: ConversationController) =
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, stage.requestsOf(groupPicturePlaces, chat))

    /** Archives [chat] from its page. */
    private fun archive(chat: ConversationController) {
        var archived: Boolean? = null
        composeRule.runOnUiThread { stage.scope.launch { archived = chat.setArchived(true) } }
        checks.settleUntil("MDK answered the archive") { archived != null }
        assertEquals("the chat is archived", true, archived)
        assertTrue("and the page shows it", chat.group.archived)
    }

    /** The group after MDK published the leave, which still waits for another member to commit it. */
    private fun InvitedProfileFixture.published() = left().copy(leaveRequestPending = true, leaveRequestedAtMs = 1uL)

    /** The group with a picture of its own, which its host serves. */
    private fun AppGroupRecordFfi.withPicture() = copy(avatarUrl = GROUP_PICTURE_URL)

    private companion object {
        val NONE = emptySet<String>()
        val GROUP_IMAGE = setOf(GROUP_IMAGE_REQUEST)
    }
}
