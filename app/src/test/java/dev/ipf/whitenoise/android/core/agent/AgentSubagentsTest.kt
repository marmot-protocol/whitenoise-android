package dev.ipf.whitenoise.android.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The quiet-row rule and the subagent bar's summary. */
class AgentSubagentsTest {
    private val start = 1_000_000uL

    /** A running row with no edit for 30 minutes reports the time of its last edit. */
    @Test
    fun quietAfterThirtyMinutesWithoutAnEdit() {
        val task = task("t", AgentItemState.Running, updatedAt = start)
        assertNull(task.quietSince(start + SUBAGENT_QUIET_SECONDS - 1uL))
        assertEquals(start, task.quietSince(start + SUBAGENT_QUIET_SECONDS))
    }

    /** Waiting, finished, unknown-time and non-subagent rows are never quiet. */
    @Test
    fun onlyARunningSubagentWithAKnownTimeCanBeQuiet() {
        val late = start + SUBAGENT_QUIET_SECONDS * 4uL
        assertNull(task("w", AgentItemState.Waiting, updatedAt = start).quietSince(late))
        assertNull(task("d", AgentItemState.Done, updatedAt = start).quietSince(late))
        assertNull(task("u", AgentItemState.Running, updatedAt = 0uL).quietSince(late))
        assertNull(task("b", AgentItemState.Running, updatedAt = start, kind = "background").quietSince(late))
    }

    /** Running and waiting subagents count as running; the first waiting thread opens, else the first running one. */
    @Test
    fun barCountsOpenSubagentsAndOpensTheThreadThatNeedsYou() {
        val tasks =
            listOf(
                task("a", AgentItemState.Running, updatedAt = start),
                task("b", AgentItemState.Waiting, updatedAt = start),
                task("c", AgentItemState.Done, updatedAt = start),
            )
        val withRequest = subagentBarState(tasks, listOf("b", "b"), start)
        assertEquals(SubagentBarState(2, 2, "b", null, null), withRequest)
        assertEquals("a", subagentBarState(tasks, emptyList(), start)?.openTaskId)
    }

    /** One running subagent names itself; the quietest running one sets the quiet time. */
    @Test
    fun barNamesTheOnlySubagentAndReportsTheQuietestTime() {
        val one = subagentBarState(listOf(task("a", AgentItemState.Running, updatedAt = start)), emptyList(), start)
        assertEquals("Update the tests", one?.singleDescription)
        val late = start + SUBAGENT_QUIET_SECONDS
        val two =
            subagentBarState(
                listOf(
                    task("a", AgentItemState.Running, updatedAt = start),
                    task("b", AgentItemState.Running, updatedAt = start + 60uL),
                ),
                emptyList(),
                late,
            )
        assertEquals(start, two?.quietSince)
        assertNull(two?.singleDescription)
    }

    /** No open subagent and no waiting thread means no bar. */
    @Test
    fun noBarWithoutOpenSubagents() {
        assertNull(subagentBarState(listOf(task("c", AgentItemState.Done, updatedAt = start)), emptyList(), start))
    }

    private fun task(
        id: String,
        state: AgentItemState,
        updatedAt: ULong,
        kind: String = "subagent",
    ) = AgentItem(
        rowId = id,
        agentPubkeyHex = "c0de",
        version = 1,
        state = state,
        title = "",
        text = "",
        itemId = id,
        session = "s",
        turn = null,
        body = AgentItemBody.Task("Update the tests", kind),
        updatedAt = updatedAt,
    )
}
