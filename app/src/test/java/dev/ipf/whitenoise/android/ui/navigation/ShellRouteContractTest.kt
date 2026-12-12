package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MountedConversationControllers
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.globalSearchKey
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_INITIAL_LOADING_TEST_TAG
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Route behaviour the production shell must keep while its route state moves behind a single owner. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellRouteContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)

    /** A switch to another account closes the open conversation and leaves no open context behind. */
    @Test fun anOrdinaryAccountSwitchClosesTheOpenConversation() {
        withMountedShell(mutableStateOf(COMPACT_WIDTH)) { fixture, holder ->
            openTarget(fixture, holder)
            composeRule.runOnIdle { fixture.appState.replaceActiveAccount(OTHER_ACCOUNT_REF) }
            awaitCondition { holder.selectedChat.value == null }
            assertEquals(ConversationOpenContext(), holder.selectedChatOpenContext.value)
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            assertNull(holder.sectionState.settingsDetailName)
        }
    }

    /**
     * A signed-out moment, as a wipe passes through, closes the open conversation at once, and the same account
     * coming back does not reopen it.
     */
    @Test fun aSignedOutMomentClosesTheConversationForGood() {
        withMountedShell(mutableStateOf(COMPACT_WIDTH)) { fixture, holder ->
            openTarget(fixture, holder)
            composeRule.runOnIdle { fixture.appState.replaceActiveAccount(null) }
            awaitCondition { holder.selectedChat.value == null }
            assertEquals(ConversationOpenContext(), holder.selectedChatOpenContext.value)
            assertEquals(emptyList<ConversationController>(), fixture.appState.attachedConversationControllers())
            composeRule.runOnIdle { fixture.appState.replaceActiveAccount(ConversationTimelineTestIds.ACCOUNT_REF) }
            settle()
            assertNull(holder.selectedChat.value)
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        }
    }

    /** An open Settings screen returns to Chats in the signed-out moment and stays there on the next account. */
    @Test fun aSignedOutMomentLeavesSettingsForChatsOnTheNextAccount() {
        withMountedShell(mutableStateOf(COMPACT_WIDTH)) { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Appearance) }
            settle()
            assertEquals(SettingsDetail.Appearance.name, holder.sectionState.settingsDetailName)
            composeRule.runOnIdle { fixture.appState.replaceActiveAccount(null) }
            awaitCondition { holder.sectionState.sectionName == MainSection.Chats.name }
            assertNull(holder.sectionState.settingsDetailName)
            composeRule.runOnIdle { fixture.appState.replaceActiveAccount(OTHER_ACCOUNT_REF) }
            settle()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            assertNull(holder.sectionState.settingsDetailName)
        }
    }

    /** Folding and unfolding keeps the one attached conversation controller, not a rebuilt copy. */
    @Test fun crossingTheExpandedWidthKeepsTheSameConversationController() {
        val width = mutableStateOf(EXPANDED_WIDTH)
        withMountedShell(width) { fixture, holder ->
            openTarget(fixture, holder)
            val opened = fixture.appState.attachedConversationControllers().single()
            width.value = COMPACT_WIDTH
            settle()
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertDoesNotExist()
            width.value = EXPANDED_WIDTH
            settle()
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
        }
    }

    /**
     * Beside the list, tapping another chat replaces the open conversation on the tap, while the tapped chat's first
     * page is still loading (#4688). The tapped chat is the selection at once, the previous conversation's message is
     * gone, and the composer stays usable. The tapped chat's message appears once its page answers.
     */
    @Test fun besideTheListTheTappedChatReplacesTheOpenConversationBeforeItsPageLoads() {
        val secondOpenReached = CompletableDeferred<Unit>()
        val secondOpenMayAnswer = CompletableDeferred<Unit>()
        val nextGroup = ReturnFixture(distinctGroupsPerRow = true).rows.first().groupIdHex
        val fixture =
            ReturnFixture(
                timelineScripts =
                    listOf(
                        messageScript(ConversationTimelineTestIds.GROUP_ID, "ab", OPEN_CHAT_MESSAGE),
                        messageScript(nextGroup, "cd", TAPPED_CHAT_MESSAGE),
                    ),
                distinctGroupsPerRow = true,
                beforeTimelineOpen = { index ->
                    if (index == 1) {
                        secondOpenReached.complete(Unit)
                        secondOpenMayAnswer.await()
                    }
                },
            )
        try {
            withMountedShell(mutableStateOf(EXPANDED_WIDTH), fixture) { _, holder ->
                openTarget(fixture, holder)
                awaitCondition { composed(OPEN_CHAT_MESSAGE) == 1 }
                tapRowAndAssertImmediateSelection(nextGroup, holder)
                awaitCondition { secondOpenReached.isCompleted }
                settle()
                // The page is still held, yet the tapped chat already owns the pane.
                assertEquals(0, composed(OPEN_CHAT_MESSAGE))
                assertEquals(0, composed(TAPPED_CHAT_MESSAGE))
                composeRule.onNodeWithTag(CONVERSATION_PANE_PLACEHOLDER_TAG).assertDoesNotExist()
                composeRule.onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG, true).assertCountEquals(0)
                conversationComposer().assertIsDisplayed()
                secondOpenMayAnswer.complete(Unit)
                awaitCondition { composed(TAPPED_CHAT_MESSAGE) == 1 }
                settle()
                assertEquals(0, composed(OPEN_CHAT_MESSAGE))
                conversationComposer().assertIsDisplayed()
            }
        } finally {
            // A reader left suspended would hold a shared IO worker for every later test.
            secondOpenMayAnswer.complete(Unit)
        }
    }

    /** In a compact window the first tap selects the route while its first page is still blocked. */
    @Test fun compactListTapOpensTheConversationBeforeItsPageLoads() {
        val pageReadStarted = CompletableDeferred<Unit>()
        val pageMayAnswer = CompletableDeferred<Unit>()
        val text = "first page from compact list tap"
        val fixture =
            ReturnFixture(
                timelineScripts = listOf(messageScript(ConversationTimelineTestIds.GROUP_ID, "ab", text)),
                beforeTimelineOpen = {
                    pageReadStarted.complete(Unit)
                    pageMayAnswer.await()
                },
            )
        try {
            withMountedShell(mutableStateOf(COMPACT_WIDTH), fixture) { _, holder ->
                tapRowAndAssertImmediateSelection(fixture.target.groupIdHex, holder)
                awaitCondition { pageReadStarted.isCompleted }
                settle()
                assertEquals(0, composed(text))
                composeRule.onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG, true).assertCountEquals(0)
                conversationComposer().assertIsDisplayed().performTextInput("draft typed before history")
                pageMayAnswer.complete(Unit)
                awaitCondition { composed(text) == 1 }
                conversationComposer().assertTextContains("draft typed before history")
            }
        } finally {
            pageMayAnswer.complete(Unit)
        }
    }

    /** Selecting a result for the visible chat keeps its controller and read ownership through the tap. */
    @Test fun searchingFromTheListForTheOpenChatKeepsReadOwnership() {
        withSameChatSearch { fixture, holder ->
            val controller = fixture.appState.attachedConversationControllers().single()
            val tap = requireNotNull(searchResult(fixture).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            composeRule.runOnUiThread {
                assertTrue(tap())
                assertEquals(SEARCH_MESSAGE_ID, holder.selectedChatOpenContext.value.focusMessageId)
                assertEquals(fixture.target.groupIdHex, fixture.appState.activeConversationGroupIdHex)
                assertEquals(ConversationTimelineTestIds.ACCOUNT_REF, fixture.appState.activeConversationAccountRef)
            }
            settle()
            val firstRequest = holder.selectedChatOpenContext.value.focusMessageRequestId
            searchResult(fixture).performClick()
            assertTrue(holder.selectedChatOpenContext.value.focusMessageRequestId > firstRequest)
            settle()
            assertEquals(fixture.target.groupIdHex, fixture.appState.activeConversationGroupIdHex)
            assertSame(controller, fixture.appState.attachedConversationControllers().single())
        }
    }

    /** A result for the chat on the right returns from a chat-details subpage to its transcript. */
    @Test fun searchingFromTheListForTheOpenChatClosesItsDetails() {
        withSameChatSearch { fixture, holder ->
            val heading = hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            composeRule.onNode(heading and !hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))).performClick()
            settle()
            composeRule.onNodeWithTag("chat_info.relays").performScrollTo().performClick()
            awaitCondition { holder.shellNavigator.stack.last() is ShellRoute.ChatDetailsScreen }
            settle()
            conversationComposer().assertDoesNotExist()
            searchResult(fixture).performClick()
            awaitCondition { composed(SEARCH_MESSAGE) == 1 }
            assertEquals(SEARCH_MESSAGE_ID, holder.selectedChatOpenContext.value.focusMessageId)
            assertTrue(holder.shellNavigator.stack.last() is ShellRoute.Conversation)
            conversationComposer().assertIsDisplayed()
        }
    }

    /** Conversation route keys and attachment picker state stay bound to accountRef and runtimeGeneration (#5136). */
    @Test fun conversationRouteKeyAndAttachmentPickersScopeToExactAccount() {
        val shell =
            dev.ipf.whitenoise.android.appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt",
            )
        assertTrue(
            "contentKey = { content -> content?.let { it.accountRef to it.chat.id } ?: MAIN_SHELL_ROUTE_KEY }" in shell,
        )
        val screen =
            dev.ipf.whitenoise.android.appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt",
            )
        assertTrue(
            "val attachmentRouteStates = remember(attachmentOrigin) { ConversationAttachmentRouteStates() }" in screen,
        )
    }

    private fun withSameChatSearch(exercise: (ReturnFixture, MainShellStateHolder) -> Unit) {
        val record = timelineRecord(SEARCH_MESSAGE_ID, 1uL, SEARCH_MESSAGE)
        val fixture =
            ReturnFixture(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(record))),
                searchableMessages = listOf(record),
            )
        withMountedShell(mutableStateOf(EXPANDED_WIDTH), fixture) { _, holder ->
            openTarget(fixture, holder)
            awaitCondition { fixture.appState.activeConversationGroupIdHex == fixture.target.groupIdHex }
            composeRule.onNodeWithContentDescription("Search chats").performClick()
            val inList = hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))
            composeRule.onNode(hasSetTextAction() and inList).performTextInput(SEARCH_MESSAGE)
            awaitCondition { composeRule.onAllNodesWithTag(searchResultTag(fixture)).fetchSemanticsNodes().size == 1 }
            exercise(fixture, holder)
        }
    }

    private fun searchResultTag(fixture: ReturnFixture): String {
        val key = globalSearchKey(fixture.target.groupIdHex, SEARCH_MESSAGE_ID)
        return "global.search.result.$key"
    }

    private fun searchResult(fixture: ReturnFixture) = composeRule.onNodeWithTag(searchResultTag(fixture))

    /** Reads the committed selection in the tap callback's main-thread turn, before Compose can advance a frame. */
    private fun tapRowAndAssertImmediateSelection(
        groupId: String,
        holder: MainShellStateHolder,
    ) {
        val row = composeRule.onNodeWithTag("chat.row.$groupId").assertIsDisplayed()
        val tap = requireNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        composeRule.runOnUiThread {
            assertTrue(tap())
            assertEquals(groupId, holder.selectedChat.value?.id)
        }
    }

    /** A one-message timeline for [groupIdHex] whose only message reads [text]. */
    private fun messageScript(
        groupIdHex: String,
        idByte: String,
        text: String,
    ): ScriptedConversationTimelineSubscription {
        val record = timelineRecord(idByte.repeat(32), 1uL).copy(groupIdHex = groupIdHex, plaintext = text)
        return ScriptedConversationTimelineSubscription(timelinePage(record))
    }

    /** How many composed nodes outside the list pane carry [text], so a list preview can never count. */
    private fun composed(text: String): Int {
        val outsideTheListPane = !hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))
        val carriers = composeRule.onAllNodes(hasText(text, substring = true) and outsideTheListPane, true)
        return carriers.fetchSemanticsNodes().size
    }

    /** The conversation composer, never a text field inside the list pane. */
    private fun conversationComposer(): SemanticsNodeInteraction {
        val outsideTheListPane = !hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))
        return composeRule.onNode(hasSetTextAction() and outsideTheListPane)
    }

    /** Mounts the production shell at [width] for [exercise]. */
    private fun withMountedShell(
        width: MutableState<Dp>,
        fixture: ReturnFixture = ReturnFixture(),
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) = shell.withMountedShell(width, fixture, exercise)

    /** Opens the fixture's target chat from its list row. */
    private fun openTarget(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
    ) = shell.openTarget(fixture, holder)

    /** Lets route transitions finish. */
    private fun settle() = shell.settle()

    /** Waits for asynchronous shell settlement. */
    private fun awaitCondition(condition: () -> Boolean) = shell.awaitCondition(condition)

    private companion object {
        val EXPANDED_WIDTH = 661.dp
        val COMPACT_WIDTH = 660.dp
        const val OTHER_ACCOUNT_REF = "other-contract-account"
        const val OPEN_CHAT_MESSAGE = "open chat only message"
        const val TAPPED_CHAT_MESSAGE = "tapped chat only message"
        const val SEARCH_MESSAGE = "find this message"
        val SEARCH_MESSAGE_ID = "ef".repeat(32)
    }
}

/** Uses the same private account setter as the mounted settings isolation tests. */
private fun WhiteNoiseAppState.replaceActiveAccount(accountRef: String?) {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setActiveAccountRef", String::class.java)
        .apply { isAccessible = true }
        .invoke(this, accountRef)
}

/** Reads the ordered route-controller snapshot using the production registry lock. */
internal fun WhiteNoiseAppState.attachedConversationControllers(): List<ConversationController> {
    val registry =
        WhiteNoiseAppState::class.java
            .getDeclaredField("conversationControllers")
            .apply { isAccessible = true }
            .get(this) as MountedConversationControllers
    return registry.snapshot()
}
