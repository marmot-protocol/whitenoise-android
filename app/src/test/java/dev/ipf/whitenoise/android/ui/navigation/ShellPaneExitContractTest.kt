package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.share.InboundShareImportState
import dev.ipf.whitenoise.android.share.SerializedPendingShareRequestStore
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.group.ChatDetailsDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What leaving a full-width chat and asking for a hidden one show when either pane held another screen (#6449). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellPaneExitContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)

    /** Chat only covers Settings, and the header arrow then shows the chat list, as its label says. */
    @Test fun theHeaderArrowInChatOnlyShowsTheChatListNotSettings() =
        leavingTheChatShowsTheChatList {
            composeRule.onNode(hasContentDescription("Back") and !inList()).assertIsDisplayed().performClick()
        }

    /** System Back in chat only shows the chat list too, not the Settings screen it covers. */
    @Test fun systemBackInChatOnlyShowsTheChatListNotSettings() = leavingTheChatShowsTheChatList(Espresso::pressBack)

    /** Tapping the hidden chat shows its messages, not the relays screen it was left on. */
    @Test fun tappingAChatHiddenOnItsRelaysShowsItsMessages() {
        withRelaysBehindTheList { fixture, _ ->
            composeRule.onNodeWithTag("chat.row.${fixture.target.groupIdHex}").performClick()
        }
    }

    /** Sharing to the hidden chat shows its messages with the shared text, not its relays screen. */
    @Test fun sharingToAChatHiddenOnItsRelaysShowsItsMessages() {
        withRelaysBehindTheList { fixture, holder ->
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val shortcut = directShareConversationShortcutId(account, fixture.target.groupIdHex)
            val payload = SharePayload(SHARED_TEXT, emptyList(), "text/plain", importReady = true)
            composeRule.runOnIdle { holder.acceptInboundShareRequest(ShareRequest(payload, shortcut, REQUEST_ID)) }
            shell.awaitCondition { fixture.appState.draftStore.get(account, fixture.target.groupIdHex) == SHARED_TEXT }
        }
    }

    /** The support chat in Settings and the player bar jump to a hidden chat, and its messages show. */
    @Test fun jumpingToAChatHiddenOnItsRelaysShowsItsMessages() {
        askingForTheHiddenChatShowsItsMessages { ShellNavEvent.JumpToConversation(it) }
    }

    /** A profile's Groups in common opens a hidden chat without a message to focus, and its messages show. */
    @Test fun openingAHiddenChatFromAProfileShowsItsMessages() {
        askingForTheHiddenChatShowsItsMessages { ShellNavEvent.OpenConversation(it) }
    }

    /** A notification of the hidden chat shows its messages too, with one change of the route. */
    @Test fun aNotificationOfAChatHiddenOnItsRelaysShowsItsMessages() {
        withRelaysBehindTheList { _, holder ->
            composeRule.runOnIdle {
                val before = holder.shellNavigator.revision
                holder.dispatchShellNav(ShellNavEvent.CommitNotificationRoute(holder.openChat()))
                assertEquals("route changes", 1, holder.shellNavigator.revision - before)
            }
        }
    }

    /** The support chat asked for while its Chat Info shows beside Settings keeps Chat Info open. */
    @Test fun jumpingToAVisibleChatKeepsItsChatInfo() {
        withOpenChat { _, holder ->
            openChatInfo()
            composeRule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.OpenSettings(null)) }
            shell.settle()
            // A message focused before is part of the open context that the support chat passes on.
            val focused = holder.openChat().copy(open = ConversationOpenContext(focusMessageId = "ab".repeat(32)))
            composeRule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.OpenConversation(focused)) }
            composeRule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.JumpToConversation(holder.openChat())) }
            shell.settle()
            composeRule.onNodeWithTag(CHAT_INFO_ROW).assertExists()
        }
    }

    /** A jump to a message of the visible chat shows it in place of Chat Info. */
    @Test fun jumpingToAMessageOfAVisibleChatClosesItsChatInfo() {
        withOpenChat { _, holder ->
            openChatInfo()
            val focus = ConversationOpenContext(focusMessageId = "ab".repeat(32), focusMessageRequestId = 1L)
            val jump = ShellNavEvent.JumpToConversation(holder.openChat().copy(open = focus))
            composeRule.runOnIdle { holder.dispatchShellNav(jump) }
            shell.awaitCondition { !composed(hasTestTag(CHAT_INFO_ROW)) }
        }
    }

    /** Back from a hidden chat that was opened again leaves it, not to the Group Info an earlier jump came from. */
    @Test fun backFromAReopenedChatForgetsAnEarlierReturnToGroupInfo() {
        withOpenChat { fixture, holder ->
            val surface = requireNotNull(holder.paneStops.openSurface)
            val reopenings =
                listOf<() -> Unit>(
                    { holder.dispatchShellNav(ShellNavEvent.OpenConversation(holder.openChat())) },
                    { holder.revealHiddenConversation() },
                )
            reopenings.forEach { reopen ->
                composeRule.runOnIdle { surface.returnToGroupDetailsOnBack.value = true }
                choose(holder, ChatPaneStop.ListOnly)
                composeRule.runOnIdle(reopen)
                shell.settle()
                assertEquals("a return is still pending", false, surface.returnToGroupDetailsOnBack.value)
            }
            Espresso.pressBack()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            assertEquals(CHATS_ROOT, holder.shellNavigator.stack)
            composeRule.onNodeWithTag("chat.row.${fixture.target.groupIdHex}").assertIsDisplayed()
        }
    }

    /** A jump from Group Info to a member's message still returns there, also when the list hid the chat. */
    @Test fun aRosterJumpIntoAHiddenChatStillReturnsToGroupInfo() {
        withOpenChat { _, holder ->
            openChatInfo()
            val surface = requireNotNull(holder.paneStops.openSurface)
            choose(holder, ChatPaneStop.ListOnly)
            val snap = mutableStateOf<ChatListReturnHeadSnapState>(ChatListReturnHeadSnapState.Unarmed)
            val open = holder.profileOpenGroupAction(surface, snap, {}, {})
            composeRule.runOnIdle { open(requireNotNull(holder.openChat().item), false, "ab".repeat(32)) }
            shell.settle()
            assertTrue("Back returns to Group Info", surface.returnToGroupDetailsOnBack.value)
        }
    }

    /** Asks for the hidden chat with [event] as its route does, and asserts its transcript shows. */
    private fun askingForTheHiddenChatShowsItsMessages(event: (ShellRoute.Conversation) -> ShellNavEvent) {
        withRelaysBehindTheList { _, holder ->
            val target = holder.openChat().copy(open = ConversationOpenContext())
            composeRule.runOnIdle { holder.dispatchShellNav(event(target)) }
        }
    }

    /** The route of the open chat. */
    private fun MainShellStateHolder.openChat() = requireNotNull(conversationRoot(shellNavigator.stack))

    /** Opens the chat's own info page from its header. */
    private fun openChatInfo() {
        composeRule.onNode(conversationHeader()).performClick()
        shell.awaitCondition { composed(hasTestTag(CHAT_INFO_ROW)) }
    }

    /** Opens Settings beside the chat, covers it with the chat, runs [leave] and asserts the whole list is back. */
    private fun leavingTheChatShowsTheChatList(leave: () -> Unit) {
        withOpenChat { _, holder ->
            composeRule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.OpenSettings(null)) }
            shell.settle()
            choose(holder, ChatPaneStop.ConversationOnly)
            leave()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            assertEquals(CHATS_ROOT, holder.shellNavigator.stack)
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            composeRule.onNodeWithContentDescription("Search chats").assertIsDisplayed()
        }
    }

    /** Leaves the open chat on its relays screen behind the list, runs [open] and asserts its transcript shows. */
    private fun withRelaysBehindTheList(open: (ReturnFixture, MainShellStateHolder) -> Unit) {
        withOpenChat { fixture, holder ->
            openChatInfo()
            composeRule.onNodeWithTag(CHAT_INFO_ROW).performScrollTo().performClick()
            composeRule.onNodeWithTag("chat_info.relays").performScrollTo().performClick()
            val relays = ShellRoute.ChatDetailsScreen(ChatDetailsDestination.Relays)
            shell.awaitCondition { holder.shellNavigator.stack.last() == relays }
            choose(holder, ChatPaneStop.ListOnly)
            open(fixture, holder)
            shell.awaitCondition { holder.paneStops.chosen == ChatPaneStop.ConversationOnly }
            shell.settle()
            assertTrue("no details above the chat", holder.shellNavigator.stack.last() is ShellRoute.Conversation)
            composeRule.onNode(hasText(MESSAGE) and !inList()).assertIsDisplayed()
            composeRule.onNode(hasSetTextAction() and !inList()).assertIsDisplayed()
        }
    }

    /** Mounts the shell in a wide window that takes shares, with the target chat open beside the list. */
    private fun withOpenChat(exercise: (ReturnFixture, MainShellStateHolder) -> Unit) {
        val group = ConversationTimelineTestIds.GROUP_ID
        val record = timelineRecord("ab".repeat(32), 1uL, MESSAGE).copy(groupIdHex = group)
        val scripts = List(OPENS) { ScriptedConversationTimelineSubscription(timelinePage(record)) }
        val fixture = ReturnFixture(timelineScripts = scripts, inMemoryShareDrafts = true)
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(fixture.appState, AppPhase.Ready)
        val import =
            InboundShareImportState().apply {
                store = SerializedPendingShareRequestStore(ShellShareRouteContractTest.MemoryStore())
            }
        shell.withMountedShell(
            width = mutableStateOf(661.dp),
            fixture = fixture,
            shell = { holder ->
                MainShell(
                    appState = fixture.appState,
                    stateHolder = holder,
                    inboundShareRequest = holder.inboundShareRequest.value,
                    shareImport = import,
                    onShareRequestHandled = { holder.acknowledgeInboundShareRequest(it.requestId) },
                )
            },
        ) { mounted, holder ->
            shell.openTarget(mounted, holder)
            exercise(mounted, holder)
        }
    }

    /** Rests the divider at [stop]. */
    private fun choose(
        holder: MainShellStateHolder,
        stop: ChatPaneStop,
    ) {
        composeRule.runOnIdle { holder.paneStops.chosen = stop }
        shell.settle()
    }

    /** True while any node satisfies [matcher]. */
    private fun composed(matcher: SemanticsMatcher): Boolean {
        val nodes = composeRule.onAllNodes(matcher).fetchSemanticsNodes()
        return nodes.isNotEmpty()
    }

    /** The conversation header, the one clickable heading on the conversation, which opens its details. */
    private fun conversationHeader(): SemanticsMatcher {
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        return hasClickAction() and heading and !inList()
    }

    /** Anything inside the list pane. */
    private fun inList() = hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))

    private companion object {
        const val CHAT_INFO_ROW = "chat_info.group_management"
        const val MESSAGE = "pane exit message"
        const val SHARED_TEXT = "shared to the hidden chat"
        const val REQUEST_ID = "pane-exit-share"
        const val OPENS = 3
    }
}
