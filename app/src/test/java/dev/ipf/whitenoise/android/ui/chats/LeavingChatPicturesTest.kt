package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.cancelBlockedLeave
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.leaveGroup
import dev.ipf.whitenoise.android.state.leaveKeepHistoryFromChatList
import dev.ipf.whitenoise.android.state.refreshManagementState
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.chats.ChatPictureStage.Companion.PICTURE_COLOR
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.profile.AvatarFullScreenViewer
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
 * Leaving takes a while: the app checks the group, MDK records the request, and the relays may be out of reach for
 * days. The chat's pictures stop with the tap on Leave and stay away until MDK reports that the user is still a member
 * (#6279). [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class LeavingChatPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val stage = ChatPictureStage(composeRule)
    private val fixture get() = stage.fixture
    private val native get() = stage.native
    private val checks get() = stage.checks

    /** Releases the open chat, its chat list and the image loader. */
    @After
    fun tearDown() = stage.close()

    /** A request MDK keeps because no relay took it: no place of the group asks for a picture. */
    @Test
    fun aLeaveThatWaitsForTheRelaysRequestsNoPictureAnywhere() {
        val chat = stage.open(direct = false) { leaving().withPicture() }
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, stage.requestsOf(groupPicturePlaces, chat))
    }

    /** The header and chat info of a direct chat whose leave waits do not ask for the other person's picture. */
    @Test
    fun aDirectChatWhoseLeaveWaitsRequestsNoPicture() {
        val chat = stage.open { leaving() }.also { it.window.install(inviterHeader()) }
        assertEquals(directPicturePlaces.associate { it.name to NONE }, stage.requestsOf(directPicturePlaces, chat))
    }

    /** MDK reports the group and its row on two streams in no fixed order, and the first of them stops the row. */
    @Test
    fun theFirstOfMdksTwoRecordsStopsTheRow() {
        stage.open(direct = false) { accepted().withPicture() }.also { chat ->
            val chats = stage.attachChatList(fixture.accepted().withPicture())
            stage.show(chat) { chats.items.forEach { item -> stage.RowPicture(item) } }
            checks.await(GROUP_PICTURE_URL)
            val leaving = fixture.leaving().withPicture()
            val reports =
                mapOf<String, (AppGroupRecordFfi) -> Unit>(
                    "the row first" to { chats.applyChatListRow(fixture.chatListRow(it)) },
                    "the group first" to { chats.foldGroupRecordForTest(it) },
                )
            reports.forEach { (first, report) ->
                checks.startOver { chats.shows { report(leaving) } }
                checks.assertNone(first)
                composeRule.runOnIdle { chats.shows { report(fixture.accepted().withPicture()) } }
                checks.await(GROUP_PICTURE_URL)
            }
        }
    }

    /** The chat list can hear about the leave before the open chat does, and the open chat asks for nothing either. */
    @Test
    fun theOpenChatStopsWhenOnlyTheChatListKnows() {
        val chat = openOnItsPictures()
        val chats = checkNotNull(fixture.state.chatsController)
        checks.startOver { chats.foldGroupRecordForTest(fixture.leaving().withPicture()) }
        checks.assertNone()
        assertEquals("the open chat still waits for its own report", false, chat.group.leaveRequestPending)
    }

    /** MDK holds the last admin's leave back, so the user is still a member and every picture loads. */
    @Test
    fun aLeaveThatIsHeldBackKeepsItsPictures() {
        val chat = stage.open(direct = false) { leaveHeldBack().withPicture() }
        stage.assertAllRequested(groupPicturePlaces, chat)
    }

    /** MDK reports that leave, and its end, with either record first. The row's picture loads throughout. */
    @Test
    fun aHeldBackLeaveKeepsTheRowsPictureWhicheverRecordComesFirst() {
        val joined = stage.open(direct = false) { accepted().withPicture() }.group
        val chats = stage.attachChatList(joined)
        stage.show(stage.chat) { chats.items.forEach { item -> stage.RowPicture(item) } }
        val row = "row" to { record: AppGroupRecordFfi -> chats.applyChatListRow(fixture.chatListRow(record)) }
        val group = "group" to { record: AppGroupRecordFfi -> chats.foldGroupRecordForTest(record) }
        listOf(listOf(row, group), listOf(group, row)).forEach { order ->
            val steps = listOf("held back" to fixture.leaveHeldBack().withPicture(), "taken back" to joined)
            steps.forEach { (step, record) ->
                order.forEach { (source, report) ->
                    checks.startOver { chats.shows { report(record) } }
                    checks.settle()
                    assertEquals("$step, told by the $source", setOf(GROUP_PICTURE_URL), checks.all())
                }
            }
        }
    }

    /**
     * Chat info reads MDK's details, which call the last admin LEFT and leave the held-back request out. The user is
     * still in the group, so no place of the chat or of its row loses a picture.
     */
    @Test
    fun readingTheDetailsOfAHeldBackLeaveKeepsItsPictures() {
        val chat = stage.open(direct = false) { leaveHeldBack().withPicture() }
        val chats = stage.attachChatList(chat.group)
        native.group = fixture.left().withPicture()
        stage.show(chat) {
            Column {
                stage.HeaderAndSender(it)
                chats.items.forEach { item -> stage.RowPicture(item) }
            }
        }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)

        var read: Boolean? = null
        composeRule.runOnIdle { stage.scope.launch { read = chat.refreshManagementState() } }
        checks.settleUntil("the details are read") { read != null }
        assertEquals("MDK's answer was applied with what it allows", true, read)
        checks.startOver { chats.recompute(scheduleBackgroundEnrichment = false) }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        assertTrue("the open chat still shows the held-back leave", chat.group.leaveBlocked)
        val row = chats.items.single()
        assertTrue("and so does its row", row.group.leaveBlocked)
    }

    /** Taking back a leave MDK held back loads the pictures at once, while the member list is still being verified. */
    @Test
    fun stayingAfterAllLoadsThePicturesOfTheOpenChat() {
        val chat = stage.open(direct = false) { leaveHeldBack().withPicture() }
        val management = testGroupMutationResult(listOf(ACCOUNT, INVITER), listOf(ACCOUNT)).managementState
        chat.managementState = management.copy(leaveRequestPending = true, leaveBlocked = true, canCancelLeave = true)
        var cancelled = false
        native.cancelLeave = {
            cancelled = true
            composeRule.runOnUiThread { chat.applyGroupState(fixture.accepted().withPicture()) }
        }
        stage.show(chat) { stage.HeaderAndSender(it) }
        composeRule.runOnIdle { stage.scope.launch { chat.cancelBlockedLeave() } }
        checks.settleUntil("MDK dropped the request") { cancelled }
        checks.startOver()

        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        assertTrue("the member list is not verified yet", chat.showsBlockedLeave)
    }

    /** MDK can drop a request itself. The open chat loads its pictures again without being opened anew. */
    @Test
    fun aRequestThatMdkDropsLoadsThePicturesOfTheOpenChat() {
        val chat = stage.open(direct = false) { leaving().withPicture() }
        stage.show(chat) { stage.HeaderAndSender(it) }
        checks.assertNone("the leave waits")

        composeRule.runOnIdle { chat.applyGroupState(fixture.accepted().withPicture()) }
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
    }

    /**
     * Between the tap on Leave and MDK's record of it, no place of the open chat asks for a picture. The pictures on
     * the screen stay, because the leave can still be refused, and then new requests are allowed again.
     */
    @Test
    fun theTapOnLeaveStopsNewRequestsUntilMdkAnswers() {
        val chat = openOnItsPictures()
        val answer = CompletableDeferred<Unit>()
        native.leave = { answer.await() }
        composeRule.runOnIdle { stage.scope.launch { chat.leaveGroup() } }
        awaitLeaving()
        assertTrue("both pictures are still on the screen", stage.pixels(PICTURE_COLOR) > 0)
        checks.startOver()
        checks.assertNone("MDK has not recorded the leave yet")

        answer.completeExceptionally(IllegalStateException("the relays are not reachable"))
        checks.await(GROUP_PICTURE_URL, PICTURE_URL)
    }

    /** Every other place of the open chat waits for MDK's answer too. */
    @Test
    fun noPlaceRequestsAPictureWhileTheLeaveIsBeingRecorded() {
        val chat = stage.open(direct = false) { accepted().withPicture() }
        stage.attachChatList(chat.group)
        native.leave = { CompletableDeferred<Unit>().await() }
        composeRule.runOnUiThread { stage.scope.launch { chat.leaveGroup() } }
        awaitLeaving()
        assertEquals(groupPicturePlaces.associate { it.name to NONE }, stage.requestsOf(groupPicturePlaces, chat))
    }

    /** The full picture, which its viewer downloads by itself, waits for MDK's answer and then loads. */
    @Test
    fun theFullPictureWaitsForMdksAnswerToo() {
        val chat = stage.open(direct = false) { accepted() }
        stage.attachChatList(chat.group)
        val answer = CompletableDeferred<Unit>()
        native.leave = { answer.await() }
        composeRule.runOnUiThread { stage.scope.launch { chat.leaveGroup() } }
        awaitLeaving()
        stage.show(chat) { AvatarFullScreenViewer("Alice", INVITER, PICTURE_URL, onDismiss = {}) }
        checks.assertNone("MDK has not recorded the leave yet")

        answer.completeExceptionally(IllegalStateException("the relays are not reachable"))
        checks.await(PICTURE_URL)
    }

    /** A direct chat's leave stops the download MDK would make for its header and chat info. */
    @Test
    fun noPlaceOfADirectChatAsksMdkWhileTheLeaveIsBeingRecorded() {
        val chat = stage.open { accepted() }.also { it.window.install(inviterHeader()) }
        stage.attachChatList(chat.group)
        native.leave = { CompletableDeferred<Unit>().await() }
        composeRule.runOnUiThread { stage.scope.launch { chat.leaveGroup() } }
        awaitLeaving()
        assertEquals(directPicturePlaces.associate { it.name to NONE }, stage.requestsOf(directPicturePlaces, chat))
    }

    /**
     * MDK answers the leave before its streams report it, also when it could not publish and keeps the request. The
     * app reads MDK's own row then, so no request slips in between.
     */
    @Test
    fun aRecordedLeaveStaysSilentBeforeTheStreamsReportIt() {
        val chat = openOnItsPictures()
        native.leave = {
            native.row = { fixture.chatListRow(fixture.leaving().withPicture()) }
            throw IllegalStateException("the relays are not reachable")
        }
        composeRule.runOnIdle { stage.scope.launch { chat.leaveGroup() } }
        checks.settleUntil("the open chat adopted the request") { chat.group.leaveRequestPending }
        checks.startOver()
        checks.assertNone()
    }

    /** Leaving from the chat list stops the row and the open chat the same way, by every route it offers. */
    @Test
    fun leavingFromTheChatListStopsRequestsWithTheTap() {
        openOnItsPictures()
        val chats = checkNotNull(fixture.state.chatsController)
        val successor = AppGroupMemberRecordFfi(INVITER, account = null, local = false)
        val routes =
            mapOf<String, suspend () -> Unit>(
                "leave" to { chats.leaveGroup(GROUP) },
                "leave and delete" to { chats.leaveAndDeleteFromChatList(GROUP) },
                "hand over and leave" to { chats.transferAdminThenDeleteFromChatList(GROUP, successor) },
                "leave several chats" to { chats.leaveKeepHistoryFromChatList(GROUP) },
            )
        routes.forEach { (name, leave) ->
            val answer = CompletableDeferred<Unit>()
            native.row = { answer.await().let { null } }
            composeRule.runOnIdle { stage.scope.launch { runCatching { leave() } } }
            awaitLeaving(name)
            checks.startOver()
            checks.assertNone(name)
            native.row = { null }
            answer.completeExceptionally(IllegalStateException("the group cannot be read"))
            checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        }
    }

    /** Opens a joined group with its row in the chat list, and waits until all its pictures are on the screen. */
    private fun openOnItsPictures() =
        stage.open(direct = false) { accepted().withPicture() }.also { chat ->
            val chats = stage.attachChatList(chat.group)
            stage.show(chat) {
                Column {
                    stage.HeaderAndSender(it)
                    chats.items.forEach { item -> stage.RowPicture(item) }
                }
            }
            checks.await(GROUP_PICTURE_URL, PICTURE_URL)
        }

    /** Waits until the app knows that the user is leaving the chat, by the [route] they took. */
    private fun awaitLeaving(route: String = "leave") =
        checks.settleUntil("$route began") {
            val chats = fixture.state.attachedChatList
            chats.leavingChats.contains(ACCOUNT_REF, GROUP)
        }

    /** Applies [report] and lets the list show it at once. */
    private fun ChatsController.shows(report: () -> Unit) {
        report()
        recompute(scheduleBackgroundEnrichment = false)
    }

    /** The group with a picture of its own, which its host serves. */
    private fun AppGroupRecordFfi.withPicture() = copy(avatarUrl = GROUP_PICTURE_URL)

    private companion object {
        val NONE = emptySet<String>()
    }
}
