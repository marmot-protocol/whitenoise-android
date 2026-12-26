package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.encryptedGroupAvatarCacheKey
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.leaveGroup
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.BANNER_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Only a few pictures download at once, and a waiting one runs on after its place has left the screen. When its turn
 * comes, the chat it belongs to may no longer be one whose pictures the app requests (#6279), so it asks again.
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class QueuedChatPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val elsewhere = HeldPictureDownloads(stage.scope)
    private val fixture get() = stage.fixture
    private val native get() = stage.native
    private val checks get() = stage.checks

    /** Lets every held download end, then releases the open chat and the image loader. */
    @After
    fun tearDown() {
        elsewhere.release()
        stage.close()
    }

    /** Leaving closes the chat while pictures of every place wait. Once their turn comes, none is requested. */
    @Test
    fun noPlaceDownloadsAPictureThatWaitedWhenTheUserLeft() {
        val chat = open()
        val asked = askedWhenTheirTurnCame(chat) { chat.applyGroupState(fixture.left().withPicture()) }
        assertEquals(queuedPlaces.associate { it.name to NONE }, asked)
    }

    /** The same places of a chat the user stays in get their pictures, also after they left the screen. */
    @Test
    fun everyPlaceOfAJoinedChatStillGetsAPictureThatWaited() {
        val asked = askedWhenTheirTurnCame(open()) {}
        assertEquals(queuedPlaces.associate { it.name to setOf(it.picture) }, asked)
    }

    /** A closed page hears nothing any more, so the chat list's record of the leave has to stop its downloads. */
    @Test
    fun aClosedChatsWaitingPicturesFollowTheChatList() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        assertEquals(
            NONE,
            waitingRequests({ stage.HeaderAndSender(chat) }, PICTURE_URL, GROUP_PICTURE_URL) {
                chats.foldGroupRecordForTest(fixture.leaving().withPicture())
            },
        )
        assertEquals(false, chat.group.leaveRequestPending)
    }

    /**
     * A picture whose turn comes while MDK still records the leave is not requested. If the leave is refused, the
     * place that is still on the screen asks once more.
     */
    @Test
    fun aPictureTurnedDownDuringARefusedLeaveLoadsAfterAll() {
        val chat = open()
        stage.attachChatList(chat.group)
        val answer = CompletableDeferred<Unit>()
        native.leave = { answer.await() }
        val asked =
            waitingRequests({ stage.Sender(chat) }, PICTURE_URL, closes = false) {
                stage.scope.launch { chat.leaveGroup() }
            }
        assertEquals(NONE, asked)

        answer.completeExceptionally(IllegalStateException("the relays are not reachable"))
        repeat(20) { if (PICTURE_URL !in checks.all()) checks.settle() }
        assertTrue("the user is still a member", PICTURE_URL in checks.all())
    }

    /** The row of a chat the user leaves while its picture waits. */
    @Test
    fun aRowsWaitingPictureFollowsItsChat() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        assertEquals(
            NONE,
            waitingRequests({ chats.items.forEach { stage.RowPicture(it) } }, GROUP_PICTURE_URL) {
                chats.foldGroupRecordForTest(fixture.left().withPicture())
            },
        )
    }

    /**
     * Leave and delete takes the chat off the list while its picture waits. MDK's group stream has not reported the
     * leave by then and never will, so the row MDK confirmed the leave with has to stop the download.
     */
    @Test
    fun aDeletedChatsWaitingPictureIsNotRequested() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        native.group = chat.group
        native.row = { fixture.chatListRow(fixture.left().withPicture()) }
        assertEquals(
            NONE,
            waitingRequests({ chats.items.forEach { stage.RowPicture(it) } }, GROUP_PICTURE_URL) {
                stage.scope.launch { chats.leaveAndDeleteFromChatList(GROUP) }
            },
        )
        assertEquals("the chat is gone", emptyList<String>(), chats.items.map { it.group.groupIdHex })
    }

    /** One group image downloads at a time, so the image MDK would decrypt for the header waits longest. */
    @Test
    fun aGroupsOwnImageFollowsItsChat() {
        val withImage: AppGroupRecordFfi.() -> AppGroupRecordFfi = { copy(imageHashHex = "77".repeat(32)) }
        val chat = open { accepted().withImage() }
        val key = checkNotNull(encryptedGroupAvatarCacheKey(ACCOUNT_REF, chat.group))
        val waits = { GroupAvatarImageLoader.isInFlightForTest(key) }
        assertEquals(
            NONE,
            waitingRequests({ stage.HeaderAndSender(chat) }, PICTURE_URL, alsoWaits = waits) {
                chat.applyGroupState(fixture.left().withImage())
            },
        )
        composeRule.runOnIdle { chat.group = fixture.accepted().withImage() }
        assertEquals(
            setOf(GROUP_IMAGE_REQUEST, PICTURE_URL),
            waitingRequests({ stage.HeaderAndSender(chat) }, PICTURE_URL, alsoWaits = waits) {},
        )
    }

    /** The picture and the banner of a profile the user opened from the chat. */
    @Test
    fun aProfilesPictureAndBannerFollowTheChat() {
        val chat = open()
        assertEquals(setOf(PICTURE_URL, BANNER_URL), profileRequests(chat) {})
        assertEquals(NONE, profileRequests(chat) { chat.applyGroupState(fixture.left().withPicture()) })
    }

    /** A photo of the user's own that is gone falls back to the published picture, which waits like any other. */
    @Test
    fun thePublishedPictureBehindALostPhotoFollowsTheChat() {
        val chat = open()
        fixture.savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(android.graphics.Color.BLUE)))
        val photo = checkNotNull(fixture.state.contactAvatarSource(INVITER, ACCOUNT_REF))
        assertTrue(PrivateContactAvatarLoader.isPrivate(photo))
        fixture.savePrivatePhoto(ContactPictureChange.Clear)
        val place: @Composable () -> Unit = { PersonAvatar("Alice", INVITER, 48.dp, photo) }
        assertEquals(setOf(PICTURE_URL), waitingRequests(place, PICTURE_URL) {})
        assertEquals(
            NONE,
            waitingRequests(place, PICTURE_URL) { chat.applyGroupState(fixture.left().withPicture()) },
        )
    }

    /** What the inviter's profile asked for after it opened, [meanwhile] ran and it closed, all before its turn. */
    private fun profileRequests(
        chat: ConversationController,
        meanwhile: () -> Unit,
    ): Set<String> {
        checks.startOver()
        elsewhere.hold()
        composeRule.runOnIdle { fixture.state.openSenderProfile(chat, INVITER) }
        checks.settleUntil("the profile picture waits") { AvatarImageLoader.isInFlightForTest(PICTURE_URL) }
        checks.settle()
        assertEquals("nothing is requested before its turn", NONE, asked())
        composeRule.runOnIdle { meanwhile() }
        composeRule.runOnIdle { fixture.state.clearPresentedProfile() }
        releaseAndWait(PICTURE_URL)
        return asked()
    }

    /** What [queuedPlaces] of [chat] asked their hosts for after [meanwhile] ran while they waited. */
    private fun askedWhenTheirTurnCame(
        chat: ConversationController,
        meanwhile: () -> Unit,
    ): Map<String, Set<String>> =
        queuedPlaces.associate { place ->
            composeRule.runOnIdle { chat.group = fixture.accepted().withPicture() }
            place.name to waitingRequests({ place.draw(chat) }, place.picture, name = place.name, meanwhile = meanwhile)
        }

    private var place by mutableStateOf<(@Composable () -> Unit)?>(null)
    private var drawn by mutableStateOf(0)

    /**
     * Draws [draw] while other downloads take every slot, runs [meanwhile] once [pictures] wait, and gives them their
     * turn. Returns what was asked for besides the pictures from elsewhere. The place is off the screen by then when
     * it [closes].
     */
    private fun waitingRequests(
        draw: @Composable () -> Unit,
        vararg pictures: String,
        name: String = "the place",
        closes: Boolean = true,
        alsoWaits: () -> Boolean = { true },
        meanwhile: () -> Unit,
    ): Set<String> {
        composeRule.runOnIdle { place = null }
        checks.settle()
        checks.startOver()
        elsewhere.hold()
        composeRule.runOnIdle {
            drawn++
            place = draw
        }
        checks.settleUntil("$name waits for ${pictures.toList()}") {
            pictures.all(AvatarImageLoader::isInFlightForTest) && alsoWaits()
        }
        if (closes) composeRule.runOnIdle { place = null }
        checks.settle()
        assertEquals("nothing is requested before its turn", NONE, asked())
        composeRule.runOnIdle { meanwhile() }
        checks.settle()
        releaseAndWait(*pictures)
        return asked()
    }

    /** Ends the downloads from elsewhere and waits until none of [pictures] waits any more. */
    private fun releaseAndWait(vararg pictures: String) {
        elsewhere.release()
        checks.settleUntil("every download had its turn") { pictures.none(AvatarImageLoader::isInFlightForTest) }
        checks.settle()
    }

    /** Every request except the pictures from elsewhere. */
    private fun asked(): Set<String> = checks.all() - HeldPictureDownloads.urls

    /** Opens a joined group whose places this test draws one at a time. */
    private fun open(group: InvitedProfileFixture.() -> AppGroupRecordFfi = { accepted().withPicture() }) =
        stage.open(direct = false, image = elsewhere::answer, group = group).also { chat ->
            stage.show(chat) { place?.let { draw -> key(drawn) { draw() } } }
        }

    /** The group with a picture of its own, which its host serves. */
    private fun AppGroupRecordFfi.withPicture() = copy(avatarUrl = GROUP_PICTURE_URL)

    private companion object {
        val NONE = emptySet<String>()

        /** The places whose picture the app downloads itself, one after another. */
        val queuedPlaces = groupPicturePlaces
    }
}
