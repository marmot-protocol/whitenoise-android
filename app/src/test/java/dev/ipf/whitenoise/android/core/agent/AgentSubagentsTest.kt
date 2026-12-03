package dev.ipf.whitenoise.android.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The subagent bar's summary. */
class AgentSubagentsTest {
    private val start = 1_000_000uL

    /** Running and waiting subagents count as running; the first waiting thread opens, else the first running one. */
    @Test
    fun barCountsOpenSubagentsAndOpensTheThreadThatNeedsYou() {
        val tasks =
            listOf(
                task("a", AgentItemState.Running),
                task("b", AgentItemState.Waiting),
                task("c", AgentItemState.Done),
            )
        val withRequest = subagentBarState(tasks, listOf("b", "b"))
        assertEquals(SubagentBarState(2, 1, "b", null), withRequest)
        assertEquals("a", subagentBarState(tasks, emptyList())?.openTaskId)
    }

    /** A waiting thread whose task is not loaded still counts once as running and once as needing the viewer. */
    @Test
    fun barCountsEachWaitingThreadOnce() {
        val tasks = listOf(task("a", AgentItemState.Running))
        assertEquals(SubagentBarState(2, 1, "z", null), subagentBarState(tasks, listOf("z", "z")))
    }

    /** One running subagent names itself; several do not. */
    @Test
    fun barNamesOnlyASingleSubagent() {
        val one = subagentBarState(listOf(task("a", AgentItemState.Running)), emptyList())
        assertEquals("Update the tests", one?.singleDescription)
        val two =
            subagentBarState(
                listOf(task("a", AgentItemState.Running), task("b", AgentItemState.Running)),
                emptyList(),
            )
        assertNull(two?.singleDescription)
    }

    /** No open subagent and no waiting thread means no bar. */
    @Test
    fun noBarWithoutOpenSubagents() {
        assertNull(subagentBarState(listOf(task("c", AgentItemState.Done)), emptyList()))
    }

    private fun task(
        id: String,
        state: AgentItemState,
        @Suppress("UNUSED_PARAMETER") updatedAt: ULong = 0uL,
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
    )
}
