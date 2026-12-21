package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentStopTargetCoverageTest {
    /** A press or retry from an older row can send only while the same worker's exact turn is open. */
    @Test
    fun stopChecksTheDisplayedSessionAndTurnBeforePublishing() =
        runTest {
            val (session, turn) = AgentRecordingFixtures.load("codex_approval_allowed", events = 3)
            val shown = requireNotNull(AgentItemReader.read(turn.record, turn.projected))
            val sessionRow = requireNotNull(session.projected)
            val turnRow = requireNotNull(turn.projected)
            val sessionItem = requireNotNull(sessionRow.agentItem)
            val turnItem = requireNotNull(turnRow.agentItem)
            val anotherSession = sessionItem.copy(session = "another-session")
            val newerRows =
                listOf(
                    turnRow.copy(messageIdHex = "subagent-task", agentItem = turnItem.copy(itemType = "task")),
                    sessionRow.copy(messageIdHex = "another-session-row", agentItem = anotherSession),
                    turnRow.copy(
                        messageIdHex = "another-turn-row",
                        agentItem = turnItem.copy(session = anotherSession.session, turn = "another-turn"),
                    ),
                )
            var rows = listOf(sessionRow, turnRow) + newerRows
            val published = mutableListOf<List<List<String>>>()
            val native = stopNative(shown.agentPubkeyHex, published) { rows }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            val stop = AgentRequest.Interrupt(words = "Stop")
            try {
                controller.retryMembers()
                assertTrue("the fixture must permit sends", controller.canSendMessages)
                val otherSessionCanKeepRunning = controller.sendAgentRequest(shown, stop, "initial")
                assertEquals(app.toast?.diagnosticReport, "accepted", otherSessionCanKeepRunning?.eventId)
                rows = listOf(turnRow)
                val turnWithoutSessionRow = controller.sendAgentRequest(shown, stop, "no-session-row")
                assertEquals(app.toast?.diagnosticReport, "accepted", turnWithoutSessionRow?.eventId)
                rows = listOf(turnRow.copy(agentItem = turnItem.copy(session = null)))
                val untagged = shown.copy(session = null)
                val turnWithoutSessionTag = controller.sendAgentRequest(untagged, stop, "no-session-tag")
                assertEquals(app.toast?.diagnosticReport, "accepted", turnWithoutSessionTag?.eventId)
                val wrongRows =
                    listOf(
                        listOf(sessionRow, turnRow.copy(messageIdHex = "new-turn")),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(turn = "different-turn"))),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(state = AgentItemStateFfi.DONE))),
                        listOf(sessionRow.copy(agentItem = sessionItem.copy(state = AgentItemStateFfi.DONE)), turnRow),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(turn = null))),
                    )
                for ((index, replacement) in wrongRows.withIndex()) {
                    rows = replacement + newerRows
                    assertNull(controller.sendAgentRequest(shown, stop, "retry-$index"))
                }
                assertEquals(3, published.size)
                for (tags in published) {
                    assertEquals(listOf("p", shown.agentPubkeyHex), tags.first { it.first() == "p" })
                    assertEquals(listOf("e", shown.rowId), tags.first { it.first() == "e" })
                }
            } finally {
                controller.onCleared()
            }
        }

    private fun stopNative(
        agent: String,
        published: MutableList<List<List<String>>>,
        rows: () -> List<TimelineMessageRecordFfi>,
    ): MarmotInterface {
        val boundary =
            nativeBoundary { name, args ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> emptyList<AppMessageRecordFfi>()
                    "timelineMessages" -> {
                        val query = args[1] as TimelineMessageQueryFfi
                        assertEquals(agent, query.sender)
                        TimelinePageFfi(rows(), false, false)
                    }
                    else -> error("Unexpected call $name")
                }
            }
        return object : MarmotInterface by boundary {
            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                published += tags
                return LocalSendAcceptanceFfi(clientToken, "accepted")
            }
        }
    }
}
