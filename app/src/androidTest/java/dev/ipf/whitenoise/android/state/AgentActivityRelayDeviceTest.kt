package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRequestEncoder
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRequestSender
import dev.ipf.whitenoise.android.ui.conversation.agent.activityHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.agentDraftInserted
import dev.ipf.whitenoise.android.ui.conversation.agent.answerRecipient
import dev.ipf.whitenoise.android.ui.conversation.agent.awaitRequestTimeout
import dev.ipf.whitenoise.android.ui.conversation.agent.composerStopAction
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineRowVisible
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory

/** Real Android MarmotKit, two isolated group members and a loopback relay. */
@RunWith(AndroidJUnit4::class)
class AgentActivityRelayDeviceTest {
    /** Exercises the published binding with an isolated MLS group and the app's Stop encoder. */
    @Test(timeout = 180_000L)
    fun runningTurnStaysInActivityAndItsStopReachesThePeer() =
        runBlocking {
            withAgentGroup("") { fixture -> runRoundTrip(fixture) }
        }

    /** A plain group prompt stays unsent through a native refusal until the viewer accepts the current model. */
    @Test(timeout = 180_000L)
    fun composerPromptWaitsThroughModelRefusalUntilUseCurrent() =
        runBlocking {
            withAgentGroup("Model admission") { fixture -> verifyModelAdmission(fixture) }
        }

    /** Leave Stop unanswered on a real relay, reread native history and retry with a different event. */
    @Test(timeout = 180_000L)
    fun unansweredStopCanBeRetriedWithoutLosingLateSettlements() =
        runBlocking {
            withAgentGroup("Stop retry") { fixture ->
                val session = fixture.publishAgentItem("model-session", "running", 1, modelSessionFields)
                fixture.awaitReceivedAgentItem(session.messageIds.single())
                val row = fixture.publishAgentItem("turn", "running", 2, """{"type":"turn","body":{}}""")
                val record = fixture.awaitReceivedAgentItem(row.messageIds.single())
                val native = fixture.lookUp(record.sender) { newest(AGENT_TURN_ITEM) }
                val turn = requireNotNull(AgentItemReader.read(record, native))
                val details = fixture.viewerRuntime.groupDetails(fixture.viewer.label, fixture.group)
                withContext(Dispatchers.Main.immediate) {
                    val controller =
                        ConversationController(
                            appState = fixture.newAppState(),
                            initialGroup = details.group,
                            startOnConstruction = true,
                        )
                    try {
                        while (!controller.canSendMessages) delay(100L)
                        fixture.verifyStopRetry(controller, turn)
                    } finally {
                        controller.onCleared()
                    }
                }
            }
        }

    /** Looks up [agent]'s rows in the viewer's native history. */
    private fun <T> AgentRelayGroup.lookUp(
        agent: String,
        block: AgentRowLookup.Look.() -> T,
    ): T = AgentRowLookup(group, agent).look({ viewerRuntime.timelineMessages(viewer.label, it) }, block)

    /** Exercise the composer action, the retained timer, cold history reconstruction and the send lock. */
    private suspend fun AgentRelayGroup.verifyStopRetry(
        controller: ConversationController,
        turn: AgentItem,
    ) = coroutineScope {
        val target = AgentRequestTarget(turn.rowId, turn.agentPubkeyHex)
        val progress = controller.retainedAgentRequestProgress()
        val sender =
            AgentRequestSender(progress, target.rowId, target.agent) { request, token, complete ->
                launch { complete(controller.sendAgentRequest(turn, request, token)) }
            }

        fun stop() = sender.composerStopAction("Agent", "Stop")
        stop().onStop()
        while (progress.nextDeadline == null) delay(100L)
        val first = withContext(Dispatchers.IO) { awaitAgentRequest(agentRuntime, agent.label, group) }
        assertTrue(stop().stopping)
        progress.awaitRequestTimeout(requireNotNull(progress.nextDeadline))
        assertFalse(stop().stopping)
        assertTrue(sender.noResponse)

        val cold = AgentRequestProgress()
        restoreRequests(cold, target)
        assertTrue(cold.noResponse(target.rowId))
        assertEquals(setOf(first.messageIdHex), cold.admittedEventIds)
        stop().onStop()
        val second =
            withContext(Dispatchers.IO) {
                awaitAgentRequest(agentRuntime, agent.label, group, first.messageIdHex)
            }
        while (progress.nextDeadline == null) delay(100L)
        assertEquals(setOf(second.messageIdHex), progress.admittedEventIds)
        settleStop(first.messageIdHex, 3)
        restoreRequests(cold, target)
        assertFalse(cold.noResponse(target.rowId))
        restoreRequests(progress, target)
        assertTrue(stop().stopping)
        settleStop(second.messageIdHex, 4)
        restoreRequests(progress, target)
        assertFalse(stop().stopping)
        assertFalse(sender.noResponse)
    }

    /** Load the same persisted requests and confirmations as a newly opened conversation. */
    private suspend fun AgentRelayGroup.restoreRequests(
        progress: AgentRequestProgress,
        target: AgentRequestTarget,
    ) {
        val targets = listOf(target)
        val replay = progress.requestReplay()
        val history =
            withContext(Dispatchers.IO) {
                viewerRuntime.agentNativeRequestHistory(viewer.label, group, targets, replay)
            }
        progress.reconcileHistory(history, targets, progress.historyRevision)
    }

    /** Return an authenticated receipt from the other member of the disposable group. */
    private suspend fun AgentRelayGroup.settleStop(
        event: String,
        sequence: Int,
    ) = withContext(Dispatchers.IO) {
        val receipt = publishAgentItem("turn", "done", sequence, """{"type":"turn","body":{}}""", event)
        awaitReceivedAgentItem(receipt.messageIds.single())
    }

    /** Waits for the agent's running turn in activity and checks its Stop request arrives intact. */
    private suspend fun runRoundTrip(fixture: AgentRelayGroup) {
        val viewer = fixture.viewer.label
        val agent = fixture.agent.label
        val group = fixture.group
        val window =
            fixture.viewerRuntime.openTimelineWithFallback(viewer, group, 20u, mode = ConversationOpenModeFfi.LATEST)
        try {
            // Use the native window the activity sheet opens, even when the conversation is on a different page.
            window.snapshot()
            val sent = fixture.agentRuntime.sendCustomEvent(agent, group, AgentItemReader.ITEM_KIND, turnTags, "")
            val turn = awaitTurn(window, sent.messageIds.single())
            assertFalse(conversationTimelineRowVisible(turn))
            val item = requireNotNull(AgentItemReader.read(turn.record, turn.projected))
            assertTrue(item.body is AgentItemBody.Turn)
            assertTrue(item.state.isOpen)

            val request = AgentRequestEncoder.encode(item.agentPubkeyHex, item.rowId, AgentRequest.Interrupt("Stop"))
            val token = UUID.randomUUID().toString()
            val acceptance =
                fixture.viewerRuntime.sendCustomEventWithClientToken(
                    viewer,
                    group,
                    request.kind,
                    request.tags,
                    request.content,
                    token,
                )
            val received = awaitAgentRequest(fixture.agentRuntime, agent, group)
            assertEquals(token, acceptance.clientToken)
            assertEquals(acceptance.messageIdHex, received.messageIdHex)
            assertEquals(fixture.viewer.accountIdHex, received.sender)
            assertEquals(request.tags, received.tags.map { it.values })
        } finally {
            try {
                window.cancel()
            } finally {
                window.close()
            }
        }
    }

    /** Drives the production model picker sender and the mounted composer against the isolated native group. */
    private suspend fun verifyModelAdmission(fixture: AgentRelayGroup) {
        val viewer = fixture.viewer.label
        val agent = fixture.agent.accountIdHex
        val group = fixture.group
        val row = fixture.publishAgentItem("model-session", "running", 1, modelSessionFields).messageIds.single()
        val record = fixture.awaitReceivedAgentItem(row)
        val native = fixture.lookUp(agent) { newest(AGENT_SESSION_ITEM) }
        val sessionItem = requireNotNull(AgentItemReader.read(record, native))
        val session = requireNotNull(fixture.lookUp(agent) { modelSession() })
        assertEquals("sonnet", session.model)
        assertTrue(session.answersUnaddressed)
        val details = fixture.viewerRuntime.groupDetails(viewer, group)
        val prompt = TextFieldValue("Run the next turn with the selected model")
        withContext(Dispatchers.Main.immediate) {
            val state = fixture.newAppState()
            val controller =
                ConversationController(appState = state, initialGroup = details.group, startOnConstruction = true)
            try {
                while (!controller.canSendMessages) delay(100L)
                assertFalse(controller.isDirectConversation)
                state.setDraft(viewer, group, prompt)
                val progress = controller.retainedAgentRequestProgress()
                val id = requestOpus(controller, session, sessionItem)
                assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(agent)?.status)
                val request =
                    withContext(Dispatchers.IO) { awaitAgentRequest(fixture.agentRuntime, fixture.agent.label, group) }
                assertEquals(id, request.messageIdHex)

                assertFalse(state.sendConversationText(controller, prompt.text))
                assertEquals(prompt, state.draftSnapshotFor(viewer, group)?.textFieldValue)

                withContext(Dispatchers.IO) {
                    val refusal = fixture.publishAgentItem("model-refusal", "done", 2, modelRefusalFields, id)
                    fixture.awaitReceivedAgentItem(refusal.messageIds.single())
                }
                assertFalse(state.sendConversationText(controller, prompt.text))
                assertEquals(prompt, state.draftSnapshotFor(viewer, group)?.textFieldValue)
                withContext(Dispatchers.IO) { assertEquals(0, fixture.viewerPromptCount(prompt.text)) }
                val refused = requireNotNull(progress.modelChange(agent))
                assertEquals(AgentModelChangeStatus.Unconfirmed, refused.status)
                assertTrue(
                    "The refusal must settle before the model timeout",
                    SystemClock.elapsedRealtime() < refused.expiresAt,
                )

                progress.useCurrentModel(refused, session)
                assertTrue(state.sendConversationText(controller, prompt.text))
                assertNull(progress.modelChange(agent))
                withContext(Dispatchers.IO) {
                    fixture.awaitPeerPrompt(prompt.text)
                    assertEquals(1, fixture.viewerPromptCount(prompt.text))
                }
            } finally {
                controller.onCleared()
            }
        }
    }

    /** Submits the model picker request and returns its native admission id. */
    private suspend fun requestOpus(
        controller: ConversationController,
        session: AgentModelSession,
        item: AgentItem,
    ): String =
        coroutineScope {
            val agent = item.agentPubkeyHex
            val progress = controller.retainedAgentRequestProgress()
            val sender =
                AgentRequestSender(
                    progress = progress,
                    rowId = item.rowId,
                    agent = agent,
                    session = session.session,
                    answersUnaddressed = session.answersUnaddressed,
                ) { request, token, completed ->
                    launch { completed(controller.sendAgentRequest(item, request, token)) }
                }
            val admitted = CompletableDeferred<Boolean>()
            sender.send(AgentRequest.Set("model", "opus", "Use Opus")) { admitted.complete(it) }
            assertTrue(admitted.await())
            requireNotNull(progress.modelChange(agent)?.eventId)
        }

    /** Check the actual parser and the recipient tag delivered to an unpinned group agent. */
    @Test(timeout = 180_000L)
    fun groupAnswerKeepsLiteralCodeAndRealMentionsDistinct() =
        runBlocking {
            withAgentGroup("Agent answers") { fixture ->
                val agent = fixture.agent.accountIdHex
                val npub = requireNotNull(fixture.viewerRuntime.npub(agent))
                val details = fixture.viewerRuntime.groupDetails(fixture.viewer.label, fixture.group)
                val message =
                    withContext(Dispatchers.Main.immediate) {
                        val state = fixture.newAppState()
                        val controller =
                            ConversationController(
                                appState = state,
                                initialGroup = details.group,
                                startOnConstruction = true,
                            )
                        try {
                            while (!controller.canSendMessages) delay(100L)
                            val recipient = controller.answerRecipient(agent)
                            val example = "Example `@$npub`"
                            val first = requireNotNull(agentDraftInserted("Yes", example, recipient))
                            assertEquals("@$npub $example\nYes", first)
                            assertEquals("$first\nNext", agentDraftInserted("Next", first, recipient))
                            val table = "| A | B |\n| --- | --- |\n| 1 | 2 |\n\n"
                            val answer = requireNotNull(agentDraftInserted("Yes", table, recipient))
                            val document = withContext(Dispatchers.IO) { fixture.viewerRuntime.parseMarkdown(answer) }
                            assertTrue(document.blocks.any { it is MarkdownBlockFfi.Table })
                            assertTrue(state.sendConversationText(controller, first))
                            first
                        } finally {
                            controller.onCleared()
                        }
                    }
                fixture.awaitPeerPrompt(message)
                val delivered =
                    fixture.agentRuntime
                        .messages(fixture.agent.label, fixture.group, null, listOf(MARMOT_CHAT_EVENT_KIND))
                        .single { it.sender == fixture.viewer.accountIdHex && it.plaintext == message }
                assertTrue(delivered.tags.any { it.values.take(2) == listOf("p", agent) })
            }
        }

    /** Counts this draft's text messages in the viewer's live native store, including local admissions. */
    private fun AgentRelayGroup.viewerPromptCount(prompt: String): Int =
        viewerRuntime
            .messages(viewer.label, group, null, listOf(MARMOT_CHAT_EVENT_KIND))
            .count { it.plaintext == prompt }

    /** Waits until the agent peer receives the actual prompt over the loopback relay. */
    private suspend fun AgentRelayGroup.awaitPeerPrompt(prompt: String) {
        val kinds = listOf(MARMOT_CHAT_EVENT_KIND)
        while (agentRuntime.messages(agent.label, group, null, kinds).none { it.plaintext == prompt }) {
            delay(100L)
        }
    }

    /** Publishes an agent item, optionally naming the request that it settles. */
    private suspend fun AgentRelayGroup.publishAgentItem(
        item: String,
        state: String,
        sequence: Int,
        fields: String,
        settledRequest: String? = null,
    ) = agentRuntime.sendCustomEvent(
        agent.label,
        group,
        AgentItemReader.ITEM_KIND,
        buildList {
            add(listOf("v", "1"))
            add(listOf("state", state))
            add(listOf("title", item))
            add(listOf("harness", "claude-code"))
            add(listOf("item_id", item))
            add(listOf("session", "model-session"))
            if (item == "turn") add(listOf("turn", "turn"))
            add(listOf("seq", sequence.toString()))
            add(listOf("fields", fields))
            settledRequest?.let { add(listOf("settles", it)) }
        },
        "",
    )

    /** Reports two model choices and a group agent that answers plain prompts. */
    private val modelSessionFields =
        """
        {"type":"session","body":{"settings":[
          {"id":"model","label":"Model","value":"sonnet","options":["sonnet","opus"]},
          {"id":"answers","label":"Answers","value":"every_message"}
        ]}}
        """.trimIndent()

    private val modelRefusalFields = """{"type":"notice","body":{"kind":"refused","reason":"not_allowed"}}"""

    /** Waits until the native store used by model admission can read the agent's exact item. */
    private suspend fun AgentRelayGroup.awaitReceivedAgentItem(messageId: String): AppMessageRecordFfi {
        val kinds = listOf(AgentItemReader.ITEM_KIND)
        while (true) {
            val records = viewerRuntime.messages(viewer.label, group, 10u, kinds)
            val record = records.firstOrNull { it.messageIdHex == messageId }
            if (record != null) return record
            delay(100L)
        }
    }

    /** Creates disposable native runtimes and a real isolated MLS group for both relay scenarios. */
    private suspend fun withAgentGroup(
        groupName: String,
        run: suspend (AgentRelayGroup) -> Unit,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val root = context.cacheDir.resolve("agent-activity").apply { mkdirs() }
        val fixture = createTempDirectory(root.toPath()).toFile()
        try {
            LoopbackNostrRelay(advertisedMaxLimit = DEPLOYED_RELAY_LIMIT).use { relay ->
                val viewerRuntime = runtime(fixture, "viewer", relay)
                try {
                    val agentRuntime = runtime(fixture, "agent", relay)
                    try {
                        withTimeout(120_000L) {
                            viewerRuntime.start()
                            agentRuntime.start()
                            val relays = listOf(relay.url)
                            val viewer = viewerRuntime.createIdentity(relays, relays)
                            val agent = agentRuntime.createIdentity(relays, relays)
                            val created =
                                viewerRuntime.createGroup(viewer.label, groupName, listOf(agent.accountIdHex), null)
                            val group = created.requireCreatedGroupId()
                            awaitInvite(agentRuntime, agent.label, group)
                            val viewerStore = File(fixture, "viewer")
                            run(AgentRelayGroup(viewerRuntime, agentRuntime, viewer, agent, group, viewerStore))
                        }
                    } finally {
                        agentRuntime.shutdownAndClose()
                    }
                } finally {
                    viewerRuntime.shutdownAndClose()
                }
            }
        } finally {
            check(fixture.deleteRecursively())
        }
    }

    private class AgentRelayGroup(
        val viewerRuntime: Marmot,
        val agentRuntime: Marmot,
        val viewer: AccountSummaryFfi,
        val agent: AccountSummaryFfi,
        val group: String,
        val viewerStore: File,
    ) {
        /** Binds the production app state to the disposable viewer's native runtime. */
        fun newAppState(): WhiteNoiseAppState =
            WhiteNoiseAppState(
                context = InstrumentationRegistry.getInstrumentation().targetContext,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accounts = listOf(viewer),
                activeAccountRef = viewer.label,
                accountIdHexResolver = { viewer.accountIdHex },
                initialMarmotRuntime = AppMarmotRuntime(viewerStore.path, viewerRuntime),
            )
    }

    /** Retries accepting the group invite until it has arrived. */
    private suspend fun awaitInvite(
        native: Marmot,
        account: String,
        group: String,
    ) {
        while (true) {
            try {
                native.acceptGroupInvite(account, group)
                return
            } catch (_: MarmotKitException) {
                delay(150)
            }
        }
    }

    /** Waits for the activity window to list the row with [id]. */
    private suspend fun awaitTurn(
        window: ConversationTimelineSubscriptionHandle,
        id: String,
    ): TimelineMessage {
        while (true) {
            val page = checkNotNull(window.nextWindow())
            activityHistoryRows(page, emptySet()).firstOrNull { it.record.messageIdHex == id }?.let { return it }
        }
    }

    /** Waits for a new agent request, excluding the previous attempt when retrying. */
    private suspend fun awaitAgentRequest(
        native: Marmot,
        account: String,
        group: String,
        previous: String? = null,
    ): AppMessageRecordFfi {
        while (true) {
            native
                .messages(account, group, 10u, listOf(AgentItemReader.REQUEST_KIND))
                .firstOrNull { it.messageIdHex != previous }
                ?.let { return it }
            delay(150)
        }
    }

    /** Creates a MarmotKit runtime in its own directory that allows the loopback relay. */
    private suspend fun runtime(
        root: File,
        name: String,
        relay: LoopbackNostrRelay,
    ): Marmot =
        Marmot.newWithConfiguration(
            File(root, name).path,
            listOf(relay.url),
            MarmotOptions(
                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                deployment = marmotDeploymentWhiteNoise(),
            ),
        )

    private val turnTags =
        listOf(
            listOf("v", "1"),
            listOf("state", "running"),
            listOf("title", "Working"),
            listOf("harness", "codex"),
            listOf("item_id", "turn"),
            listOf("seq", "1"),
            listOf("fields", """{"type":"turn","body":{}}"""),
        )

    private companion object {
        // Without a published query limit MDK can hold a new member's live messages behind history it cannot prove.
        const val DEPLOYED_RELAY_LIMIT = 500
    }
}
