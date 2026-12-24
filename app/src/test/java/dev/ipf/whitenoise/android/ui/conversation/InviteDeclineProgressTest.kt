package dev.ipf.whitenoise.android.ui.conversation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.os.bundleOf
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupInviteDeclineResultFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forgetAccountLeftovers
import dev.ipf.whitenoise.android.state.inviteGeneration
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** #5938: Decline shows its own progress, leaves as soon as it is answered, and comes back when it fails. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InviteDeclineProgressTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val devices = NativeCall<List<LinkedDeviceFfi>>()
    private val decline = NativeCall<GroupInviteDeclineResultFfi>()
    private val appState = testAppState()
    private val chats = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
    private var page by mutableStateOf<ConversationController?>(null)
    private var exits = 0

    /** MDK's own record of the group. The chat list's record can lag behind it. */
    private var mdkGroup = invitation()

    /** Ends every controller a test opened. */
    @After
    fun closeControllers() {
        page?.onCleared()
        chats.onCleared()
    }

    /** During the linked-device read Decline alone shows and announces progress, and another tap adds nothing. */
    @Test
    fun aHeldDeviceReadShowsProgressOnDeclineOnly() {
        openInvitation()
        tapDecline()
        assertProgress("Decline")
        composeRule.onNodeWithText("Accept").assertIsNotEnabled().assert(noProgress)
        tapDecline()
        assertEquals(1, devices.calls)
        assertEquals(0, exits)
    }

    /** With nothing left to ask, the page closes and the row goes while MDK is still working. */
    @Test
    fun aHeldDeclineClosesThePageAndHidesTheInvitation() {
        openInvitation()
        tapDecline()
        settle { devices.answer(listOf(device("here", isThisDevice = true))) }
        assertEquals(1, decline.calls)
        assertEquals(1, exits)
        assertEquals(emptyList<ChatListItem>(), listed())

        settle { decline.answer(declined()) }
        assertEquals("the page must close only once", 1, exits)
        assertEquals("a declined invitation must stay away", emptyList<ChatListItem>(), listed())
    }

    /** A decline that fails after the user left puts the same row back, unread state included, and says why. */
    @Test
    fun aFailureAfterLeavingRestoresTheInvitation() {
        openInvitation()
        val before = listed().single()
        leaveWithHeldDecline()
        settle { decline.fail(MarmotKitException.GroupCatchingUp(GROUP_A)) }
        assertEquals(before, listed().single())
        assertEquals(1uL, before.projection?.unreadCount)
        assertToast(R.string.toast_couldnt_decline_invite)
        openPage()
        composeRule.onNodeWithText("Decline").assertIsEnabled()
        composeRule.onNodeWithText("Accept").assertIsEnabled()
    }

    /** Opening the invitation again, as from its notification, still shows the decline that is running. */
    @Test
    fun aReopenedInvitationStillShowsItsDecline() {
        openInvitation()
        leaveWithHeldDecline()
        openPage()
        assertProgress("Decline")
        composeRule.onNodeWithText("Accept").assertIsNotEnabled().assert(noProgress)
        tapDecline()
        assertEquals(1, devices.calls)
        assertEquals(1, decline.calls)
    }

    /** Cancelling the all-devices question changes nothing and hands both answers back. */
    @Test
    fun cancellingTheDevicesQuestionKeepsTheInvitation() {
        openInvitation()
        askAboutDevices()
        composeRule.onNodeWithTag(INVITE_DECLINE_ALL_DEVICES_CANCEL_TAG).performClick()
        composeRule.onNodeWithText("Decline").assertIsEnabled().assert(noProgress)
        composeRule.onNodeWithText("Accept").assertIsEnabled()
        assertEquals(0, decline.calls)
        assertEquals(0, exits)
        assertEquals(1, listed().size)
    }

    /** Agreeing to decline on every device answers the last question, so the page closes at once. */
    @Test
    fun agreeingToDeclineEverywhereLeavesAtOnce() {
        openInvitation()
        askAboutDevices()
        composeRule.onNodeWithTag(INVITE_DECLINE_ALL_DEVICES_CONFIRM_TAG).performClick()
        composeRule.waitForIdle()
        assertEquals(1, decline.calls)
        assertEquals(1, exits)
        assertEquals(emptyList<ChatListItem>(), listed())
    }

    /** MDK may still ask an admin to step down, so that page waits with progress until MDK answers. */
    @Test
    fun anAdminWaitsForMdkBeforeLeaving() {
        openInvitation(admins = listOf(ACCOUNT_HEX, PEER_A))
        tapDecline()
        settle { devices.answer(emptyList()) }
        assertEquals(1, decline.calls)
        assertEquals(0, exits)
        assertEquals(1, listed().size)
        assertProgress("Decline")
        settle { decline.fail(MarmotKitException.AdminCannotSelfRemove(GROUP_A)) }
        assertTrue(checkNotNull(page).inviteDeclineStepDownRequested)
        composeRule.onNodeWithText("Decline").assertIsEnabled()
        assertEquals(0, exits)
    }

    /** A question MDK raises after the user left is not answered for them. It waits on the restored invitation. */
    @Test
    fun aLateStepDownQuestionWaitsOnTheInvitation() {
        openInvitation()
        leaveWithHeldDecline()
        settle { decline.fail(MarmotKitException.AdminCannotSelfRemove(GROUP_A)) }
        assertEquals(1, listed().size)
        assertToast(R.string.toast_couldnt_decline_invite)
        assertEquals(1, decline.calls)
        openPage()
        assertTrue(checkNotNull(page).inviteDeclineStepDownRequested)
    }

    /** Signing out also forgets a question left by a decline, so it cannot greet the account when it returns. */
    @Test
    fun signingOutForgetsTheStepDownQuestion() {
        openInvitation()
        leaveWithHeldDecline()
        settle { decline.fail(MarmotKitException.AdminCannotSelfRemove(GROUP_A)) }
        settle { appState.forgetAccountLeftovers(ACCOUNT_HEX) }
        openPage()
        assertFalse(checkNotNull(page).inviteDeclineStepDownRequested)
    }

    /** Whatever MDK answers after the account signed out, it leaves no question and no message behind. */
    @Test
    fun anAnswerAfterSigningOutIsDropped() {
        listOf(MarmotKitException.AdminCannotSelfRemove(GROUP_A), MarmotKitException.GroupCatchingUp(GROUP_A))
            .forEachIndexed { round, refusal ->
                if (round == 0) openInvitation() else openPage()
                tapDecline()
                settle { devices.answer(emptyList()) }
                settle { appState.forgetAccountLeftovers(ACCOUNT_HEX) }
                settle { decline.fail(refusal) }
                assertNull("$refusal must not be told", appState.toast)
                openPage()
                assertFalse(checkNotNull(page).inviteDeclineStepDownRequested)
            }
    }

    /** An invitation that replaces this one while its decline waits is neither declined nor hidden. */
    @Test
    fun aReplacementThatArrivesAfterLeavingIsKept() {
        openInvitation()
        val busy = CompletableDeferred<Unit>()
        appState.launchMutation { appState.withGroupCommitLock(ACCOUNT_REF, GROUP_A) { busy.await() } }
        tapDecline()
        settle { devices.answer(emptyList()) }
        assertEquals(1, exits)
        assertEquals(emptyList<ChatListItem>(), listed())
        chats.applyLocalGroupUpdate(invitation().copy(viaWelcomeMessageIdHex = "f2".repeat(32)))
        settle { busy.complete(Unit) }
        assertEquals(0, decline.calls)
        assertEquals("f2".repeat(32), listed().single().group.viaWelcomeMessageIdHex)
    }

    /**
     * MDK declines by leaving the group. An invitation accepted on another device after the page closed is a chat by
     * then, so it must not be left, even while the chat list's own record still calls it pending.
     */
    @Test
    fun anInvitationAcceptedElsewhereAfterLeavingIsNotLeft() {
        openInvitation()
        val busy = CompletableDeferred<Unit>()
        appState.launchMutation { appState.withGroupCommitLock(ACCOUNT_REF, GROUP_A) { busy.await() } }
        leaveWithHeldDecline()
        mdkGroup = invitation().copy(pendingConfirmation = false)
        settle { busy.complete(Unit) }
        assertEquals(0, decline.calls)
        assertEquals(1, listed().size)
    }

    /** An accepted decline clears its own notification, never the one of an invitation that came meanwhile. */
    @Test
    fun aNewerInvitationKeepsItsNotification() {
        openInvitation()
        leaveWithHeldDecline()
        chats.applyLocalGroupUpdate(invitation().copy(viaWelcomeMessageIdHex = "f2".repeat(32)))
        assertInviteNotificationSurvivesTheDecline()
    }

    /** An admin's page stays open, so it can know of a newer invitation before the chat list does. */
    @Test
    fun aNewerInvitationOnAnOpenPageKeepsItsNotification() {
        val admins = listOf(ACCOUNT_HEX, PEER_A)
        openInvitation(admins)
        tapDecline()
        settle { devices.answer(emptyList()) }
        settle {
            checkNotNull(page).applyGroupStateForTest(
                invitation(admins).copy(viaWelcomeMessageIdHex = "f2".repeat(32)),
            )
        }
        assertInviteNotificationSurvivesTheDecline()
    }

    /** Lets MDK accept the held decline and checks that a card posted meanwhile is still there. */
    private fun assertInviteNotificationSurvivesTheDecline() {
        val manager = postInviteNotification()
        settle { decline.answer(declined()) }
        composeRule.waitUntil {
            shadowOf(Looper.getMainLooper()).idle()
            !appState.attachedChatList.inviteDeclines.isRunning(ACCOUNT_HEX, inviteGeneration(invitation()))
        }
        assertEquals(1, manager.activeNotifications.size)
    }

    /** Puts a card in the tray that is marked as this group's invitation, as the app's own cards are. */
    private fun postInviteNotification(): NotificationManager {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("invites", "invites", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val extras =
            bundleOf(
                LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF to ACCOUNT_REF,
                LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID to GROUP_A,
            )
        val card = Notification.Builder(context, "invites").setSmallIcon(android.R.drawable.ic_dialog_info)
        manager.notify("invite", 1, card.addExtras(extras).build())
        assertEquals("the card must be posted", 1, manager.activeNotifications.size)
        return manager
    }

    /** Shows the bar for [page] and closes that page's controller on exit, as leaving a conversation does. */
    private fun openInvitation(admins: List<String> = listOf(PEER_A)) {
        appState.attachChatsController(chats)
        chats.applyChatListRow(row())
        chats.applyLocalGroupUpdate(invitation(admins))
        page = ConversationController(appState, invitation(admins))
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                page?.let { controller ->
                    ConversationInviteActions(appState, controller, onAccept = {}, onBack = {
                        exits++
                        page = null
                        controller.onCleared()
                    })
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals("the invitation must start listed", 1, listed().size)
    }

    /** Opens the listed invitation again with a new controller. */
    private fun openPage() {
        page?.onCleared()
        page = ConversationController(appState, invitation())
        composeRule.waitForIdle()
    }

    /** Declines as an account with one device and stops while MDK works. */
    private fun leaveWithHeldDecline() {
        tapDecline()
        settle { devices.answer(emptyList()) }
        assertEquals("the page must be closed before MDK answers", 1, exits)
    }

    /** Taps Decline for an account with a second linked device, which opens the question. */
    private fun askAboutDevices() {
        tapDecline()
        settle { devices.answer(listOf(device("here", isThisDevice = true), device("other"))) }
        composeRule.onNodeWithTag(INVITE_DECLINE_ALL_DEVICES_TAG).assertIsDisplayed()
    }

    private fun tapDecline() {
        composeRule.onNodeWithText("Decline").performClick()
        composeRule.waitForIdle()
    }

    /** Runs [action] on the main thread and lets everything it resumes finish. */
    private fun settle(action: () -> Unit) {
        composeRule.runOnIdle(action)
        composeRule.waitForIdle()
    }

    /** The invitations and chats the list draws right now. */
    private fun listed(): List<ChatListItem> {
        composeRule.runOnIdle { chats.recompute(scheduleBackgroundEnrichment = false) }
        return chats.items
    }

    /** [label]'s button is busy, disabled, and announced politely. */
    private fun assertProgress(label: String) {
        composeRule
            .onNodeWithText(label)
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "In progress"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    private fun assertToast(title: Int) = assertEquals(AppText.Resource(title), appState.toast?.title)

    private fun invitation(admins: List<String> = listOf(PEER_A)): AppGroupRecordFfi =
        group(GROUP_A).copy(
            pendingConfirmation = true,
            admins = admins,
            viaWelcomeMessageIdHex = "f1".repeat(32),
        )

    /** MDK's answer to a decline that went through. */
    private fun declined() =
        GroupInviteDeclineResultFfi(
            invitation().copy(pendingConfirmation = false, archived = true),
            testGroupMutationResult(listOf(PEER_A), listOf(PEER_A)).summary,
        )

    private fun row() = chatRow(GROUP_A).copy(pendingConfirmation = true, unreadCount = 1uL, hasUnread = true)

    private fun device(
        slot: String,
        isThisDevice: Boolean = false,
    ) = LinkedDeviceFfi(
        slotIdHex = slot,
        isThisDevice = isThisDevice,
        label = slot,
        client = "White Noise",
        platform = "Android",
        linkedAt = 1uL,
        linkedBySlotIdHex = null,
        status = LinkedDeviceStatusFfi.ACTIVE,
        addToAllChats = true,
        bringHistory = false,
        keepWhileInactive = false,
        lastActiveAt = null,
        inactive = false,
        removalPending = false,
    )

    private fun testAppState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_HEX },
            accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("test", runtime()),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Holds the linked-device read and the decline until the test answers them. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            when (val name = method.name.substringBefore('-')) {
                "linkedDevices" -> devices.hold(arguments)
                "declineGroupInvite" -> decline.hold(arguments)
                "groupDetails" ->
                    testGroupMutationResult(listOf(PEER_A), listOf(PEER_A)).details.copy(group = mdkGroup)
                "peerPqKeyAlerts" -> emptyList<Any>()
                "npub", "groupCommitDelivery" -> null
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface

    /** One suspended native call the test answers when it wants to. */
    private class NativeCall<T : Any> {
        var calls = 0
            private set
        private var waiting: Continuation<Any?>? = null

        /** Counts the call and suspends its caller. */
        @Suppress("UNCHECKED_CAST")
        fun hold(arguments: Array<out Any?>?): Any {
            calls++
            waiting = arguments?.last() as Continuation<Any?>
            return COROUTINE_SUSPENDED
        }

        /** Resumes the caller with [value]. */
        fun answer(value: T) = take().resumeWith(Result.success(value))

        /** Resumes the caller with MDK's [failure]. */
        fun fail(failure: MarmotKitException) = take().resumeWithException(failure)

        private fun take() = checkNotNull(waiting) { "nothing is waiting for this call" }.also { waiting = null }
    }

    private companion object {
        val noProgress = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
    }
}
