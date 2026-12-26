package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.GROUP_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentModelPromptAdmissionTest {
    /** Send keeps an unconfirmed draft. Only a live subscription can take over the native lookup. */
    @Test
    fun onlyLiveObservationSkipsThePendingPromptLookup() =
        runTest {
            val reads = mutableListOf<String>()
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), countingNative(reads))
            val progress = AgentRequestProgress()
            val change =
                AgentModelChange(
                    AgentRequestTarget("row", "agent", isSession = true),
                    "session",
                    "model",
                    "token",
                    "request",
                    Long.MAX_VALUE,
                )
            progress.beginModelChange(change)
            progress.observeLiveSettlements {
                assertNull(app.admitAgentModelPrompt(progress, "alice", "group", listOf(change), false))
                assertEquals(emptyList<String>(), reads)
            }
            assertNull(app.admitAgentModelPrompt(progress, "alice", "group", listOf(change), false))
            assertEquals(listOf("messages", "timelineMessages"), reads)
        }

    /** A controller without a composed chat must recover pending replies even for a newly admitted choice. */
    @Test
    fun sendWithoutAChatObserverReadsPendingReplies() =
        runTest {
            val reads = mutableListOf<String>()
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), countingNative(reads))
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            try {
                val progress = AgentRequestProgress()
                val target = AgentRequestTarget("row", "agent", isSession = true)
                val change = AgentModelChange(target, "session", "model", "token", "request", Long.MAX_VALUE)
                progress.beginModelChange(change, answersUnaddressed = true)
                val refused = mutableListOf<AgentModelPromptChoices>()
                val prompt = ComposerAgentPrompt("prompt", onHeld = { refused += it })
                assertNull(app.prepareMountedAgentModelPrompt(controller, progress, prompt.text, false, prompt))
                assertEquals(listOf(AgentModelPromptChoices(emptySet(), listOf(change))), refused)
                assertEquals(listOf("messages", "timelineMessages"), reads)
            } finally {
                controller.onCleared()
            }
        }

    /** A released media send can finish its upload after the person dismisses its model choice. */
    @Test
    fun releasedMediaDoesNotPublishAfterItsModelIsDismissed() =
        runTest {
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), countingNative(mutableListOf()))
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            try {
                val progress = controller.retainedAgentRequestProgress()
                val target = AgentRequestTarget("row", "agent", isSession = true)
                val choice = AgentModelChange(target, "session", "model", "token")
                progress.beginModelChange(choice, answersUnaddressed = true)
                val retained = RetainedMediaUpload(emptyList(), "caption")
                retained.checksAgentModelBeforePublish = true
                retained.releasedModelChoices = AgentModelPromptChoices(emptySet(), listOf(choice))
                progress.finishModelPrompt(requireNotNull(progress.modelChange("agent")))

                val failure =
                    runCatchingCancellable {
                        controller.admitComposerMediaAgentPrompt("alice", retained) {
                            error("released a dismissed model")
                        }
                    }.exceptionOrNull()
                assertTrue("admission must refuse before publishing", failure is AgentModelPromptHeld)
            } finally {
                controller.onCleared()
            }
        }

    /** A dictation taken back at its handover leaves the chosen model for the next prompt (#5926). */
    @Test
    fun aTextTakenBackAtItsHandoverLeavesTheModelChoiceUnused() =
        runTest {
            val agent = AgentHistoryRows()
            val timeline = FakeAgentTimeline()
            timeline.records = listOf(agent.session("s", 1, "gpt-5.2-codex"))
            val native = countingNative(mutableListOf(), timeline::read)
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            try {
                val progress = controller.retainedAgentRequestProgress()
                val target = AgentRequestTarget(timeline.records.first().messageIdHex, agent.sender, isSession = true)
                val confirmed = AgentModelChangeStatus.Confirmed
                val choice = AgentModelChange(target, "s", "gpt-5.2-codex", "token", status = confirmed)
                progress.beginModelChange(choice, answersUnaddressed = true)
                var handovers = 0
                val refuse = {
                    handovers += 1
                    false
                }

                assertFalse(app.sendConversationText(controller, "prompt", claimHandover = refuse))

                assertEquals("the model was admitted before the text was taken back", 1, handovers)
                assertEquals("gpt-5.2-codex", progress.modelChange(agent.sender)?.value)
                assertEquals(0, controller.timeline.size)
            } finally {
                controller.onCleared()
            }
        }

    /** A model choice is checked against its session without an older page once the open chat knows it (#5947). */
    @Test
    fun aKnownSessionIsCheckedWithoutOlderPages() =
        runTest {
            val agent = AgentHistoryRows()
            val timeline = FakeAgentTimeline()
            timeline.records =
                listOf(agent.session("s", 1, "gpt-5.2-codex"), agent.turn("t", "s", 2)) +
                agent.messages(10_000, from = 3)
            val app =
                scriptedMediaSendAppState(
                    StandardTestDispatcher(testScheduler),
                    countingNative(mutableListOf(), timeline::read),
                )
            val history = app.retainedConversationStates.agentHistory("alice", GROUP_ID)
            history.streamOpened()
            val progress = AgentRequestProgress()

            /** Admits a prompt for [model], confirmed for the agent's session. */
            suspend fun admit(model: String): List<AgentModelChange>? {
                val target = AgentRequestTarget(timeline.records.first().messageIdHex, agent.sender, isSession = true)
                val change =
                    AgentModelChange(target, "s", model, "token-$model", status = AgentModelChangeStatus.Confirmed)
                progress.beginModelChange(change)
                return app.admitAgentModelPrompt(progress, "alice", GROUP_ID, listOf(change), false)
            }

            assertEquals(listOf("gpt-5.2-codex"), admit("gpt-5.2-codex")?.map { it.value })
            val older = timeline.olderPages()
            assertTrue("the first check searches the chat", older > 0)

            val changed = agent.session("s", 1, "gpt-5.3-codex", version = 2)
            timeline.records = listOf(changed) + timeline.records.drop(1)
            assertEquals(listOf("gpt-5.3-codex"), admit("gpt-5.3-codex")?.map { it.value })
            assertNull("the session no longer runs it", admit("gpt-5.2-codex"))
            assertEquals(older, timeline.olderPages())

            timeline.put(agent.session("s2", 9_900, "gpt-5.3-codex"), index = 9_900)
            assertNull("a stored session replaced it, still unannounced", admit("gpt-5.3-codex"))
            history.streamClosed()
        }

    /** Simulate a detached chat without a matching receipt, whose timeline is [timeline], empty by default. */
    private fun countingNative(
        reads: MutableList<String>,
        timeline: (TimelineMessageQueryFfi) -> TimelinePageFfi = { TimelinePageFfi(emptyList(), false, false) },
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "prompt-lookup"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "messages" -> emptyList<AppMessageRecordFfi>().also { reads.add(name) }
                "timelineMessages" -> timeline(args!![1] as TimelineMessageQueryFfi).also { reads.add(name) }
                else -> error("Unexpected call $name")
            }
        } as MarmotInterface
}
