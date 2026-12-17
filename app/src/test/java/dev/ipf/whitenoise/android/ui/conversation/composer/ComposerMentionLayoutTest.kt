package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.ui.conversation.ConversationCoreRecords
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real composer geometry reserves the editor before constrained mention and emoji suggestions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w780dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerMentionLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var observed = TextFieldValue()
    private var sent: String? = null
    private val candidates =
        (1..23).map { index ->
            MentionComposer.Candidate(
                accountIdHex = index.toString(16).padStart(64, '0'),
                npub = "npub1" + "q".repeat(57) + "qpzry9x8gf2tvdw0s3jn54kh"[index - 1],
                displayName = "Member $index",
                nip05 = null,
            )
        }

    /** Offered rows cannot consume the editor, and members beyond the fifth remain scrollable and selectable. */
    @Test
    fun largeRosterKeepsEditorAndSendWhileLastSuggestionScrolls() {
        render()
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        capture("large_light")
        selectAndSend(8)
    }

    /** A small roster still inserts and sends the same canonical token with the normal compact editor. */
    @Test
    fun smallRosterKeepsNormalInsertionAndFocus() {
        render(memberCount = 2, dark = true)
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        capture("small_dark")
        selectAndSend(2)
    }

    /** Enlarged RTL text retains editor and Send geometry while suggestions use a bounded viewport. */
    @Test
    fun largeTextRtlRosterKeepsTheEditorReachable() {
        render(dark = true, amoled = true, rtl = true, fontScale = 1.5f)
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        capture("large_amoled_rtl")
        selectAndSend(8)
    }

    /** The landscape keyboard remainder keeps a usable input row and scroll-to-select behavior. */
    @Test
    fun compactLandscapeRosterDoesNotFlattenTheEditor() {
        render(width = 720, height = 190, dark = true)
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        capture("landscape_dark")
        selectAndSend(8)
    }

    /** Reply chrome keeps editor usable while mentions show >2 full rows and scroll past 5 (#5201). */
    @Test
    fun replyAndMentionsKeepTheEditorAndCancelVisible() {
        render(replying = true, height = 440)
        val closedComposerHeight = composerNodeHeight(composeRule.onNodeWithTag(TAG))
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        composeRule.onNodeWithText("Parent message").assertIsDisplayed()
        assertAtLeastThreeFullRowsVisible()
        capture("reply_light")
        selectAndSend(8, keepReplyVisible = true, expectedClosedHeight = closedComposerHeight)
    }

    /** Narrowing a scrolled query returns to the first match and closing restores the normal layout (#5201). */
    @Test
    fun narrowingQueryReturnsToFirstMatchAndClosingRestoresLayout() {
        render(replying = true, height = 440)
        val closedHeight = composerNodeHeight(composeRule.onNodeWithTag(TAG))
        openMentions()
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).performScrollToNode(hasText("Member 8"))
        composeRule.onNodeWithText("Member 8").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Hi @1")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Member 1").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("Hi ")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).assertDoesNotExist()
        assertEquals(closedHeight, composerNodeHeight(composeRule.onNodeWithTag(TAG)), 2f)
    }

    /** Short wide viewport with reply open constrains mention scrolling while keeping reply, field and Send usable. */
    @Test
    fun compactLandscapeReplyKeepsEditorUsableAndScrollsBeyondFifth() {
        render(width = 720, height = 220, replying = true, dark = true)
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        composeRule.onNodeWithText("Parent message").assertIsDisplayed()
        selectAndSend(8, keepReplyVisible = true)
    }

    /** Slash-command suggestions share the expanded composer slot alongside a reply preview (#5201). */
    @Test
    fun slashCommandSuggestionsShareSlotWithReplyPreview() {
        val commands =
            listOf(
                AgentCommandSet(
                    agentPubkeyHex = "aa".repeat(32),
                    agentName = "Helper",
                    commands =
                        listOf(
                            AgentSessionCommand("summarize", "topic", "Summarize recent messages"),
                            AgentSessionCommand("search", "query", "Search the chat"),
                        ),
                ),
            )
        render(replying = true, height = 440, agentCommands = commands)
        val originalHeight = pillHeight()
        composeRule.onNode(hasSetTextAction()).performClick().performTextReplacement("/")
        composeRule.waitForIdle()
        assertUsableEditor(originalHeight)
        composeRule.onNodeWithText("Parent message").assertIsDisplayed()
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("composer.agent_command.summarize").performClick()
        composeRule.waitForIdle()
        assertTrue(observed.text.startsWith("/summarize "))
    }

    /** Edit-mode suggestions preserve the same canonical payload and reachable Save action. */
    @Test
    fun editedMessageKeepsItsInputHeightAndMentionInsertion() {
        render(editing = true, height = 560)
        val originalHeight = pillHeight()
        openMentions()
        assertUsableEditor(originalHeight)
        selectAndSend(5)
    }

    /** Manual expansion still hides suggestions; returning to automatic restores them without losing the draft. */
    @Test
    fun manualResizeAndReturnPreserveTheQuery() {
        render(height = 600)
        openMentions()
        val automaticHeight = composerNodeHeight(composeRule.onNodeWithTag(TAG))
        composeRule.onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG).performTouchInput {
            swipe(center, center - Offset(0f, 240f), durationMillis = 320)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Member 1").assertDoesNotExist()
        val returnDistance = composerNodeHeight(composeRule.onNodeWithTag(TAG)) - automaticHeight
        composeRule.onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG).performTouchInput {
            swipe(center, center + Offset(0f, returnDistance), durationMillis = 320)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Member 1").assertIsDisplayed()
        assertEquals("Hi @", observed.text)
        selectAndSend(5)
    }

    /** Shortcode suggestions share the allocation rule and cannot squeeze the editor in a small viewport. */
    @Test
    fun shortcodeSuggestionsPreserveCompactEditorHeight() {
        render(width = 720, height = 190)
        val originalHeight = pillHeight()
        composeRule.onNode(hasSetTextAction()).performTextReplacement(":smile")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(EMOJI_SUGGESTIONS_TEST_TAG)).fetchSemanticsNodes().isNotEmpty()
        }
        assertUsableEditor(originalHeight)
    }

    /** A full automatic draft must not starve the mention list while its text viewport scrolls. */
    @Test
    fun longDraftLeavesAScrollableMentionRow() {
        render()
        val draft = (1..30).joinToString("\n") { "Draft line $it" } + "\n@"
        composeRule.onNode(hasSetTextAction()).performClick().performTextReplacement(draft)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Member 1").assertIsDisplayed()
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).performScrollToNode(hasText("Member 5"))
        composeRule.onNodeWithText("Member 5").performClick()
        composeRule.onNode(hasSetTextAction()).assertIsFocused()
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsDisplayed().performClick()
        assertEquals(draft.dropLast(1) + "@${candidates[4].npub} ", sent)
    }

    /** The same long-draft reserve keeps shortcode suggestions visible instead of measuring them to zero. */
    @Test
    fun longDraftLeavesShortcodeSuggestionsVisible() {
        render(dark = true)
        val draft = (1..30).joinToString("\n") { "Draft line $it" } + "\n:smile"
        composeRule.onNode(hasSetTextAction()).performClick().performTextReplacement(draft)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(EMOJI_SUGGESTIONS_TEST_TAG)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(EMOJI_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed().assertIsFocused()
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsDisplayed()
        capture("long_draft_dark")
    }

    /** Enters the trigger through the production field, retaining real focus and user-edit callbacks. */
    private fun openMentions() {
        composeRule.onNode(hasSetTextAction()).performClick().performTextInput("@")
        composeRule.waitForIdle()
    }

    /** Checks actual visible bounds rather than the source's chosen measurement implementation. */
    private fun assertUsableEditor(originalHeight: Float) {
        val field = composeRule.onNode(hasSetTextAction())
        field.assertIsDisplayed().assertIsFocused()
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertIsDisplayed()
        assertTrue("suggestions must not shrink the editor", pillHeight() >= originalHeight - 1f)
        assertTrue("the active text line must stay visible", field.fetchSemanticsNode().boundsInRoot.height >= 20f)
        assertTrue("Send must keep a usable visible target", send.fetchSemanticsNode().boundsInRoot.height >= 32f)
    }

    /** Asserts that at least three complete member rows fit inside the mention list viewport. */
    private fun assertAtLeastThreeFullRowsVisible() {
        val listBounds = composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).fetchSemanticsNode().boundsInRoot
        for (index in 1..3) {
            val rowBounds = composeRule.onNodeWithText("Member $index").fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Member $index should fit completely inside mention viewport ($rowBounds vs $listBounds)",
                rowBounds.top >= listBounds.top - 1f && rowBounds.bottom <= listBounds.bottom + 1f,
            )
        }
    }

    /** Scrolls the requested member into view, then verifies canonical insertion, focus, reply and Send. */
    private fun selectAndSend(
        member: Int,
        keepReplyVisible: Boolean = false,
        expectedClosedHeight: Float? = null,
    ) {
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).performScrollToNode(hasText("Member $member"))
        composeRule.onNodeWithText("Member $member").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasSetTextAction()).assertIsFocused()
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).assertDoesNotExist()
        if (keepReplyVisible) composeRule.onNodeWithText("Parent message").assertIsDisplayed()
        if (expectedClosedHeight != null) {
            assertEquals(expectedClosedHeight, composerNodeHeight(composeRule.onNodeWithTag(TAG)), 2f)
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        assertEquals("Hi @${candidates[member - 1].npub} ", sent)
    }

    /** Reads the editor independently of the suggestion area. */
    private fun pillHeight(): Float {
        val node = composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).fetchSemanticsNode()
        return node.size.height.toFloat()
    }

    /** Records only synthetic production-composer content for public review. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_mentions_$name.png")
    }

    /** Hosts the real composer in an IME-sized remainder without inventing keyboard behavior in Robolectric. */
    @Suppress("LongParameterList")
    private fun render(
        memberCount: Int = 23,
        width: Int = 360,
        height: Int = 400,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        replying: Boolean = false,
        editing: Boolean = false,
        agentCommands: List<AgentCommandSet> = emptyList(),
    ) {
        observed = TextFieldValue("Hi ", TextRange(3))
        composeRule.setContent {
            CompositionLocalProvider(
                // Capture the focused editor independently of how long suggestions took to load.
                LocalCursorBlinkEnabled provides false,
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale) {
                    Surface(Modifier.width(width.dp).height(height.dp)) {
                        Box(contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                replyingTo = replyRecord().takeIf { replying },
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { body, _ -> sent = body },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                initialDraft = observed,
                                onDraftChange = { draftValue, _ -> observed = draftValue },
                                editingMessageId = "edit-message".takeIf { editing },
                                editingInitialText = "Hi ".takeIf { editing },
                                mentionCandidates = candidates.take(memberCount),
                                mentionPickerEnabled = true,
                                agentCommands = agentCommands,
                                modifier = Modifier.testTag(TAG),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Supplies a synthetic reply owner without persistence or network access. */
    private fun replyRecord() = ConversationCoreRecords.received("parent", "Parent message")

    private companion object {
        const val TAG = "mention-composer"
    }
}
