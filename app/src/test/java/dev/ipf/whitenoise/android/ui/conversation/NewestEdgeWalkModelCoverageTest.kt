package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.formal.ModelGraph
import dev.ipf.whitenoise.android.formal.assertFollowsModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays every transition of `formal/conversation-window/NewestEdgeWalk.tla` against [walkToNewestEdge] and
 * [returnToLatestUnderGuard], with a real [Mutex] as the window guard. The model checker explored every interleaving
 * of the walk with pages started elsewhere, new messages, unanswered returns and a reader taking over. This test
 * replays every transition of the exported graph, which joins the points where the walk is suspended, through a
 * shortest prefix and continuation, and compares the projected state at each of those points. A change to
 * the walk the model does not describe fails here; a change to the model regenerates the graph (see the README).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewestEdgeWalkModelCoverageTest {
    @Test
    fun theWalkFollowsEveryModelTransition() {
        val graph = ModelGraph.load(GRAPH_RESOURCE) { state -> state["pc"] == "Done" }
        assertEquals(
            "the model's BusyWaits must be the walk's",
            CONVERSATION_TAIL_BUSY_WAITS,
            graph.constants.getInt("BusyWaits"),
        )
        val runs = graph.replayEveryEdge { path -> replay(graph, path) }
        assertTrue("the graph is not trivial", runs > 100)
    }

    /** The walk re-reads hasMoreAfter() itself, so the replay alone would not notice this result going wrong. */
    @Test
    fun theGuardedReturnReportsTheEdgeOnlyWhenNoNewerPageRemains() =
        runTest {
            val guard = Mutex()
            var asked = 0
            val returnOn: suspend () -> Boolean = {
                asked++
                true
            }
            assertTrue(returnToLatestUnderGuard(guard, { true }, { false }, returnOn))
            assertFalse(returnToLatestUnderGuard(guard, { true }, { true }, returnOn))
            assertEquals(2, asked)
            assertFalse(returnToLatestUnderGuard(guard, { false }, { true }, returnOn))
            assertEquals("an unwanted return does not ask MDK", 2, asked)
            assertFalse("the guard is released", guard.isLocked)
        }

    private fun replay(
        graph: ModelGraph,
        path: List<Int>,
    ) {
        val root = graph.edges[path.first()].from
        val window = ModelWindow(graph.state(root).getValue("distance") as Int, graph.constants.getInt("MaxDistance"))
        val trace = mutableListOf("init ${graph.state(root)}")
        try {
            assertFollowsModel(graph.state(root), window.project(), trace, "walk")
            for (index in path) {
                val edge = graph.edges[index]
                window.apply(edge.action, edge.parameter)
                trace += "${edge.action}${edge.parameter?.let { "($it)" } ?: ""} -> ${graph.state(edge.to)}"
                assertFollowsModel(graph.state(edge.to), window.project(), trace, "walk")
            }
        } finally {
            window.close()
        }
    }
}

private const val GRAPH_RESOURCE = "/formal/NewestEdgeWalk.graph.json.gz"

/**
 * The conversation's paging and window as the model sees them. Pages mirror `loadNewerPageInternal` and
 * `awaitPageInFlight` in `state/ConversationTimelinePaging.kt`: no page at the newest edge or while one is in flight,
 * and every page and return runs under the one window guard. MDK's answers are deferreds the replay completes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class ModelWindow(
    private var distance: Int,
    private val maxDistance: Int,
) : NewestEdgePaging {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())
    private val guard = Mutex()
    private var walk: Deferred<Boolean>? = null
    private var latest = false
    private var wanted = true
    private var page = "none"
    private var walkPage: CompletableDeferred<Boolean>? = null
    private var walkReturn: CompletableDeferred<Boolean>? = null
    private var foreignLanding: CompletableDeferred<Unit>? = null
    private var awaited: CompletableDeferred<Unit>? = null
    private var foreignHoldsGuard = false
    private var foreignQueued = false
    private var pagedAfterTakeover = false
    private var returnedAfterTakeover = false
    private var waitedAfterTakeover = false

    override val hasMoreAfter: Boolean get() = distance > 0

    override suspend fun loadNewerPage(): Boolean {
        if (distance == 0 || page != "none") return false
        page = "walk"
        pagedAfterTakeover = pagedAfterTakeover || !wanted
        try {
            return guard.withLock { CompletableDeferred<Boolean>().also { walkPage = it }.await() }
        } finally {
            walkPage = null
            page = "none"
        }
    }

    override suspend fun returnToLatest(stillWanted: () -> Boolean): Boolean =
        returnToLatestUnderGuard(guard, stillWanted, hasMoreAfter = { hasMoreAfter }) {
            returnedAfterTakeover = returnedAfterTakeover || !wanted
            try {
                CompletableDeferred<Boolean>().also { walkReturn = it }.await()
            } finally {
                walkReturn = null
            }
        }

    override suspend fun awaitPageInFlight(): Boolean {
        val landing = foreignLanding ?: return false
        waitedAfterTakeover = waitedAfterTakeover || !wanted
        awaited = landing
        try {
            landing.await()
        } finally {
            awaited = null
        }
        return true
    }

    /** Applies one model action. Completions run the walk to its next suspension; others only change the world. */
    fun apply(
        action: String,
        parameter: Any?,
    ) {
        when (action) {
            "Tap" -> walk = scope.async { walkToNewestEdge(this@ModelWindow, stillWanted = { wanted }) }
            "ReturnOk" -> {
                distance = 0
                latest = true
                checkNotNull(walkReturn).complete(true)
            }
            "ReturnFail" -> checkNotNull(walkReturn).complete(false)
            "WalkPageDone" -> {
                if (parameter == true) distance -= 1
                checkNotNull(walkPage).complete(parameter == true)
            }
            "Resume" -> Unit
            else -> return changeWorld(action, parameter)
        }
        scheduler.runCurrent()
    }

    // Events from outside the walk. A coroutine they wake is only dispatched; the model's Resume runs it.
    private fun changeWorld(
        action: String,
        parameter: Any?,
    ) {
        when (action) {
            "ForeignBegin" -> beginForeignPage()
            "ForeignDone" -> {
                distance = parameter as Int
                latest = latest && distance == 0
                page = "none"
                foreignHoldsGuard = false
                guard.unlock()
                checkNotNull(foreignLanding).also { foreignLanding = null }.complete(Unit)
            }
            "NewMessage" -> distance = if (latest) 0 else minOf(distance + 1, maxDistance)
            "Takeover" -> wanted = false
            else -> error("unknown model action $action")
        }
    }

    // Another page (prefetch, reader paging) marks itself in flight, then takes or queues on the guard.
    private fun beginForeignPage() {
        page = "foreign"
        foreignLanding = CompletableDeferred()
        if (guard.tryLock()) {
            foreignHoldsGuard = true
        } else {
            foreignQueued = true
            scope.launch(start = UNDISPATCHED) {
                guard.lock()
                foreignQueued = false
                foreignHoldsGuard = true
            }
        }
    }

    /** The model's variables as far as the walk and its world reveal them. */
    fun project(): Map<String, Any> {
        val pc = pc()
        val holder = holder(pc)
        return mapOf(
            "pc" to pc,
            "distance" to distance,
            "latest" to latest,
            "page" to page,
            "guard" to if ((holder != "free") == guard.isLocked) holder else "inconsistent with the mutex",
            "waiter" to waiter(pc),
            "wanted" to wanted,
            "result" to (walk?.takeIf { it.isCompleted }?.getCompleted() == true),
            "ghostPageAfterTakeover" to pagedAfterTakeover,
            "ghostReturnAfterTakeover" to returnedAfterTakeover,
            "ghostWaitAfterTakeover" to waitedAfterTakeover,
        )
    }

    // Where the walk is suspended, read from the call it is suspended in.
    private fun pc(): String {
        val walk = walk
        val awaited = awaited
        return when {
            walk == null -> "Idle"
            walk.isCompleted -> "Done"
            walkReturn != null -> "ReturnFfi"
            walkPage != null -> "PageFfi"
            awaited != null -> if (awaited.isCompleted) "AwaitWake" else "AwaitWait"
            page == "walk" -> "PageWait"
            foreignHoldsGuard -> "ReturnWait"
            guard.isLocked -> "ReturnWake"
            else -> "suspended elsewhere"
        }
    }

    private fun holder(pc: String): String =
        when {
            foreignHoldsGuard -> "foreign"
            walkPage != null -> "walkPage"
            pc == "ReturnFfi" || pc == "ReturnWake" -> "walkReturn"
            else -> "free"
        }

    private fun waiter(pc: String): String =
        when {
            foreignQueued -> "foreign"
            pc == "ReturnWait" -> "walkReturn"
            pc == "PageWait" -> "walkPage"
            else -> "none"
        }

    fun close() = scope.cancel()
}
