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
import dev.ipf.whitenoise.android.core.bannerRequest
import dev.ipf.whitenoise.android.core.encryptedGroupAvatarCacheKey
import dev.ipf.whitenoise.android.core.withholdsPictures
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.encryptedGroupIdentityLoader
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.installGroupRecordSnapshot
import dev.ipf.whitenoise.android.state.leaveGroup
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.BANNER_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.common.rememberEncryptedGroupAvatar
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    private val fixture get() = stage.fixture
    private val native get() = stage.native
    private val checks get() = stage.checks

    /** Releases the open chat, the held downloads and the image loader. */
    @After
    fun tearDown() = stage.close()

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
     * The page can hear of a removal and be closed before the chat list hears of it. The pictures that wait keep the
     * page's last word, while the list alone would let them load.
     */
    @Test
    fun aRemovalThatOnlyTheClosedPageHeardOfStopsItsWaitingPictures() {
        val chat = open()
        stage.attachChatList(chat.group)
        assertEquals(
            NONE,
            waitingRequests({ stage.HeaderAndSender(chat) }, PICTURE_URL, GROUP_PICTURE_URL) {
                chat.applyGroupState(fixture.removed().withPicture())
                chat.onCleared()
            },
        )
        assertEquals("the list", true, ChatPictures(chat.appState, ACCOUNT_REF, GROUP).allows(INVITER))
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
        checks.settleUntil("the picture of a chat the user is still in") { PICTURE_URL in checks.all() }
    }

    /** The row of a chat the user leaves, or is removed from, while its picture waits. */
    @Test
    fun aRowsWaitingPictureFollowsItsChat() {
        val chat = open()
        listOf(fixture.left(), fixture.removed()).forEach { gone ->
            val chats = stage.attachChatList(chat.group)
            val asked =
                waitingRequests({ PictureOf(chats) }, GROUP_PICTURE_URL) {
                    chats.foldGroupRecordForTest(gone.withPicture())
                }
            assertEquals(gone.selfMembership.name, NONE, asked)
        }
    }

    /** Somebody removes the user while pictures of the open chat wait. The page hears of it, and then the list. */
    @Test
    fun aRemovalStopsTheWaitingPicturesOfTheOpenChat() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        val removed = fixture.removed().withPicture()
        val reports =
            mapOf(
                "the page" to { chat.applyGroupState(removed) },
                "the record in the list" to { chats.foldGroupRecordForTest(removed) },
                "the row alone" to { chats.applyChatListRow(fixture.chatListRow(removed)) },
            )
        reports.forEach { (source, report) ->
            composeRule.runOnIdle {
                chat.group = chat.group.copy(selfMembership = fixture.accepted().selfMembership)
                chats.applyChatListRow(fixture.chatListRow(fixture.accepted().withPicture()))
                chats.foldGroupRecordForTest(fixture.accepted().withPicture())
            }
            val asked = waitingRequests({ stage.HeaderAndSender(chat) }, PICTURE_URL, GROUP_PICTURE_URL) { report() }
            assertEquals(source, NONE, asked)
        }
    }

    /**
     * Leave and delete takes the chat off the list while its picture waits. MDK's group stream has not reported the
     * leave by then and never will, so the row MDK confirmed the leave with has to stop the download.
     */
    @Test
    fun aDeletedChatsWaitingPictureIsNotRequested() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        stage.storeInMdk(chat.group, row = fixture.left().withPicture())
        assertEquals(
            NONE,
            waitingRequests({ PictureOf(chats) }, GROUP_PICTURE_URL) {
                stage.scope.launch { chats.leaveAndDeleteFromChatList(GROUP) }
            },
        )
        assertEquals("the chat is gone", emptyList<String>(), chats.items.map { it.group.groupIdHex })
    }

    /** MDK can report the departure with the chat's row alone, while its record of the group still says member. */
    @Test
    fun aDepartureThatOnlyTheRowReportsStopsAWaitingPicture() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        listOf(fixture.leaving(), fixture.left(), fixture.removed()).forEach { gone ->
            composeRule.runOnIdle { chats.applyChatListRow(fixture.chatListRow(chat.group)) }
            val asked =
                waitingRequests({ PictureOf(chats) }, GROUP_PICTURE_URL) {
                    chats.applyChatListRow(fixture.chatListRow(gone.withPicture()))
                }
            assertEquals(gone.selfMembership.name, NONE, asked)
        }
        assertEquals("the record", false, chats.groupRecordsById.getValue(GROUP).withholdsPictures)
    }

    /** The user leaves a chat the loaded list does not hold. Only the page, which then closes, asks MDK for the row. */
    @Test
    fun aLeaveOfAChatOutsideTheLoadedListStopsAWaitingPicture() {
        val chat = open()
        val chats = stage.attachChatList(stage.otherGroup())
        composeRule.runOnIdle { chats.foldGroupRecordForTest(chat.group) }
        native.row = { fixture.chatListRow(fixture.left().withPicture()) }
        val found = fixture.row(chat.group)
        assertEquals(NONE, requestsAfterLeaving({ stage.RowPicture(found) }) { chat.leaveGroup() })
        assertEquals("the list still does not hold it", false, chats.containsGroup(GROUP))
    }

    /** The list shows the chats before MDK's records of their groups have arrived. */
    @Test
    fun aLeaveBeforeTheRecordsArriveStopsAWaitingPicture() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        composeRule.runOnIdle {
            chats.installGroupRecordSnapshot(emptyMap())
            chats.recompute()
        }
        stage.storeInMdk(chat.group, row = fixture.left().withPicture())
        assertEquals(NONE, requestsAfterLeaving({ PictureOf(chats) }) { chats.leaveGroup(GROUP) })
    }

    /** Leaving a group nobody else is in deletes it on this device, so MDK has no row that could report the leave. */
    @Test
    fun aGroupOnlyTheUserWasInRequestsNothingOnceItIsDeleted() {
        val chat = open()
        native.soleMember = true
        listOf(true, false).forEach { delete ->
            val chats = stage.attachChatList(chat.group)
            stage.storeInMdk(chat.group)
            val asked =
                requestsAfterLeaving({ PictureOf(chats) }) { chats.leaveGroup(GROUP, deleteAfterLeave = delete) }
            assertEquals("delete $delete", NONE, asked)
        }
    }

    /** The same from the open chat, which is closed by the time its pictures would load. */
    @Test
    fun theOpenChatOfAGroupOnlyTheUserWasInRequestsNothingOnceItIsDeleted() {
        val chat = open()
        stage.attachChatList(chat.group)
        fixture.state.attachConversationController(chat)
        native.soleMember = true
        stage.storeInMdk(chat.group)
        val draw: @Composable () -> Unit = { stage.HeaderAndSender(chat) }
        assertEquals(NONE, requestsAfterLeaving(draw, PICTURE_URL, GROUP_PICTURE_URL) { chat.leaveGroup() })
    }

    /** MDK no longer knows the group, so there is nothing to leave and the list only removes what is left of it. */
    @Test
    fun aGroupMdkNoLongerKnowsRequestsNothingOnceItIsRemoved() {
        val chat = open()
        listOf(true, false).forEach { delete ->
            val chats = stage.attachChatList(chat.group)
            native.group = null
            native.row = { null }
            val asked =
                requestsAfterLeaving({ PictureOf(chats) }) { chats.leaveGroup(GROUP, deleteAfterLeave = delete) }
            assertEquals("delete $delete", NONE, asked)
        }
    }

    /** The list connects again after leave and delete, and the group is in none of MDK's new records. */
    @Test
    fun aDeletedChatStaysSilentAfterTheListConnectsAgain() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        stage.storeInMdk(chat.group, row = fixture.left().withPicture())
        val asked =
            requestsAfterLeaving({ PictureOf(chats) }) {
                chats.leaveAndDeleteFromChatList(GROUP)
                chats.installGroupRecordSnapshot(emptyMap())
            }
        assertEquals(NONE, asked)
    }

    /** The user changes to another account, whose list replaces the one that knew about the leave. */
    @Test
    fun aLeaveFollowedByAnotherAccountsListStopsAWaitingPicture() {
        val chat = open()
        val chats = stage.attachChatList(chat.group)
        stage.storeInMdk(chat.group, row = fixture.left().withPicture())
        val asked =
            requestsAfterLeaving({ PictureOf(chats) }) {
                chats.leaveGroup(GROUP)
                fixture.state.attachChatsController(ChatsController(fixture.state, "account-b") { _, _ -> emptyList() })
            }
        assertEquals(NONE, asked)
    }

    /** A card joins the screen's queued download. Only MDK learns of the removal after the screen closes. */
    @Test
    fun aCardJoiningAScreensEncryptedDownloadRechecksMembership() {
        val chat = open { accepted().copy(imageHashHex = "77".repeat(32)) }
        stage.storeInMdk(chat.group)
        val key = checkNotNull(encryptedGroupAvatarCacheKey(ACCOUNT_REF, chat.group))
        val update = stateBNotificationUpdate().copy(accountRef = ACCOUNT_REF, groupIdHex = GROUP, isDm = false)
        val card = checkNotNull(runBlocking { fixture.state.encryptedGroupIdentityLoader(update) })
        val asked =
            waitingRequests(
                { rememberEncryptedGroupAvatar(fixture.state, chat.group, ACCOUNT_REF) },
                closes = false,
                alsoWaits = { GroupAvatarImageLoader.isInFlightForTest(key) },
            ) {
                composeRule.runOnIdle {
                    val joined = stage.scope.launch(start = CoroutineStart.UNDISPATCHED) { card() }
                    assertTrue("the card waits on the queued image", joined.isActive)
                    place = null
                }
                checks.settle()
                native.row = { fixture.chatListRow(fixture.removed()) }
            }
        assertEquals(NONE, asked)
    }

    /** One group image downloads at a time, so the image MDK would decrypt for the header waits longest. */
    @Test
    fun aGroupsOwnImageFollowsItsChat() {
        val withImage: AppGroupRecordFfi.() -> AppGroupRecordFfi = { copy(imageHashHex = "77".repeat(32)) }
        val chat = open { accepted().withImage() }
        stage.storeInMdk(chat.group)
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
        checks.takeEverySlot()
        composeRule.runOnIdle { fixture.state.openSenderProfile(chat, INVITER) }
        val pictures = listOf(PICTURE_URL, bannerRequest(BANNER_URL, SCREEN_WIDTH_PX, MediaTrustDomain.Unique).cacheKey)
        checks.settleUntil("the profile's picture and banner wait") {
            pictures.all(AvatarImageLoader::isInFlightForTest)
        }
        assertEquals("nothing is requested before its turn", NONE, asked())
        composeRule.runOnIdle { meanwhile() }
        composeRule.runOnIdle { fixture.state.clearPresentedProfile() }
        checks.settle()
        checks.giveBackEverySlot()
        return asked()
    }

    /** The pictures of the chats [chats] shows. */
    @Composable
    @Suppress("FunctionNaming")
    private fun PictureOf(chats: ChatsController) = chats.items.forEach { stage.RowPicture(it) }

    /** What [draw] asked for when its turn came after [leave] was over. */
    private fun requestsAfterLeaving(
        draw: @Composable () -> Unit,
        vararg pictures: String = arrayOf(GROUP_PICTURE_URL),
        leave: suspend () -> Unit,
    ): Set<String> {
        var over = false
        return waitingRequests(draw, *pictures) {
            stage.scope.launch {
                leave()
                over = true
            }
            checks.settleUntil("the leave is over") { over }
        }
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
        checks.startOver()
        checks.takeEverySlot()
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
        meanwhile()
        checks.settle()
        checks.giveBackEverySlot()
        return asked()
    }

    /** Every request except the pictures from elsewhere. */
    private fun asked(): Set<String> = checks.all() - HeldPictureDownloads.urls

    /** Opens a joined group whose places this test draws one at a time. */
    private fun open(group: InvitedProfileFixture.() -> AppGroupRecordFfi = { accepted().withPicture() }) =
        stage.open(direct = false, image = stage.elsewhere::answer, group = group).also { chat ->
            stage.show(chat) { place?.let { draw -> key(drawn) { draw() } } }
        }

    /** The group with a picture of its own, which its host serves. */
    private fun AppGroupRecordFfi.withPicture() = copy(avatarUrl = GROUP_PICTURE_URL)

    private companion object {
        val NONE = emptySet<String>()

        /** The loader rounds a banner's width up, so the screen's own width names the banner of a profile on it. */
        const val SCREEN_WIDTH_PX = 360

        /** The places whose picture the app downloads itself, one after another. */
        val queuedPlaces = groupPicturePlaces
    }
}
