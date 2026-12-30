package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.media.FixtureTeardownHandle
import dev.ipf.whitenoise.android.media.InMemoryPendingForwardRequestStore
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionCard
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentRequestSender
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises real admission and a separate receiver store over the existing loopback relay. */
@RunWith(AndroidJUnit4::class)
class OutgoingSecretRefusalRelayDeviceTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Blocks the full batch and checks delivery after reopening the picker with the clean item. */
    @Test(timeout = 180_000L)
    fun sec023ForwardRefusalKeepsSelectionAndRecovers() =
        runBlocking {
            withAgentGroup("Forward source") { relay ->
                val destination = relay.prepareForwardDestination()
                val clean = relay.forwardPayload("Safe forward control")
                val flagged = relay.forwardPayload(detectorPlaceholder)
                withRelayUi(relay, startChatList = true) { state, teardown ->
                    val payloads = mutableStateOf(listOf(clean, flagged))
                    mountForwardPicker(state, relay, teardown, payloads)
                    selectForwardDestination()
                    assertTrue(
                        "Destination must be empty before confirmation",
                        relay.forwardDeliveries(destination).isEmpty(),
                    )
                    composeRule.onNodeWithTag("forward.confirm").performClick()
                    assertForwardRefusal()
                    composeRule.runOnIdle {
                        assertNull("Refusal must not start a forward session", state.forwarding.state.value)
                    }
                    assertStableCount(expected = 0) { relay.forwardDeliveries(destination).size }
                    reopenWithCleanSelection(payloads, clean)
                    selectForwardDestination()
                    composeRule.onNodeWithTag("forward.confirm").performClick()
                    val delivered = awaitSingleDelivery { relay.forwardDeliveries(destination) }
                    assertTrue(
                        "The corrected forward must contain the clean first item",
                        delivered.plaintext == clean.text,
                    )
                    assertStableCount(expected = 1) { relay.forwardDeliveries(destination).size }
                }
            }
        }

    /** Checks refusal and recovery through the same editable answer and the agent’s receiver store. */
    @Test(timeout = 180_000L)
    fun sec023OrdinaryAgentAnswerRefusalKeepsDraftAndRecovers() =
        runBlocking {
            withAgentGroup("Ordinary agent answer") { relay ->
                val question = relay.publishOrdinaryQuestion()
                withRelayUi(relay) { state, teardown ->
                    val controller = relay.startAnswerController(state, teardown)
                    mountQuestionCard(state, controller, teardown, question)
                    val answer = composeRule.onNode(hasSetTextAction())
                    val submit = composeRule.onNodeWithText(text(R.string.agent_question_send))
                    assertTrue("Question must have no existing requests", relay.requestsFor(question).isEmpty())
                    answer.performTextReplacement(detectorPlaceholder)
                    submit.assertIsEnabled().performClick()
                    assertAnswerNotice(state, detectorPlaceholder)
                    submit.assertIsEnabled()
                    assertStableCount(expected = 0) { relay.requestsFor(question).size }
                    answer.performTextReplacement("Corrected ordinary answer")
                    submit.assertIsEnabled().performClick()
                    val delivered = awaitSingleDelivery { relay.requestsFor(question) }
                    assertTrue(
                        "The corrected answer must reach the agent",
                        delivered.plaintext.contains("Corrected ordinary answer"),
                    )
                    assertStableCount(expected = 1) { relay.requestsFor(question).size }
                }
            }
        }

    /** Waits for the separate receiver to join the destination before mounting the picker. */
    private suspend fun AgentRelayGroup.prepareForwardDestination(): String {
        val destination = viewerRuntime.createGroup(viewer.label, DESTINATION, listOf(agent.accountIdHex), null)
        return destination.requireCreatedGroupId().also { awaitInvite(agentRuntime, agent.label, it) }
    }

    /** Commits the source text before building the payload that the Forward picker receives. */
    private suspend fun AgentRelayGroup.forwardPayload(content: String): ForwardMessagePayload.Text {
        val sent = viewerRuntime.sendText(viewer.label, group, content)
        return ForwardMessagePayload.Text(group, sent.messageIds.single(), content)
    }

    /** Mounts the production picker and gives each payload selection its own composition. */
    private fun mountForwardPicker(
        state: WhiteNoiseAppState,
        relay: AgentRelayGroup,
        teardown: FixtureTeardownHandle,
        payloads: MutableState<List<ForwardMessagePayload.Text>>,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                if (teardown.mounted.value && payloads.value.isNotEmpty()) {
                    key(payloads.value) {
                        ForwardMessageSheet(
                            appState = state,
                            payloads = payloads.value,
                            sourceAccountRef = relay.viewer.label,
                            originGroupIdHex = relay.group,
                            onDismiss = { payloads.value = emptyList() },
                        )
                    }
                }
            }
        }
    }

    /** Waits for the destination row and requires an enabled confirmation after selecting it. */
    private fun selectForwardDestination() {
        composeRule.waitUntil(UI_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(DESTINATION).fetchSemanticsNodes().size == 1
        }
        composeRule.onNodeWithText(DESTINATION).performClick()
        composeRule.onNodeWithText(DESTINATION).assertIsSelected()
        composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
    }

    /** Checks the refusal notice and confirms the picker and its selected recipient stay available. */
    private fun assertForwardRefusal() {
        composeRule.onNodeWithText(text(R.string.forward_private_key_blocked)).assertExists()
        composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG).assertExists()
        composeRule.onNodeWithText(DESTINATION).assertIsSelected()
        composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
    }

    /** Closes the first picker through its UI before mounting it again with the clean item. */
    private fun reopenWithCleanSelection(
        payloads: MutableState<List<ForwardMessagePayload.Text>>,
        clean: ForwardMessagePayload.Text,
    ) {
        composeRule.onNodeWithContentDescription(text(R.string.close)).performClick()
        composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle { payloads.value = listOf(clean) }
    }

    /** Reads actual forwarded chat events from the separate receiver store. */
    private fun AgentRelayGroup.forwardDeliveries(destination: String): List<AppMessageRecordFfi> =
        agentRuntime.messages(agent.label, destination, 10u, listOf(MARMOT_CHAT_EVENT_KIND))

    /** Publishes the question as the agent and waits for the viewer to parse its timeline event. */
    private suspend fun AgentRelayGroup.publishOrdinaryQuestion(): AgentItem {
        val fields =
            """{"type":"question","body":{"answer_via":"request","questions":
                [{"id":"ordinary","text":"How should we proceed?","allow_text":true,"options":[]}]}}"""
        val tags =
            listOf(
                listOf("v", "1"),
                listOf("state", "waiting"),
                listOf("title", "Question"),
                listOf("harness", "codex"),
                listOf("item_id", "sec023-question"),
                listOf("seq", "1"),
                listOf("fields", fields),
            )
        val sent = agentRuntime.sendCustomEvent(agent.label, group, AgentItemReader.ITEM_KIND, tags, "")
        val id = sent.messageIds.single()
        val query =
            TimelineMessageQueryFfi.page(
                groupIdHex = group,
                search = null,
                before = null,
                beforeMessageId = null,
                after = null,
                afterMessageId = null,
                limit = 20u,
            )
        return withTimeout(UI_TIMEOUT_MS) {
            var item: AgentItem? = null
            while (item == null) {
                val row =
                    viewerRuntime.timelineMessages(viewer.label, query).messages.firstOrNull { it.messageIdHex == id }
                item = row?.let(AgentItemReader::input)?.let(AgentItemReader::read)
                if (item == null) delay(100L)
            }
            check(item.body is AgentItemBody.Question)
            item
        }
    }

    /** Registers the controller for teardown and waits for its real send gate to open. */
    private suspend fun AgentRelayGroup.startAnswerController(
        state: WhiteNoiseAppState,
        teardown: FixtureTeardownHandle,
    ): ConversationController {
        val details = viewerRuntime.groupDetails(viewer.label, group)
        return withContext(Dispatchers.Main.immediate) {
            val controller = ConversationController(state, details.group, startOnConstruction = true)
            teardown.controller = controller
            withTimeout(UI_TIMEOUT_MS) {
                while (!controller.canSendAgentControl) delay(100L)
            }
            controller
        }
    }

    /** Connects the production editable card to the same controller and request sender as the app. */
    private fun mountQuestionCard(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        teardown: FixtureTeardownHandle,
        question: AgentItem,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                if (teardown.mounted.value) {
                    Surface {
                        val sender = rememberAgentRequestSender(question, controller, state)
                        AgentQuestionCard(
                            item = question,
                            actions =
                                AgentItemActions(
                                    agentName = "Test agent",
                                    enabled = true,
                                    status = sender.status,
                                    onSend = { sender.send(it) },
                                ),
                        )
                    }
                }
            }
        }
    }

    /** Checks the app notice and the original text in the editable field’s semantics. */
    private fun assertAnswerNotice(
        state: WhiteNoiseAppState,
        expectedEdit: String,
    ) {
        val expectedNotice = text(R.string.send_private_key_blocked)
        composeRule.waitUntil(UI_TIMEOUT_MS) {
            composeRule.runOnIdle { state.toast?.title?.resolve(state.appContext) == expectedNotice }
        }
        val field = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode()
        assertTrue(
            "The ordinary answer must stay editable and keep its contents",
            field.config[SemanticsProperties.EditableText].text == expectedEdit,
        )
    }

    /** Reads requests addressed to this question from the agent’s store and filters by the viewer. */
    private fun AgentRelayGroup.requestsFor(question: AgentItem): List<AppMessageRecordFfi> =
        agentRuntime.messages(agent.label, group, 10u, listOf(AgentItemReader.REQUEST_KIND)).filter { record ->
            record.sender == viewer.accountIdHex && record.tags.any { it.values == listOf("e", question.rowId) }
        }

    /** Waits for delivery and fails if the receiver already has more than one matching event. */
    private suspend fun awaitSingleDelivery(read: () -> List<AppMessageRecordFfi>): AppMessageRecordFfi =
        withTimeout(UI_TIMEOUT_MS) {
            var records = read()
            while (records.isEmpty()) {
                delay(100L)
                records = read()
            }
            assertEquals("Expected exactly one receiver event", 1, records.size)
            records.single()
        }

    /** Samples the receiver through the settle window to detect delayed sends or duplicates. */
    private suspend fun assertStableCount(
        expected: Int,
        readCount: () -> Int,
    ) {
        val deadline = SystemClock.elapsedRealtime() + RECEIVER_SETTLE_MS
        do {
            assertEquals("Receiver event count after admission settled", expected, readCount())
            delay(100L)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertEquals("Final receiver event count", expected, readCount())
    }

    /** Owns the app state and controller lifetimes until Compose has unmounted their UI. */
    private suspend fun withRelayUi(
        relay: AgentRelayGroup,
        startChatList: Boolean = false,
        run: suspend (WhiteNoiseAppState, FixtureTeardownHandle) -> Unit,
    ) {
        val teardown = FixtureTeardownHandle()
        try {
            val state =
                withContext(Dispatchers.Main.immediate) {
                    relay.newAppState().apply {
                        teardown.appState = this
                        accountListLoaded = true
                        if (startChatList) {
                            forwardRequestPersistence.override(
                                SerializedPendingForwardRequestStore(InMemoryPendingForwardRequestStore()),
                            )
                            val chats = ChatsController(this).apply { setChatListHostStarted(true) }
                            teardown.chatsController = chats
                            attachChatsController(chats)
                            teardown.chatsBindJob = mutationsScope.launch { chats.bind(relay.viewer.label) }
                        }
                    }
                }
            run(state, teardown)
        } finally {
            try {
                composeRule.runOnUiThread { teardown.mounted.value = false }
                composeRule.waitForIdle()
            } finally {
                withContext(NonCancellable) {
                    val windows = teardown.cancelOwnersOnMain()
                    withTimeout(10_000L) { teardown.awaitRetirement(windows) }
                }
            }
        }
    }

    private fun text(id: Int): String = composeRule.activity.getString(id)

    private companion object {
        const val DESTINATION = "Forward receiver"
        const val UI_TIMEOUT_MS = 30_000L
        const val RECEIVER_SETTLE_MS = 1_500L

        // Deliberately never a usable key. Only the existing shape-based detector recognizes this input.
        val detectorPlaceholder = "nsec1" + "q".repeat(58)
    }
}
