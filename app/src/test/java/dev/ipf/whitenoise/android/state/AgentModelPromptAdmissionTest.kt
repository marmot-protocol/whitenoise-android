package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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

    /** Simulate a detached chat without a matching receipt or an open session. */
    private fun countingNative(reads: MutableList<String>): MarmotInterface =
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
                "timelineMessages" -> TimelinePageFfi(emptyList(), false, false).also { reads.add(name) }
                else -> error("Unexpected call $name")
            }
        } as MarmotInterface
}
