package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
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
 * The people Search shows. A message result belongs to its chat, and the people of the Sender filter are known from
 * the chats in scope, so neither asks for a picture that such a chat withholds (#6279).
 * [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class SearchPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val elsewhere = HeldPictureDownloads(stage.scope)
    private val fixture get() = stage.fixture
    private val checks get() = stage.checks
    private lateinit var chats: ChatsController
    private var followed by mutableStateOf(FollowedPeople.None)
    private var shown by mutableStateOf(true)

    /** Lets held downloads end, then releases the chat, the chat list and the image loader. */
    @After
    fun tearDown() {
        elsewhere.release()
        stage.close()
    }

    /** Messages of a chat the user left, was removed from, is leaving or has not joined, found in every chat. */
    @Test
    fun messagesOfAWithheldChatRequestNoSender() {
        openList { left() }
        draw { MessageResults() }
        val withheld =
            listOf(fixture.left(), fixture.removed(), fixture.leaving(), fixture.declined(), fixture.invitation())
        withheld.forEach { group ->
            composeRule.runOnIdle { stage.knownFrom(group, INVITER, OTHER_MEMBER) }
            checks.startOver()
            checks.assertNone("${group.selfMembership} ${group.leaveRequestPending} ${group.pendingConfirmation}")
        }
        composeRule.onNode(hasText("Alice in Book club")).assertExists()
    }

    /** The same messages of a joined chat show their senders. */
    @Test
    fun messagesOfAJoinedChatRequestTheirSenders() {
        openList { accepted() }
        draw { MessageResults() }
        checks.await(PICTURE_URL, OTHER_PICTURE_URL)
    }

    /** The result belongs to the chat it was found in, also when its sender is in a joined chat too. */
    @Test
    fun aMessageOfALeftChatRequestsNobodyKnownFromElsewhere() {
        openList { left() }
        composeRule.runOnIdle { stage.knownFrom(stage.otherGroup(), OTHER_MEMBER) }
        draw { MessageResults() }
        checks.assertNone()
    }

    /** A result whose chat no list or record knows yet asks for nothing until the chat is found to be joined. */
    @Test
    fun aMessageOfAnUnknownChatWaitsForItsMembership() {
        openList { stage.otherGroup() }
        draw { MessageResults() }
        checks.assertNone("the chat is unknown")

        composeRule.runOnIdle { chats.foldGroupRecordForTest(fixture.accepted()) }
        checks.await(PICTURE_URL, OTHER_PICTURE_URL)
        composeRule.runOnIdle { chats.foldGroupRecordForTest(fixture.left()) }
        checks.startOver()
        checks.assertNone("the user left")
    }

    /** The user's own photo of the sender is on this device and stays visible. */
    @Test
    fun aPrivatePhotoOfTheSenderStaysInALeftChatsMessage() {
        openList { left() }
        fixture.savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(ChatPictureStage.PICTURE_COLOR)))
        draw { MessageResults() }
        checks.settleUntil("the photo is shown") { stage.pixels(ChatPictureStage.PICTURE_COLOR) > 0 }
        checks.assertNone()
    }

    /** A sender's picture that waits for its turn follows the chat after Search is closed. */
    @Test
    fun aResultsWaitingPictureFollowsItsChat() {
        openList { accepted() }
        assertEquals(NONE, waitingRequests({ MessageResults() }) { stage.knownFrom(fixture.left(), INVITER) })
    }

    /** The Sender filter lists the people of a left chat without asking for them. */
    @Test
    fun sendersKnownOnlyFromWithheldChatsAreNotRequested() {
        openList { left() }
        draw { SenderFilter(chats.items) }
        listOf(fixture.left(), fixture.removed(), fixture.leaving(), fixture.invitation()).forEach { group ->
            composeRule.runOnIdle { stage.knownFrom(group, INVITER, OTHER_MEMBER) }
            awaitSenders()
            checks.startOver()
            checks.assertNone("${group.selfMembership} ${group.leaveRequestPending} ${group.pendingConfirmation}")
        }
    }

    /** The senders of a joined chat, a person the user follows and one with a nickname are requested. */
    @Test
    fun sendersKnownInAnotherWayAreRequested() {
        openList { left() }
        draw { SenderFilter(chats.items) }
        awaitSenders()
        checks.assertNone("before")

        composeRule.runOnIdle { followed = FollowedPeople.of(listOf(OTHER_MEMBER), ownAccountIdHex = ACCOUNT) }
        checks.await(OTHER_PICTURE_URL)
        composeRule.runOnIdle { followed = FollowedPeople.None }
        awaitSenders()
        checks.startOver()
        checks.assertNone("not followed any more")

        composeRule.runOnIdle { fixture.state.setContactNickname(OTHER_MEMBER, "Hani") }
        checks.await(OTHER_PICTURE_URL)
        composeRule.runOnIdle { stage.knownFrom(fixture.accepted(), INVITER, OTHER_MEMBER) }
        checks.await(PICTURE_URL, OTHER_PICTURE_URL)
    }

    /** Someone who is also in a joined chat outside the filter's scope is requested. */
    @Test
    fun aSenderWhoIsAlsoInAJoinedChatIsRequested() {
        openList { left() }
        composeRule.runOnIdle { stage.knownFrom(stage.otherGroup(), OTHER_MEMBER) }
        draw { SenderFilter(chats.items.filter { it.group.groupIdHex == InvitedProfileFixture.GROUP }) }
        checks.await(OTHER_PICTURE_URL)
    }

    /** The filter also opens inside a joined chat, whose own permission says nothing about people of another chat. */
    @Test
    fun theFilterInsideAJoinedChatWithholdsPeopleOfALeftOne() {
        openList { accepted() }
        val left = stage.otherGroup().copy(selfMembership = fixture.left().selfMembership)
        composeRule.runOnIdle {
            stage.knownFrom(fixture.accepted(), INVITER)
            stage.knownFrom(left, OTHER_MEMBER)
        }
        draw {
            ConversationScope(stage.chat, ACCOUNT_REF, InvitedProfileFixture.GROUP) {
                SenderFilter(chats.items)
            }
        }
        awaitSenders()
        checks.await(PICTURE_URL)
    }

    /** A sender's picture that waits follows the chat after the filter is closed. */
    @Test
    fun aSendersWaitingPictureFollowsTheChat() {
        openList { accepted() }
        assertEquals(NONE, waitingRequests({ SenderFilter(chats.items) }) { stage.knownFrom(fixture.left(), INVITER) })
    }

    /** What [draw] asked for when its turn came after [change] ran and Search was closed. */
    private fun waitingRequests(
        draw: @Composable () -> Unit,
        change: () -> Unit,
    ): Set<String> {
        checks.takeEverySlot(elsewhere)
        draw(draw)
        checks.settleUntil("Alice's picture waits") { AvatarImageLoader.isInFlightForTest(PICTURE_URL) }
        composeRule.runOnIdle { shown = false }
        checks.settle()
        composeRule.runOnIdle(change)
        elsewhere.release()
        checks.settleUntil("the download had its turn") { !AvatarImageLoader.isInFlightForTest(PICTURE_URL) }
        checks.settle()
        return checks.all() - HeldPictureDownloads.urls
    }

    /** Opens the chat list with [group] and its people. */
    private fun openList(group: InvitedProfileFixture.() -> AppGroupRecordFfi) {
        val chat = stage.open(direct = false, image = elsewhere::answer, otherMemberKnown = true, group = group)
        chats = stage.attachChatList(chat.group)
        composeRule.runOnIdle { stage.knownFrom(chat.group, INVITER, OTHER_MEMBER) }
    }

    /** Draws [content] over the chat list, as Search does. */
    private fun draw(content: @Composable () -> Unit) {
        composeRule.setContent {
            fixture.Shell(conversation = null) {
                CompositionLocalProvider(LocalFollowedPeople provides followed) { if (shown) content() }
            }
        }
        checks.settle()
    }

    /** One message of each of the chat's two people, as Search lists them. */
    @Composable
    @Suppress("FunctionNaming")
    private fun MessageResults() {
        val content =
            globalSearchResultsContent(
                fixture.state,
                GlobalSearchResultsState(results = listOf(INVITER, OTHER_MEMBER).map(::found), batches = 1),
                chats.items + chats.archivedItems,
                GroupTitleCopy.Default,
                filterCount = 0,
                selected = { false },
                actions = GlobalSearchResultsActions(),
            )
        LazyColumn { globalSearchResultItems(content) }
    }

    /** The open Sender filter over [chats]. */
    @Composable
    @Suppress("FunctionNaming")
    private fun SenderFilter(chats: List<ChatListItem>) {
        val scope =
            GlobalSearchFilterScope(
                folders = emptyList(),
                chatChoices = chats,
                senderChats = chats,
                titleCopy = GroupTitleCopy.Default,
                selfId = ACCOUNT,
                selfLabel = "You",
                accountRef = ACCOUNT_REF,
                accountScope = ACCOUNT_REF,
            )
        val state = GlobalSearchState(isOpen = true, openFilterCategory = GlobalSearchFilterCategory.Sender)
        GlobalSearchFilterPicker(state, rememberGlobalSearchFilterOptions(fixture.state, scope), {})
    }

    /** Waits until the Sender filter lists both people of the chat. */
    private fun awaitSenders() {
        checks.settle()
        listOf("Alice", "Hana").forEach { name ->
            checks.settleUntil("$name is listed") {
                composeRule.onAllNodes(hasText(name, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertTrue(shown)
    }

    /** A message of [sender] in the chat. */
    private fun found(sender: String) =
        GlobalSearchResult(
            groupIdHex = InvitedProfileFixture.GROUP,
            messageIdHex = sender,
            senderIdHex = sender,
            timelineAt = 1uL,
            snippet = SnippetHighlight("gm everyone", 0, 2),
        )

    private companion object {
        val NONE = emptySet<String>()
    }
}
