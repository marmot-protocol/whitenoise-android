package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentAnswerNamesTest {
    private val base = AgentRecordingFixtures.load("codex_approval_allowed", events = 3).last().record
    private val agent = "ab".repeat(32)
    private val first = SettledAnswer("row-a", agent, listOf("request-a"), "choice")
    private val second = SettledAnswer("row-b", agent, listOf("request-b"), "choice")

    /** Names already shown stay while the next snapshot read is held, and rows that left the answers drop at once. */
    @Test
    fun heldSecondReadKeepsTheNamesAlreadyShown() =
        runTest {
            val names = AgentAnswerNames()
            val requests = listOf(request(first, "person-a"), request(second, "person-b"))
            val opening = launch { names.follow(listOf(first), open = ::stream, read = { it.snapshot() }) }
            runCurrent()
            assertEquals(mapOf("row-a" to "person-a"), names.names)
            opening.cancelAndJoin()

            val held = CompletableDeferred<Unit>()
            val update =
                launch {
                    names.follow(listOf(first, second), open = { stream(requests) }) { stream ->
                        held.await()
                        stream.snapshot()
                    }
                }
            runCurrent()
            assertEquals(mapOf("row-a" to "person-a"), names.names)
            held.complete(Unit)
            runCurrent()
            assertEquals(mapOf("row-a" to "person-a", "row-b" to "person-b"), names.names)
            update.cancelAndJoin()

            names.follow(listOf(second), open = { error("A held read must not reopen") }) { error("unused") }
            assertEquals(mapOf("row-b" to "person-b"), names.names)
        }

    /** A cancelled snapshot read writes no names. */
    @Test
    fun cancelledReadWritesNothing() =
        runTest {
            val names = AgentAnswerNames()
            val held = CompletableDeferred<Unit>()
            val follow =
                launch {
                    names.follow(listOf(first), open = { stream(listOf(request(first, "person-a"))) }) { stream ->
                        held.await()
                        stream.snapshot()
                    }
                }
            runCurrent()
            follow.cancel()
            held.complete(Unit)
            follow.join()
            assertEquals(emptyMap<String, String>(), names.names)
        }

    /** A stream whose snapshot holds the first answer's request. */
    private fun stream(): ScriptedStream = stream(listOf(request(first, "person-a")))

    /** A stream that stays open with [records] as its snapshot. */
    private fun stream(records: List<AppMessageRecordFfi>) = ScriptedStream.create(eof = false) { records }

    /** A request from [sender] that answers [answer]'s row and agent with its action. */
    private fun request(
        answer: SettledAnswer,
        sender: String,
    ) = base.copy(
        messageIdHex = answer.requests.single(),
        sender = sender,
        invalidated = false,
        tags =
            listOf(
                MessageTagFfi(listOf("e", answer.rowId)),
                MessageTagFfi(listOf("p", answer.agent)),
                MessageTagFfi(listOf("details", """{"action":"${answer.action}"}""")),
            ),
    )
}
