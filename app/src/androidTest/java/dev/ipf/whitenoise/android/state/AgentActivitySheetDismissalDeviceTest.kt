package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_OVERVIEW_RETRY_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_SELECTOR_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.conversation.agent.agentThreadDestination
import dev.ipf.whitenoise.android.ui.conversation.agent.verifiedAgentRoster
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineRowVisible
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** CON-072 through the production composer, activity sheet, transcript and Android Back dispatcher. */
@RunWith(AndroidJUnit4::class)
class AgentActivitySheetDismissalDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BackOptInFixtureActivity>()

    private var fixtureDeadlineMs = 0L

    /** The pin is part of the current sheet visit, even when its departed agent's thread is still in the chat. */
    @Test
    fun closingDepartedAgentsSettingsLetsTranscriptThreadBackReturnToChat() =
        runBlocking {
            withAgentGroup("Agent settings and thread") { fixture ->
                fixtureDeadlineMs = fixture.deadlineMs
                verifyConversation(fixture, fixture.publishThreadHistory())
            }
        }

    private suspend fun verifyConversation(
        fixture: AgentRelayGroup,
        thread: FixtureThread,
    ) {
        val snapshot =
            fixture.viewerRuntime.subscribeBlockedUsers(fixture.viewer.label).use { subscription ->
                checkNotNull(subscription.snapshot())
            }
        val state = withContext(Dispatchers.Main.immediate) { fixture.newAppState() }
        try {
            // This chat has existing history. Seed the entry projection the live chat list normally supplies.
            val row =
                checkNotNull(fixture.viewerRuntime.chatListRow(fixture.viewer.label, fixture.group)) {
                    "The fixture requires the native chat-list row"
                }
            val chat = state.loadCreatedChatListItem(fixture.group).copy(projection = row)
            val controller =
                withContext(Dispatchers.Main.immediate) {
                    state.runtimeMirrors.blocks.install(snapshot, accountRef = fixture.viewer.label)
                    ConversationController(
                        state,
                        chat.group,
                        initialMemberSnapshot = chat.memberSnapshot,
                        initialChatListRow = row,
                        startOnConstruction = true,
                    )
                }
            exerciseConversation(fixture, state, chat, controller, thread)
        } finally {
            withContext(NonCancellable) {
                checkNotNull(state.mutationsScope.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    private suspend fun exerciseConversation(
        fixture: AgentRelayGroup,
        state: WhiteNoiseAppState,
        chat: ChatListItem,
        controller: ConversationController,
        thread: FixtureThread,
    ) {
        val mounted = mutableStateOf(true)
        var leftChat = false
        try {
            composeRule.setContent {
                if (mounted.value) {
                    WhiteNoiseTheme {
                        ConversationScreen(state, chat, controller, onBack = { leftChat = true })
                    }
                }
            }
            awaitProjectedThread(controller, thread)
            revealTranscriptThread()
            assertPinnedSettingsSurviveNestedBack()
            removeAgent(fixture, controller)
            awaitProjectedThread(controller, thread)
            awaitDisplayed(inSheet(text(R.string.agent_overview_no_session_status)))
            awaitDisplayed(inSheet(hasTestTag(AGENT_OVERVIEW_RETRY_TAG)))
            assertThreadBackReturnsToChat()
            composeRule.runOnIdle { assertFalse("Back left the conversation", leftChat) }
        } finally {
            try {
                composeRule.runOnIdle { mounted.value = false }
                composeRule.waitForIdle()
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { controller.onCleared() }
            }
        }
    }

    private fun assertPinnedSettingsSurviveNestedBack() {
        click(hasTestTag(AGENT_SELECTOR_BUTTON_TAG))
        click(text(R.string.agent_selector_more_settings))
        val setting = inSheet(hasText(SETTING_LABEL))
        awaitDisplayed(setting)
        click(inSheet(text(R.string.agent_overview_activity)))
        awaitDisplayed(inHeader(text(R.string.agent_activity)))
        click(inHeader(description(R.string.back)))
        awaitDisplayed(setting)
    }

    private suspend fun removeAgent(
        fixture: AgentRelayGroup,
        controller: ConversationController,
    ) {
        val viewer = fixture.viewer
        val agent = fixture.agent.accountIdHex
        val member = fixture.viewerRuntime.groupMembers(viewer.label, fixture.group).single { it.memberIdHex == agent }
        assertTrue(withContext(Dispatchers.Main.immediate) { controller.removeMember(member) })
        val roster =
            fixture.viewerRuntime
                .groupMembers(viewer.label, fixture.group)
                .map { it.memberIdHex }
                .toSet()
        assertTrue("Only the generated viewer should remain", roster == setOf(viewer.accountIdHex))
        composeRule.waitUntil(remainingUiWaitMs()) {
            composeRule.runOnIdle { controller.verifiedAgentRoster() == roster }
        }
    }

    private fun assertThreadBackReturnsToChat() {
        click(inHeader(description(R.string.close)))
        awaitSheetClosed()
        revealTranscriptThread()
        click(transcriptThread())
        awaitDisplayed(inHeader(text(R.string.agent_thread_title)))
        awaitDisplayed(inSheet(hasText(QUESTION_TEXT)))
        click(inHeader(description(R.string.back)))
        awaitDisplayed(inHeader(text(R.string.agent_activity)))
        composeRule.onNode(inHeader(description(R.string.back))).assertDoesNotExist()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        // Check key injection separately. Dialog dismissal need not emit a window-content change.
        assertTrue("Could not inject Android Back", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
        awaitSheetClosed()
        awaitDisplayed(transcriptThread())
    }

    private fun awaitProjectedThread(
        controller: ConversationController,
        thread: FixtureThread,
    ) {
        composeRule.waitUntil(
            conditionDescription = "the authoritative transcript contains the question under its native task",
            timeoutMillis = remainingUiWaitMs(),
        ) {
            composeRule.runOnIdle {
                val timeline = controller.timeline
                val question = timeline.singleOrNull { it.record.messageIdHex == thread.questionId }
                controller.hasPublishedAuthoritativeTimeline &&
                    question != null &&
                    conversationTimelineRowVisible(question) &&
                    agentThreadDestination(question.projected) { timeline } == thread.taskId
            }
        }
    }

    private fun revealTranscriptThread() {
        val transcript = hasTestTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
        awaitDisplayed(transcript)
        if (!composeRule.onNode(transcriptThread()).isDisplayed()) {
            composeRule.onNode(transcript).performScrollToNode(text(R.string.agent_thread_open))
        }
        awaitDisplayed(transcriptThread())
    }

    private fun transcriptThread() =
        text(R.string.agent_thread_open) and
            hasAnyAncestor(hasTestTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE))

    private fun awaitSheetClosed() {
        composeRule.waitUntil(remainingUiWaitMs()) {
            composeRule.onAllNodes(hasTestTag(SHEET_TAG)).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(SHEET_TAG).assertDoesNotExist()
    }

    private fun click(matcher: SemanticsMatcher) {
        awaitDisplayed(matcher)
        composeRule.onNode(matcher).performClick()
    }

    private fun awaitDisplayed(matcher: SemanticsMatcher) {
        composeRule.waitUntil(remainingUiWaitMs()) { composeRule.onNode(matcher).isDisplayed() }
        composeRule.onNode(matcher).assertIsDisplayed()
    }

    private fun remainingUiWaitMs(): Long {
        val remaining = fixtureDeadlineMs - SystemClock.elapsedRealtime()
        check(remaining > 0) { "The agent fixture deadline expired" }
        return minOf(UI_TIMEOUT_MS, remaining)
    }

    private fun inSheet(matcher: SemanticsMatcher): SemanticsMatcher = matcher and hasAnyAncestor(hasTestTag(SHEET_TAG))

    private fun inHeader(matcher: SemanticsMatcher) = inSheet(matcher and hasAnyAncestor(hasTestTag("sheet.header")))

    private fun text(
        @StringRes label: Int,
    ): SemanticsMatcher = hasText(composeRule.activity.getString(label))

    private fun description(
        @StringRes label: Int,
    ): SemanticsMatcher = hasContentDescription(composeRule.activity.getString(label))

    private suspend fun AgentRelayGroup.publishThreadHistory(): FixtureThread {
        val session =
            publishAgentItem("model-session", "running", 1, SESSION_FIELDS, harness = "codex").messageIds.single()
        val task = publishAgentItem("subagent-task", "running", 2, TASK_FIELDS, harness = "codex").messageIds.single()
        awaitReceivedAgentItem(session)
        awaitReceivedAgentItem(task)
        val question =
            publishAgentItem("subagent-question", "waiting", 3, QUESTION_FIELDS, threadRoot = task, harness = "codex")
                .messageIds
                .single()
        awaitReceivedAgentItem(question)
        return FixtureThread(taskId = task, questionId = question)
    }

    private data class FixtureThread(
        val taskId: String,
        val questionId: String,
    )

    private companion object {
        const val UI_TIMEOUT_MS = 15_000L
        const val SHEET_TAG = "sheet.surface"
        const val SETTING_LABEL = "Review mode"
        const val QUESTION_TEXT = "Which example should I check?"
        const val SESSION_FIELDS =
            """{"type":"session","body":{"settings":[{"id":"mode","label":"$SETTING_LABEL","value":"read-only"}]}}"""
        const val TASK_FIELDS = """{"type":"task","body":{"kind":"subagent","description":"Check the example"}}"""
        const val QUESTION_FIELDS =
            """{"type":"question","body":{"questions":[{"id":"example","text":"$QUESTION_TEXT","allow_text":true}]}}"""
    }
}
