package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.state.shouldPostNotification
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.globalSearchKey
import dev.ipf.whitenoise.android.ui.composableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Back, opening a chat, reading and notifying do at each stop of the divider, in the mounted shell (#6449). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellPaneStopContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)
    private val width = mutableStateOf(WIDE)

    /**
     * Behind the list the open chat stays selected but is not the active one, so nothing in it is marked read and a
     * new message in it notifies. On screen again it reads and stays quiet, as before.
     */
    @Test fun aHiddenChatIsNotActiveForReadsOrNotifications() {
        withOpenChat { fixture, holder ->
            assertActive(fixture, active = true)
            moveTo(holder, ChatPaneStop.ListOnly)
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
            assertNull(fixture.appState.activeConversationGroupIdHex)
            assertActive(fixture, active = false)
            moveTo(holder, ChatPaneStop.Both)
            assertActive(fixture, active = true)
            moveTo(holder, ChatPaneStop.ConversationOnly)
            assertActive(fixture, active = true)
        }
    }

    /**
     * A finger that holds the divider at the screen's edge leaves only a strip of the chat that shows no message, so a
     * message that arrives then stays unread and notifies. A readable part of the chat makes it the active one again.
     */
    @Test fun aChatHeldOffScreenIsNotActiveBeforeTheFingerLetsGo() {
        withOpenChat { fixture, holder ->
            val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG)
            val bounds = handle.fetchSemanticsNode().boundsInRoot
            val toEdge = SCREEN_WIDTH - 1f - bounds.center.x
            handle.performTouchInput {
                down(center)
                moveBy(Offset(viewConfiguration.touchSlop, 0f))
                moveBy(Offset(toEdge - viewConfiguration.touchSlop, 0f))
            }
            composeRule.waitForIdle()
            assertEquals(ChatPaneStop.Both, holder.paneStops.chosen)
            assertActive(fixture, active = false)
            handle.performTouchInput { moveBy(Offset(-toEdge / 2, 0f)) }
            composeRule.waitForIdle()
            assertActive(fixture, active = true)
            handle.performTouchInput {
                moveBy(Offset(toEdge / 2, 0f))
                up()
            }
            shell.settle()
            assertEquals(ChatPaneStop.ListOnly, holder.paneStops.chosen)
            assertActive(fixture, active = false)
        }
    }

    /** The conversation keeps its controller, its draft and the read list its place through every stop. */
    @Test fun everyStopKeepsTheOpenChatAndItsDraft() {
        withOpenChat { fixture, holder ->
            val controller = fixture.appState.attachedConversationControllers().single()
            composer().performTextInput(DRAFT)
            ChatPaneStop.entries.plus(ChatPaneStop.Both).forEach { stop ->
                moveTo(holder, stop)
                assertSame(controller, fixture.appState.attachedConversationControllers().single())
            }
            composer().assertIsDisplayed().assertTextContains(DRAFT)
        }
    }

    /** Chat only is the normal phone view: the arrow and system Back both close it onto a full-width list. */
    @Test fun chatOnlyHasABackArrowAndBackShowsTheFullWidthList() {
        withOpenChat { fixture, holder ->
            composeRule.onAllNodesWithContentDescription(BACK).assertCountEquals(0)
            moveTo(holder, ChatPaneStop.ConversationOnly)
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsNotDisplayed()
            composeRule.onNodeWithContentDescription(BACK).assertIsDisplayed().performClick()
            assertListAlone(holder)
            shell.openTarget(fixture, holder)
            assertEquals(ChatPaneStop.ConversationOnly, holder.paneStops.chosen)
            composer().assertIsDisplayed()
            Espresso.pressBack()
            assertListAlone(holder)
        }
    }

    /** Behind the list the hidden chat takes no Back, so Back leaves the app as it does from the list. */
    @Test fun backInListOnlyDoesNotCloseTheHiddenChat() {
        var leavesTheApp = 0
        val fixture = messageFixture()
        val withOuterBack: @Composable (MainShellStateHolder) -> Unit = { holder ->
            // Registered before the shell, so it only sees presses that no shell handler consumed.
            BackHandler { leavesTheApp += 1 }
            MainShell(appState = fixture.appState, stateHolder = holder)
        }
        shell.withMountedShell(width, fixture, withOuterBack) { _, holder ->
            shell.openTarget(fixture, holder)
            moveTo(holder, ChatPaneStop.ListOnly)
            Espresso.pressBack()
            shell.settle()
            assertEquals(1, leavesTheApp)
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
        }
    }

    /** Tapping the hidden chat in the full-width list shows it again with its draft, not as a new open. */
    @Test fun tappingTheHiddenChatShowsItAsItWas() {
        withOpenChat { fixture, holder ->
            val controller = fixture.appState.attachedConversationControllers().single()
            composer().performTextInput(DRAFT)
            moveTo(holder, ChatPaneStop.ListOnly)
            composer().assertIsNotDisplayed()
            composeRule.onNodeWithTag("chat.row.${fixture.target.groupIdHex}").performClick()
            shell.settle()
            assertEquals(ChatPaneStop.ConversationOnly, holder.paneStops.chosen)
            composer().assertIsDisplayed().assertTextContains(DRAFT)
            assertSame(controller, fixture.appState.attachedConversationControllers().single())
            assertActive(fixture, active = true)
        }
    }

    /** Tapping another chat in the full-width list replaces the hidden one and fills the window with it. */
    @Test fun tappingAnotherChatInListOnlyShowsThatChat() {
        val rows = ReturnFixture(distinctGroupsPerRow = true).rows
        val scripts = listOf(rows.last(), rows.first()).map { script(it.groupIdHex) }
        val fixture = ReturnFixture(timelineScripts = scripts, distinctGroupsPerRow = true)
        withOpenChat(fixture) { _, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            composeRule.onNodeWithTag("chat.row.${rows.first().groupIdHex}").performClick()
            shell.awaitCondition { holder.selectedChat.value?.id == rows.first().groupIdHex }
            shell.settle()
            assertEquals(ChatPaneStop.ConversationOnly, holder.paneStops.chosen)
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsNotDisplayed()
            composer().assertIsDisplayed()
        }
    }

    /** A message result for the hidden chat brings the chat on screen at that message. */
    @Test fun aSearchResultInListOnlyShowsTheChat() {
        val record = timelineRecord(SEARCH_MESSAGE_ID, 1uL, SEARCH_MESSAGE)
        val scripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(record)))
        withOpenChat(ReturnFixture(timelineScripts = scripts, searchableMessages = listOf(record))) { fixture, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            composeRule.onNodeWithContentDescription("Search chats").performClick()
            val inList = hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))
            composeRule.onNode(hasSetTextAction() and inList).performTextInput(SEARCH_MESSAGE)
            val result = "global.search.result.${globalSearchKey(fixture.target.groupIdHex, SEARCH_MESSAGE_ID)}"
            shell.awaitCondition { composeRule.onAllNodesWithTag(result).fetchSemanticsNodes().size == 1 }
            composeRule.onNodeWithTag(result).performClick()
            shell.settle()
            assertEquals(SEARCH_MESSAGE_ID, holder.selectedChatOpenContext.value.focusMessageId)
            composer().assertIsDisplayed()
            assertActive(fixture, active = true)
        }
    }

    /** A notification tap shows its chat from every stop: behind the list, beside it, and on its own. */
    @Test fun aNotificationShowsItsChatAtEveryStop() {
        val inbound = mutableStateOf<NotificationTarget?>(null)
        val requests = mutableStateOf(0L)
        val fixture = messageFixture()
        val target =
            NotificationTarget(
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = fixture.target.groupIdHex,
                messageIdHex = null,
                kind = NotificationTargetKind.MESSAGE,
            )
        shell.withMountedShell(
            width = width,
            fixture = fixture,
            shell = { holder ->
                MainShell(
                    appState = fixture.appState,
                    stateHolder = holder,
                    inboundNotificationTarget = inbound.value,
                    inboundNotificationRequestId = requests.value,
                    onNotificationTargetHandled = { _, _ -> inbound.value = null },
                )
            },
        ) { _, holder ->
            shell.openTarget(fixture, holder)
            ChatPaneStop.entries.forEach { stop ->
                moveTo(holder, stop)
                composeRule.runOnIdle {
                    requests.value += 1L
                    inbound.value = target
                }
                shell.awaitCondition { inbound.value == null }
                shell.settle()
                val expected = if (stop == ChatPaneStop.Both) stop else ChatPaneStop.ConversationOnly
                assertEquals("notification at $stop", expected, holder.paneStops.chosen)
                composer().assertIsDisplayed()
                assertActive(fixture, active = true)
            }
        }
    }

    /** A chat the shell reopens or rebinds by itself stays behind the list, because nobody asked to see it. */
    @Test fun aBackgroundRebindKeepsTheChatHidden() {
        withOpenChat { _, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            composeRule.runOnIdle {
                val route = holder.shellNavigator.stack.last() as ShellRoute.Conversation
                holder.dispatchShellNav(ShellNavEvent.OpenConversation(route), reveal = false)
                holder.dispatchShellNav(ShellNavEvent.RestoreSavedConversation(route))
                assertEquals(ChatPaneStop.ListOnly, holder.paneStops.chosen)
                holder.dispatchShellNav(ShellNavEvent.JumpToConversation(route))
                assertEquals(ChatPaneStop.ConversationOnly, holder.paneStops.chosen)
            }
        }
    }

    /** Dragging moves the real panes in layout alone: no frame of it runs the shell, the list or the transcript. */
    @Test fun draggingRunsNeitherTheListNorTheTranscriptAgain() {
        withOpenChat { _, holder ->
            val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG)
            handle.performTouchInput {
                down(center)
                moveBy(Offset(-40f, 0f))
            }
            composeRule.waitForIdle()
            val runs =
                composableRuns {
                    listOf(-8f, 24f).forEach { step ->
                        repeat(DRAG_FRAMES) {
                            handle.performTouchInput { moveBy(Offset(step, 0f)) }
                            composeRule.waitForIdle()
                        }
                    }
                }
            assertTrue(holder.paneStops.dragging)
            assertEquals(emptyList<String>(), runs.filter { it in PANE_PARTS })
            handle.performTouchInput { up() }
            composeRule.waitForIdle()
            assertFalse(holder.paneStops.dragging)
        }
    }

    /** Upright the window shows the chat alone as it always did, and turned back it shows only the list again. */
    @Test fun turningThePhoneKeepsTheStop() {
        withOpenChat { fixture, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            width.value = NARROW
            shell.settle()
            composer().assertIsDisplayed()
            composeRule.onNodeWithContentDescription(BACK).assertIsDisplayed()
            composeRule.onAllNodesWithTag(CHAT_PANE_HANDLE_TAG).assertCountEquals(0)
            assertActive(fixture, active = true)
            width.value = WIDE
            shell.settle()
            composer().assertIsNotDisplayed()
            assertEquals(ChatPaneStop.ListOnly, holder.paneStops.chosen)
            assertActive(fixture, active = false)
        }
    }

    /** Opening a chat upright shows it there and leaves the stop chosen for the wide window as it was. */
    @Test fun openingAChatUprightKeepsTheWideWindowsStop() {
        withOpenChat { fixture, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            width.value = NARROW
            shell.settle()
            composeRule.onNodeWithContentDescription(BACK).performClick()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            shell.openTarget(fixture, holder)
            composer().assertIsDisplayed()
            assertEquals(ChatPaneStop.ListOnly, holder.paneStops.chosen)
            width.value = WIDE
            shell.settle()
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
            composer().assertIsNotDisplayed()
        }
    }

    /** Recreating the Activity's composition keeps the stop its holder has, and a new holder starts with both panes. */
    @Test fun recreationKeepsTheStopAndAFreshStartDoesNot() {
        withOpenChat { _, holder ->
            moveTo(holder, ChatPaneStop.ListOnly)
            shell.recreate()
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
            composer().assertIsNotDisplayed()
        }
        assertEquals(ChatPaneStop.Both, ChatPaneStops().chosen)
    }

    /** Mounts the shell in a wide window with the target chat open beside the list. */
    private fun withOpenChat(
        fixture: ReturnFixture = messageFixture(),
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) = shell.withMountedShell(width, fixture) { mounted, holder ->
        shell.openTarget(mounted, holder)
        shell.awaitCondition { mounted.appState.activeConversationGroupIdHex == mounted.target.groupIdHex }
        exercise(mounted, holder)
    }

    /** Moves the divider to [stop] with the handle's own accessibility action. */
    private fun moveTo(
        holder: MainShellStateHolder,
        stop: ChatPaneStop,
    ) {
        if (holder.paneStops.chosen == stop) return
        val label =
            when (stop) {
                ChatPaneStop.ListOnly -> "Show only the chat list"
                ChatPaneStop.Both -> "Show the chat list and the chat"
                ChatPaneStop.ConversationOnly -> "Show only the chat"
            }
        val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).fetchSemanticsNode()
        val action = handle.config[SemanticsActions.CustomActions].single { it.label == label }
        composeRule.runOnIdle { assertTrue(action.action()) }
        shell.settle()
        assertEquals(stop, holder.paneStops.chosen)
    }

    /** Asserts whether the target chat marks messages read and holds its notifications back, which go together. */
    private fun assertActive(
        fixture: ReturnFixture,
        active: Boolean,
    ) = composeRule.runOnIdle {
        val state = fixture.appState
        val group = fixture.target.groupIdHex
        assertEquals(active, state.isConversationReadVisible(ConversationTimelineTestIds.ACCOUNT_REF, group))
        val message =
            stateBNotificationUpdate().copy(
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = group,
                messageIdHex = "cd".repeat(32),
            )
        assertEquals(!active, state.shouldPostNotification(message, engineMuted = false))
    }

    /** Asserts the chat closed onto a list that fills the window, with no pane beside it. */
    private fun assertListAlone(holder: MainShellStateHolder) {
        shell.awaitCondition { holder.selectedChat.value == null }
        shell.settle()
        composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(CONVERSATION_PANE_PLACEHOLDER_TAG).assertIsNotDisplayed()
        composeRule.onNodeWithContentDescription(BACK).assertDoesNotExist()
        assertFalse(composeRule.onAllNodes(hasContentDescription("Search chats")).fetchSemanticsNodes().isEmpty())
    }

    /** The conversation composer, never a text field inside the list pane. */
    private fun composer() = composeRule.onNode(hasSetTextAction() and !hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG)))

    /** The target chat with one message in it. */
    private fun messageFixture(): ReturnFixture {
        val scripts = List(OPENS) { script(ConversationTimelineTestIds.GROUP_ID) }
        return ReturnFixture(timelineScripts = scripts)
    }

    /** A one-message timeline for [groupIdHex]. */
    private fun script(groupIdHex: String): ScriptedConversationTimelineSubscription {
        val record = timelineRecord("ab".repeat(32), 1uL, "pane stop message").copy(groupIdHex = groupIdHex)
        return ScriptedConversationTimelineSubscription(timelinePage(record))
    }

    private companion object {
        val WIDE = 661.dp
        val NARROW = 660.dp
        const val BACK = "Back"
        const val DRAFT = "Draft kept behind the list"
        const val OPENS = 3
        const val SEARCH_MESSAGE = "find this message"
        val SEARCH_MESSAGE_ID = "ef".repeat(32)
        const val DRAG_FRAMES = 12

        /** The width of the test's screen, which the shell fills, in pixels at density 1. */
        const val SCREEN_WIDTH = 1280f

        /** The shell, its frame, and the screens, lists and rows of both panes. */
        val PANE_PARTS =
            setOf(
                "MainShell",
                "TwoPaneChatFrame",
                "ConversationRouteAnimatedContent",
                "ChatsScreen",
                "ChatRow",
                "ChatListRowContent",
                "ConversationScreen",
                "ConversationMessageList",
                "ConversationTimelineItem",
                "TimelineRow",
                "MessageBubble",
            )
    }
}
