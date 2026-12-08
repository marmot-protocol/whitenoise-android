package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.formal.ModelGraph
import dev.ipf.whitenoise.android.formal.assertFollowsModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays every transition of `formal/account-session/AccountSession.tla` against [AppAccountSessionCoordinator].
 * The model checker explored every interleaving of two account selections, or one selection and a sign-out with its
 * automatic successor, with failed preparation, a replaced runtime and every native answer order. This test drives
 * the real coordinator through every transition of the exported graph, which joins the points where all coroutines
 * are suspended, and compares the projected state at each of them. The sign-out caller is a copy of the order
 * `WhiteNoiseAppState.signOutActiveAccount` follows around the coordinator (see [ModelAccounts.signOut]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountSessionModelCoverageTest {
    @Test
    fun theCoordinatorFollowsEveryModelTransition() {
        val graph = ModelGraph.load(GRAPH_RESOURCE) { state -> ACTORS.all { state["pc.$it"] in SETTLED } }
        val runs = graph.replayEveryEdge { path -> replay(graph, path) }
        assertTrue("the graph is not trivial", runs > 100)
    }

    private fun replay(
        graph: ModelGraph,
        path: List<Int>,
    ) {
        val root = graph.state(graph.edges[path.first()].from)
        val world = ModelAccounts()
        val trace = mutableListOf("init $root")
        try {
            assertFollowsModel(root, world.project(root["scenario"] as String), trace, "the coordinator")
            for (index in path) {
                val edge = graph.edges[index]
                world.apply(edge.action, edge.parameter as String?)
                val expected = graph.state(edge.to)
                trace += "${edge.action}${edge.parameter?.let { "($it)" } ?: ""} -> $expected"
                assertFollowsModel(expected, world.project(root["scenario"] as String), trace, "the coordinator")
            }
        } finally {
            world.close()
        }
    }
}

private const val GRAPH_RESOURCE = "/formal/AccountSession.graph.json.gz"
private val ACTORS = listOf("e1", "e2", "so")
private val SETTLED = setOf("Idle", "Done")

/** One coroutine the model names: an explicit selection ("e1", "e2") or the sign-out and its successor ("so"). */
private class ModelActor(
    val name: String,
) {
    var target = "none"
    var job: Job? = null
    var myGen = 0L
    var prepRt = 0
    var effects = 0
    var projected = false
    var signedOutNatively = false
    var awaiting: String? = null
    var answer: CompletableDeferred<Boolean>? = null

    suspend fun await(call: String): Boolean {
        awaiting = call
        try {
            return CompletableDeferred<Boolean>().also { answer = it }.await()
        } finally {
            awaiting = null
            answer = null
        }
    }
}

/**
 * The accounts as the model sees them: "a" and "b", one runtime that can be replaced once, and the native and
 * platform calls as deferreds the replay answers. Each call is attributed to the coroutine that made it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class ModelAccounts : AppAccountSessionActivation {
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val coordinator =
        AppAccountSessionCoordinator(scope, dispatcher, { error("teardown is not modeled") }, this)
    private val actors = ACTORS.associateWith { ModelActor(it) }
    private var active: String? = "a"
    private val signedOut = sortedSetOf<String>()
    private var leaving: String? = null
    private var runtime = 0
    private var soRt = 0
    private var soGen = 0L
    private var stalePrepare = false
    private var stalePublish = false
    private var staleEffect = false
    private var successorOverride = false

    override val activeAccount: String? get() = active

    private suspend fun caller(): ModelActor {
        val name = checkNotNull(currentCoroutineContext()[CoroutineName]).name
        return actors.getValue(name)
    }

    private fun ModelActor.shouldActivate() = name != "so" || runtime == soRt

    private fun ModelActor.gone() = target in signedOut || target == leaving

    override suspend fun prepare(
        request: AccountSessionActivationRequest,
        generation: Long,
        switchingAccounts: Boolean,
    ): PreparedAccountSessionActivation? {
        val actor = caller()
        stalePrepare = stalePrepare || !coordinator.handoff.isCurrent(generation) || !request.shouldActivate()
        val ok = actor.await("Prepare")
        actor.prepRt = runtime
        if (!ok) return null
        signedOut -= request.label
        return PreparedAccountSessionActivation(runtime, StartupSelfProfilePresentation(null, emptyList()), null)
    }

    override suspend fun loadLocalProjection(
        request: AccountSessionActivationRequest,
        generation: Long,
        switchingAccounts: Boolean,
        restored: PreparedAccountSessionActivation,
    ): PreparedAccountSessionActivation {
        val actor = caller()
        actor.await("Projection")
        actor.projected = true
        return restored
    }

    override fun canPublish(
        label: String,
        runtime: Int,
    ): Boolean = label !in signedOut && runtime == this.runtime

    override suspend fun hidePreviousAccountShortcuts() {
        caller().await("Hide")
    }

    override suspend fun cancelOutgoingDeviceLink(label: String) = Unit

    override fun publish(
        label: String,
        generation: Long,
        switchingAccounts: Boolean,
        prepared: PreparedAccountSessionActivation,
    ) {
        val actor = actors.values.single { it.myGen == generation && it.target == label }
        stalePublish = stalePublish ||
            !coordinator.handoff.isCurrent(generation) ||
            actor.gone() ||
            prepared.runtimeGeneration != runtime ||
            !actor.shouldActivate()
        successorOverride = successorOverride ||
            (actor.name == "so" && actors.values.any { it.name != "so" && it.job != null && it.myGen > soGen })
        active = label
    }

    override suspend fun warmAccountProfile(label: String) = refresh()

    override suspend fun configurePrivacy() = refresh()

    override suspend fun refreshNotificationSettings() = refresh()

    override suspend fun reconcileNotificationDelivery(includeBackgroundAccountModes: Boolean) = refresh()

    override fun isInForeground(): Boolean = error("startup restoration is not modeled")

    private suspend fun refresh() {
        val actor = caller()
        actor.effects++
        staleEffect = staleEffect ||
            !coordinator.handoff.isCurrent(actor.myGen) ||
            actor.gone() ||
            active != actor.target ||
            actor.prepRt != runtime
        actor.await("Effect")
    }

    /**
     * `WhiteNoiseAppState.signOutActiveAccount` reduced to its order around the coordinator: capture the owner, take
     * the lifetime gate, recheck the owner, retire selections, sign out natively and clear the active account under
     * the gate, then hand automatic succession to the coordinator and refresh what it activated.
     */
    private suspend fun signOut(actor: ModelActor) {
        val requested = checkNotNull(active)
        val runtimeAtStart = runtime
        val epoch = coordinator.handoff.capture()
        soRt = runtimeAtStart
        val retired =
            coordinator.withLifetime {
                if (active != requested || runtime != runtimeAtStart || !coordinator.handoff.isCurrent(epoch)) {
                    return@withLifetime null
                }
                val generation = coordinator.retireSelectionsForSignOut()
                soGen = generation
                leaving = requested
                val ok = actor.await("SoNative")
                leaving = null
                actor.signedOutNatively = true
                if (!ok) return@withLifetime null
                signedOut += requested
                active = null
                generation
            } ?: return
        val receipt =
            coordinator.activateAfterSignOutIfCurrent(
                retired,
                AccountSessionActivationRequest(actor.target),
                beforePrepare = { generation -> route(actor, generation) },
                ownerIsCurrent = { runtime == runtimeAtStart },
            )
        receipt?.let { coordinator.refreshAfterSignOut(it) }
    }

    /**
     * The callers' `beforePrepare` (`routePendingAccountSetup`) with no account setup pending: it reads native setup
     * state, then stands down if a newer request replaced this one meanwhile.
     */
    private suspend fun route(
        actor: ModelActor,
        generation: Long,
    ): Boolean {
        actor.myGen = generation
        actor.await("Route")
        return coordinator.handoff.isCurrent(generation)
    }

    /** Applies one model action. Starts and answers run the coordinator to its next suspension. */
    fun apply(
        action: String,
        parameter: String?,
    ) {
        val (name, value) = parameter?.split(":")?.let { it[0] to it.getOrNull(1) } ?: (null to null)
        when (action) {
            "Select" -> {
                val actor = actors.getValue(checkNotNull(name))
                actor.target = checkNotNull(value)
                actor.job =
                    scope.launch(CoroutineName(actor.name)) {
                        coordinator.activate(
                            AccountSessionActivationRequest(actor.target),
                            awaitPostActivationWork = { actor.await("PostWork") },
                            beforePrepare = { generation -> route(actor, generation) },
                        )
                    }
            }
            "SignOut" -> {
                val actor = actors.getValue("so")
                actor.target = if (active == "a") "b" else "a"
                actor.job = scope.launch(CoroutineName("so")) { signOut(actor) }
            }
            "PrepareDone", "SignOutDone", "Answer" -> {
                val answer = checkNotNull(actors.getValue(checkNotNull(name)).answer)
                answer.complete(action == "Answer" || value == "true")
            }
            "ReplaceRuntime" -> return run { runtime = 1 }
            else -> error("unknown model action $action")
        }
        scheduler.runCurrent()
    }

    /** The model's variables as far as the coordinator and its adapters reveal them. */
    fun project(scenario: String): Map<String, Any> =
        buildMap {
            put("scenario", scenario)
            put("gen", coordinator.handoff.capture().toInt())
            put("active", active ?: "none")
            put("signedOut", signedOut.toList())
            put("leaving", leaving ?: "none")
            put("runtime", runtime)
            ACTORS.forEach { put("pc.$it", pc(actors.getValue(it))) }
            ACTORS.forEach { put("target.$it", actors.getValue(it).target) }
            ACTORS.forEach { put("myGen.$it", actors.getValue(it).myGen.toInt()) }
            ACTORS.forEach { put("effects.$it", actors.getValue(it).effects) }
            put("ghostStalePrepare", stalePrepare)
            put("ghostStalePublish", stalePublish)
            put("ghostStaleEffect", staleEffect)
            put("ghostSuccessorOverride", successorOverride)
        }

    // Where a coroutine is suspended: in the call it awaits, or else queued for the lifetime gate at its stage.
    private fun pc(actor: ModelActor): String {
        val job = actor.job
        return when {
            job == null -> "Idle"
            job.isCompleted -> {
                // The model has no cancellation or failure: an actor ends only by returning.
                check(!job.isCancelled) { "${actor.name} ended abnormally" }
                "Done"
            }
            actor.awaiting != null -> checkNotNull(actor.awaiting)
            actor.name == "so" && !actor.signedOutNatively -> "SoLock"
            actor.name == "so" && actor.myGen == 0L -> "SuccLock"
            actor.projected -> "LockPublish"
            else -> "LockRestore"
        }
    }

    fun close() = scope.cancel()
}
