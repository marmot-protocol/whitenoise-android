package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.declineInviteWithConsent
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.GROUP_IMAGE_REQUEST
import dev.ipf.whitenoise.android.ui.chats.PictureRequestRuntime.Companion.STORED_PICTURE_REQUEST
import dev.ipf.whitenoise.android.ui.conversation.TopBarUnderTest
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.wideBubbleSenderPhoto
import dev.ipf.whitenoise.android.ui.conversation.saveWideDevice
import dev.ipf.whitenoise.android.ui.share.chatRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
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
import java.io.ByteArrayOutputStream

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
    private val native = PictureRequestRuntime()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var fixture: InvitedProfileFixture? = null
    private var conversation: ConversationController? = null

    /** Releases the open chat, the private photo and the image loader. */
    @After
    fun tearDown() {
        scope.cancel()
        conversation?.onCleared()
        fixture?.let {
            it.savePrivatePhoto(ContactPictureChange.Clear)
            it.state.saveWideDevice(null)
            it.close()
        }
    }

    /** No place of a group the user left asks for the group's picture or a person's. */
    @Test
    fun aLeftGroupRequestsNoPictureAnywhere() {
        val chat = open(direct = false) { left().copy(avatarUrl = GROUP_PICTURE_URL) }
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, requestsOf(groupPicturePlaces, chat))
    }

    /** The same places of a joined group ask for exactly the pictures the test above withholds. */
    @Test
    fun aJoinedGroupRequestsItsPictures() {
        val chat = open(direct = false) { accepted().copy(avatarUrl = GROUP_PICTURE_URL) }
        assertAllRequested(groupPicturePlaces, chat)
    }

    /** Neither the header nor chat info of a direct chat the user left asks for the other person's picture. */
    @Test
    fun aLeftDirectChatRequestsNoPicture() {
        val chat = open { left() }.also { it.window.install(peerHeader()) }
        assertEquals(directPicturePlaces.associate { it.name to NONE }, requestsOf(directPicturePlaces, chat))
    }

    /** The header and chat info of a joined direct chat ask for the other person's picture. */
    @Test
    fun aJoinedDirectChatRequestsThePersonsPicture() {
        val chat = open { accepted() }.also { it.window.install(peerHeader()) }
        assertAllRequested(directPicturePlaces, chat)
    }

    /** The photo inside a wide group bubble follows the chat: initials once left, a picture while joined. */
    @Test
    fun theInlineSenderPhotoFollowsTheChat() {
        val chat = open(direct = false) { left() }
        chat.appState.saveWideDevice(true)
        show(chat) { checkNotNull(wideBubbleSenderPhoto(it, it.appState, INVITER, mine = false))(20.dp) }
        checks().assertNone()

        composeRule.runOnIdle { chat.group = fixture().accepted() }
        checks().await(PICTURE_URL)
    }

    /** MDK is not asked either: it downloads neither the picture it selected for the row nor the group's own image. */
    @Test
    fun aLeftChatAsksMdkForNoPicture() {
        val chat = open(direct = false) { left() }
        var joined by mutableStateOf(false)
        show(chat) {
            val group = if (joined) fixture().accepted() else fixture().left()
            Column {
                RowPicture(fixture().row(group).copy(selectedAvatarAsset = picture(stored = false)))
                RowPicture(fixture().row(group.copy(imageHashHex = "77".repeat(32))))
            }
        }
        checks().assertNone()

        composeRule.runOnIdle { joined = true }
        checks().await(STORED_PICTURE_REQUEST, GROUP_IMAGE_REQUEST)
    }

    /**
     * Leaving while the chat is open: the first frame that knows about it shows initials instead of both pictures, and
     * nothing asks for them again.
     */
    @Test
    fun leavingAnOpenChatShowsInitialsAtOnceAndStopsRequests() {
        val chat = open(direct = false) { accepted().copy(avatarUrl = GROUP_PICTURE_URL) }
        show(chat) {
            val left = it.group.selfMembership == SelfMembershipFfi.LEFT
            Column {
                Box(Modifier.size(8.dp).background(if (left) Color(LEFT_COLOR) else Color.Transparent))
                HeaderAndSender(it)
            }
        }
        checks().await(GROUP_PICTURE_URL, PICTURE_URL)
        assertTrue("both pictures are on the screen", pixels(PICTURE_COLOR) > 0)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { chat.applyGroupState(fixture().left().copy(avatarUrl = GROUP_PICTURE_URL)) }
        repeat(10) { if (pixels(LEFT_COLOR) == 0) composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("the screen knows that the user left", pixels(LEFT_COLOR) > 0)
        assertEquals("the first frame after leaving", 0, pixels(PICTURE_COLOR))

        composeRule.mainClock.autoAdvance = true
        checks().startOver()
        checks().assertNone()
        assertEquals("the chat once it settled", 0, pixels(PICTURE_COLOR))
    }

    /** A picture MDK already stores for a sender is not drawn either, so the chat shows initials throughout. */
    @Test
    fun aStoredSenderPictureIsNotDrawnInALeftChat() {
        val chat = open(direct = false) { accepted() }
        val stored = picture(stored = true)
        chat.window.install(frameWith(stored))
        AvatarImageLoader.putCached(checkNotNull(stored.cacheKey(ACCOUNT_REF)), solidPicture())
        show(chat) { Sender(it) }
        assertTrue("a joined chat draws the stored picture", pixels(PICTURE_COLOR) > 0)

        composeRule.runOnIdle { chat.applyGroupState(fixture().left()) }
        checks().settle()
        assertEquals(0, pixels(PICTURE_COLOR))
    }

    /** A new invitation to a chat the user left still waits for the answer, and joining again loads the pictures. */
    @Test
    fun aNewInvitationWaitsAndJoiningAgainLoads() {
        lateinit var invited: InvitedProfileFixture
        val group: InvitedProfileFixture.() -> AppGroupRecordFfi = { left().copy(avatarUrl = GROUP_PICTURE_URL) }
        val chat =
            open(
                direct = false,
                joined = { invited.reinvited().copy(avatarUrl = GROUP_PICTURE_URL, pendingConfirmation = false) },
                group = group,
            )
        invited = fixture()
        show(chat) { HeaderAndSender(it) }
        composeRule.runOnIdle { chat.applyGroupState(invited.reinvited().copy(avatarUrl = GROUP_PICTURE_URL)) }
        assertTrue("the new invitation is open", chat.group.pendingConfirmation)
        checks().assertNone("an unanswered invitation")

        composeRule.runOnIdle { scope.launch { chat.acceptInvite(notify = false) } }
        checks().await(GROUP_PICTURE_URL, PICTURE_URL)
    }

    /** The user's own photo of a person comes from this device, so a left chat keeps it in its row and its messages. */
    @Test
    fun aPrivatePhotoStaysInALeftChat() {
        val chat = open { left() }
        fixture().savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(android.graphics.Color.BLUE)))
        val photo = checkNotNull(fixture().state.contactAvatarSource(INVITER, ACCOUNT_REF))
        assertTrue(PrivateContactAvatarLoader.isPrivate(photo))
        AvatarImageLoader.clearStoredAvatars()
        show(chat) {
            Column {
                RowPicture(fixture().row(fixture().left()))
                Sender(it)
            }
        }
        repeat(20) { if (AvatarImageLoader.peek(photo) == null) checks().settle() }
        assertNotNull(AvatarImageLoader.peek(photo))
        checks().assertNone()
    }

    /** The same person in another chat that is still joined loads as before, beside the chat the user left. */
    @Test
    fun theSamePersonInAJoinedChatStillLoads() {
        val chat = open { left() }
        var other by mutableStateOf(false)
        show(chat) {
            Column {
                RowPicture(fixture().row(fixture().left()))
                if (other) RowPicture(fixture().row(fixture().accepted().copy(groupIdHex = "88".repeat(32))))
            }
        }
        checks().assertNone()

        composeRule.runOnIdle { other = true }
        checks().await(PICTURE_URL)
    }

    /** A chat another member removed the user from is not part of this rule and loads as before. */
    @Test
    fun aChatTheUserWasRemovedFromIsUnchanged() {
        val chat = open(direct = false) { removed() }
        show(chat) { Sender(it) }
        checks().await(PICTURE_URL)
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
        val chat = open(direct = false, group = invitation)
        val chats = ChatsController(chat.appState, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
        chat.appState.attachChatsController(chats)
        try {
            chats.applyChatListRow(
                chatRow(GROUP).copy(pendingConfirmation = true, avatarUrl = GROUP_PICTURE_URL),
            )
            chats.applyLocalGroupUpdate(chat.group)
            native.group = chat.group
            show(chat) { chats.archivedItems.forEach { RowPicture(it) } }
            assertEquals(emptyList<ChatListItem>(), chats.archivedItems)

            composeRule.runOnIdle { scope.launch { chat.declineInviteWithConsent(null) } }
            repeat(20) {
                checks().settle()
                composeRule.runOnIdle { chats.recompute(scheduleBackgroundEnrichment = false) }
            }
            val declined = chats.archivedItems.single().group
            assertFalse(declined.pendingConfirmation)
            checks().assertNone()
            assertEquals(SelfMembershipFfi.LEFT, declined.selfMembership)
        } finally {
            chat.appState.attachChatsController(null)
            chats.onCleared()
        }
    }

    /** Draws [places] of [chat] one after another and names what each of them asked for. */
    private fun requestsOf(
        places: List<ChatPicturePlace>,
        chat: ConversationController,
        joined: Boolean = false,
    ): Map<String, Set<String>> {
        var place by mutableStateOf<ChatPicturePlace?>(null)
        show(chat) { page -> place?.let { key(it.name) { it.draw(page) } } }
        return places.associate { next ->
            composeRule.runOnIdle { place = null }
            checks().settle()
            checks().startOver()
            composeRule.runOnIdle { place = next }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodes(next.shown).fetchSemanticsNodes().isNotEmpty()
            }
            checks().settle()
            if (joined) repeat(20) { if (next.picture !in checks().all()) checks().settle() }
            next.name to checks().all()
        }
    }

    /** Checks that every one of [places] asks for its picture in the joined [chat]. */
    private fun assertAllRequested(
        places: List<ChatPicturePlace>,
        chat: ConversationController,
    ) {
        val requests = requestsOf(places, chat, joined = true)
        val silent = places.filter { it.picture !in requests.getValue(it.name) }.map { it.name }
        assertEquals("places that asked for no picture", emptyList<String>(), silent)
    }

    /** Opens the conversation of [group], a direct chat or a group of four. */
    private fun open(
        direct: Boolean = true,
        joined: (suspend () -> AppGroupRecordFfi)? = null,
        group: InvitedProfileFixture.() -> AppGroupRecordFfi,
    ): ConversationController {
        val invited =
            InvitedProfileFixture(
                directMessage = direct,
                joined = joined,
                image = { pictureBytes },
                runtime = native.runtime,
            )
        fixture = invited
        return invited.conversation(invited.group()).also { conversation = it }
    }

    /** Draws [content] for [chat] under the shell. */
    private fun show(
        chat: ConversationController,
        content: @Composable (ConversationController) -> Unit,
    ) {
        composeRule.setContent { fixture().Shell(chat) { content(chat) } }
        checks().settle()
    }

    /** The chat header above the picture of a message's sender. */
    @Composable
    @Suppress("FunctionNaming")
    private fun HeaderAndSender(chat: ConversationController) =
        Column {
            TopBarUnderTest(chat.appState, chat, "Details")
            Sender(chat)
        }

    /** The picture beside an incoming message of the inviter. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Sender(chat: ConversationController) =
        Row {
            ConversationMessageSenderAvatarSlot(true, INVITER, chat, chat.appState, true, false, false, onClick = {})
        }

    /** The picture of [item]'s row wherever chats are listed. */
    @Composable
    @Suppress("FunctionNaming")
    private fun RowPicture(item: ChatListItem) {
        ChatListItemAvatar(item, fixture().state, ACCOUNT_REF, title = "Alice", size = 48.dp)
    }

    /** The inviter's picture as MDK selects it, already [stored] or still to download. */
    private fun picture(stored: Boolean) =
        AvatarAssetFfi(
            target = "profile:$INVITER",
            reference = "stored-inviter-picture".takeIf { stored },
            availability = if (stored) AvatarAvailabilityFfi.READY else AvatarAvailabilityFfi.MISSING,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = if (stored) 64uL else 0uL,
        )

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

    /** The window of a direct chat, whose header MDK fills with the other person's picture, not downloaded yet. */
    private fun peerHeader() =
        MarmotWindowTestFakes.conversationFrame("Alice").let { frame ->
            val selected =
                frame.header.selected.copy(
                    avatar = SelectedAvatarFfi.RemoteImage(PICTURE_URL, INVITER),
                    avatarSource = PresentationSourceFfi.PEER_PROFILE,
                    peerId = INVITER,
                )
            frame.copy(header = frame.header.copy(selected = selected, avatarAsset = picture(stored = false)))
        }

    /** How many pixels on the screen have exactly [color]. */
    private fun pixels(color: Int): Int {
        val screen = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val pixels = IntArray(screen.width * screen.height)
        screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
        return pixels.count { it == color }
    }

    /** The requests of the open chat. */
    private fun checks() = PictureRequestChecks(composeRule, fixture(), native)

    /** The account, person and chat this test opened. */
    private fun fixture() = checkNotNull(fixture)

    private companion object {
        val NONE = emptySet<String>()

        // Opaque magenta: no avatar palette, monogram or theme surface draws it.
        const val PICTURE_COLOR = 0xFFFF00FF.toInt()

        // Opaque green, which a test draws once its chat is left.
        const val LEFT_COLOR = 0xFF00FF00.toInt()

        /** A picture whose every pixel is [PICTURE_COLOR]. */
        fun solidPicture(): ImageBitmap =
            Bitmap
                .createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(PICTURE_COLOR) }
                .asImageBitmap()

        val pictureBytes: ByteArray by lazy {
            ByteArrayOutputStream()
                .also { solidPicture().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
                .toByteArray()
        }
    }
}
