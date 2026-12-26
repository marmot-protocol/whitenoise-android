package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import dev.ipf.whitenoise.android.ui.conversation.TopBarUnderTest
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.saveWideDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import java.io.ByteArrayOutputStream

/**
 * One open chat whose picture places a test draws as the app does, inside the chat's own scope and under the shell,
 * with every real picture request recorded.
 */
internal class ChatPictureStage(
    private val composeRule: ComposeContentTestRule,
) {
    val native = PictureRequestRuntime()

    /** Runs what the user does in the chat, on the main thread. */
    val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var opened: InvitedProfileFixture? = null
    private var conversation: ConversationController? = null
    private var chatList: ChatsController? = null

    /** The place on the screen, once [requestsOf] draws places one after another. */
    private var place by mutableStateOf<ChatPicturePlace?>(null)
    private var drawsPlaces = false

    /** The account, person and chat this test opened. */
    val fixture: InvitedProfileFixture get() = checkNotNull(opened)

    /** The conversation this test opened. */
    val chat: ConversationController get() = checkNotNull(conversation)

    /** Downloads that a test can put in front of this chat's own. */
    val elsewhere = HeldPictureDownloads(scope)

    /** The requests of the open chat. */
    val checks: PictureRequestChecks get() = PictureRequestChecks(composeRule, fixture, native, elsewhere)

    /** Releases the held downloads, the open chat, the chat list, the private photo and the image loader. */
    fun close() {
        elsewhere.release()
        scope.cancel()
        conversation?.onCleared()
        chatList?.let {
            fixture.state.attachChatsController(null)
            it.onCleared()
        }
        opened?.let {
            it.savePrivatePhoto(ContactPictureChange.Clear)
            it.state.saveWideDevice(null)
            it.close()
        }
    }

    /** Opens the conversation of [group], a direct chat or a group of four, whose picture hosts answer with [image]. */
    fun open(
        direct: Boolean = true,
        joined: (suspend () -> AppGroupRecordFfi)? = null,
        image: (String) -> ByteArray = { pictureBytes },
        otherMemberKnown: Boolean = false,
        otherAccount: Boolean = false,
        group: InvitedProfileFixture.() -> AppGroupRecordFfi,
    ): ConversationController {
        val invited =
            InvitedProfileFixture(
                directMessage = direct,
                joined = joined,
                image = image,
                native = native,
                otherMemberKnown = otherMemberKnown,
                otherAccount = otherAccount,
            )
        opened = invited
        return invited.conversation(invited.group()).also { conversation = it }
    }

    /** Attaches the chat list of [accountRef], which holds [group] as both of MDK's streams delivered it. */
    fun attachChatList(
        group: AppGroupRecordFfi,
        accountRef: String = ACCOUNT_REF,
    ): ChatsController {
        chatList?.onCleared()
        val chats = ChatsController(fixture.state, accountRef, memberSnapshotLoader = { _, _ -> emptyList() })
        chatList = chats
        fixture.state.attachChatsController(chats)
        chats.applyChatListRow(fixture.chatListRow(group))
        chats.foldGroupRecordForTest(group)
        return chats
    }

    /** Lets the attached chat list hold [group] with [people] and the user. */
    fun knownFrom(
        group: AppGroupRecordFfi,
        vararg people: String,
    ) {
        val chats = checkNotNull(chatList)
        chats.applyChatListRow(fixture.chatListRow(group))
        chats.foldGroupRecordForTest(group)
        if (people.isNotEmpty()) chats.applyLocalGroupDetails(group, people.map(::member) + member(ACCOUNT))
        chats.recompute(scheduleBackgroundEnrichment = false)
    }

    /** Lets the chat list hold a joined direct chat that MDK says is with [person], before its members are read. */
    fun showsDirectChatWith(person: String) {
        val chats = checkNotNull(chatList)
        val direct = otherGroup().copy(name = "")
        val presentation = inviterHeader().header.selected.copy(peerId = person)
        chats.selectedPresentationsByGroup += direct.groupIdHex to presentation
        chats.applyChatListRow(fixture.chatListRow(direct).copy(conversationKind = ChatConversationKindFfi.DIRECT))
        chats.foldGroupRecordForTest(direct)
        chats.recompute(scheduleBackgroundEnrichment = false)
    }

    /** Lets MDK know [group] and answer for its chat with [row], as a way out of the chat reads them. */
    fun storeInMdk(
        group: AppGroupRecordFfi,
        row: AppGroupRecordFfi = group,
    ) {
        native.group = group
        native.row = { fixture.chatListRow(row) }
    }

    /** A second group the user joined, which nobody of the first one invited them to. */
    fun otherGroup(): AppGroupRecordFfi {
        val joined = fixture.accepted()
        return joined.copy(groupIdHex = "88".repeat(32), name = "Walks", welcomerAccountIdHex = null)
    }

    /** One member as MDK lists them. */
    private fun member(person: String): AppGroupMemberRecordFfi {
        val local = person == ACCOUNT
        return AppGroupMemberRecordFfi(person, account = ACCOUNT_REF.takeIf { local }, local = local)
    }

    /** Draws [content] for [chat] inside its scope and under the shell. */
    fun show(
        chat: ConversationController,
        content: @Composable (ConversationController) -> Unit,
    ) {
        composeRule.setContent {
            fixture.Shell(chat) {
                ConversationScope(chat, ACCOUNT_REF, chat.group.groupIdHex) { content(chat) }
            }
        }
        checks.settle()
    }

    /**
     * Draws [places] of [chat] one after another and names what each of them asked for. A joined chat gets no more time
     * than a withheld one, so [assertAllRequested] also proves that a request is seen here. A test can ask again for
     * the same chat after something has changed.
     */
    fun requestsOf(
        places: List<ChatPicturePlace>,
        chat: ConversationController,
    ): Map<String, Set<String>> {
        if (!drawsPlaces) show(chat) { page -> place?.let { key(it.name) { it.draw(page) } } }
        drawsPlaces = true
        return places.associate { next ->
            composeRule.runOnIdle { place = null }
            checks.startOver()
            composeRule.runOnIdle { place = next }
            awaitShown(next)
            next.name to checks.all()
        }
    }

    /** Waits until [place] shows what it had to read first and every request it led to was made. */
    fun awaitShown(place: ChatPicturePlace) {
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodes(place.shown).fetchSemanticsNodes().isNotEmpty()
        }
        checks.settle()
    }

    /** Checks that every one of [places] asks for its picture in the joined [chat]. */
    fun assertAllRequested(
        places: List<ChatPicturePlace>,
        chat: ConversationController,
    ) {
        val requests = requestsOf(places, chat)
        val silent = places.filter { it.picture !in requests.getValue(it.name) }.map { it.name }
        assertEquals("places that asked for no picture", emptyList<String>(), silent)
    }

    /** The chat header above the picture of a message's sender. */
    @Composable
    @Suppress("FunctionNaming")
    fun HeaderAndSender(chat: ConversationController) =
        Column {
            TopBarUnderTest(chat.appState, chat, "Details")
            Sender(chat)
        }

    /** The picture beside an incoming message of the inviter. */
    @Composable
    @Suppress("FunctionNaming")
    fun Sender(chat: ConversationController) =
        Row {
            ConversationMessageSenderAvatarSlot(true, INVITER, chat, chat.appState, true, false, false, onClick = {})
        }

    /** The picture of [item]'s row wherever chats are listed, which is outside every open chat. */
    @Composable
    @Suppress("FunctionNaming")
    fun RowPicture(item: ChatListItem) {
        CompositionLocalProvider(LocalPicturePermission provides null) {
            ChatListItemAvatar(item, fixture.state, ACCOUNT_REF, title = "Alice", size = 48.dp)
        }
    }

    /** How many pixels on the screen have exactly [color]. */
    fun pixels(color: Int): Int {
        val screen = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val pixels = IntArray(screen.width * screen.height)
        screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
        return pixels.count { it == color }
    }

    companion object {
        // Opaque magenta: no avatar palette, monogram or theme surface draws it.
        const val PICTURE_COLOR = 0xFFFF00FF.toInt()

        /** A picture whose every pixel is [PICTURE_COLOR]. */
        fun solidPicture(): ImageBitmap =
            Bitmap
                .createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(PICTURE_COLOR) }
                .asImageBitmap()

        /** [solidPicture] as a picture's host serves it. */
        val pictureBytes: ByteArray by lazy {
            ByteArrayOutputStream()
                .also { solidPicture().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
                .toByteArray()
        }
    }
}

/** The inviter's picture as MDK selects it, already [stored] or still to download. */
internal fun inviterPicture(stored: Boolean) =
    AvatarAssetFfi(
        target = "profile:$INVITER",
        reference = "stored-inviter-picture".takeIf { stored },
        availability = if (stored) AvatarAvailabilityFfi.READY else AvatarAvailabilityFfi.MISSING,
        acquisition = AvatarAcquisitionStateFfi.IDLE,
        contentRevision = 1uL,
        byteCount = if (stored) 64uL else 0uL,
    )

/** The window of a direct chat, whose header MDK fills with the other person's picture, not downloaded yet. */
internal fun inviterHeader() =
    MarmotWindowTestFakes.conversationFrame("Alice").let { frame ->
        val selected =
            frame.header.selected.copy(
                avatar = SelectedAvatarFfi.RemoteImage(PICTURE_URL, INVITER),
                avatarSource = PresentationSourceFfi.PEER_PROFILE,
                peerId = INVITER,
            )
        frame.copy(header = frame.header.copy(selected = selected, avatarAsset = inviterPicture(stored = false)))
    }
