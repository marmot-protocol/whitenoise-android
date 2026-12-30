package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fixtureScopes
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMediaFixtureTeardownTest {
    private val createdStates = mutableListOf<WhiteNoiseAppState>()

    /** The fixture waits for the detached observer after the controller and app-state roots have completed. */
    @Test
    fun teardownWaitsForSettingsObserverCancellation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val pausedJob = AtomicReference<Job>()
            val pendingCancellation = AtomicReference<Runnable>()
            Dispatchers.setMain(
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        val job = pausedJob.get()
                        if (job != null && job === context[Job]) {
                            check(pendingCancellation.compareAndSet(null, block))
                        } else {
                            dispatcher.dispatch(context, block)
                        }
                    }
                },
            )
            try {
                val state = mediaSendReconciliationAppState(dispatcher)
                val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
                try {
                    runCurrent()
                    pausedJob.set(state.ttsAutoReadWatcher)
                    val roots = (fixtureScopes(controller) + fixtureScopes(state)).map { it.coroutineContext.job }
                    val teardown = launch { finishMediaFixture(controller, state) }
                    roots.joinAll()
                    runCurrent()

                    assertTrue("observer cancellation must still be queued", pendingCancellation.get() != null)
                    assertFalse("teardown returned before the observer stopped", teardown.isCompleted)
                    pausedJob.set(null)
                    requireNotNull(pendingCancellation.getAndSet(null)).run()
                    teardown.join()
                    assertTrue(state.ttsAutoReadWatcher.isCompleted)
                } finally {
                    pausedJob.set(null)
                    pendingCancellation.getAndSet(null)?.run()
                    finishMediaFixture(controller, state)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Holds an IO read in one app-state scope at a time, so skipping any single scope fails the teardown. */
    @Test
    fun appStateTeardownWaitsForOffMainWorkInEachScope() =
        runTest {
            withCreatedStates { dispatcher ->
                val scopeCount = fixtureScopes(createdState(dispatcher)).size
                assertTrue("the app state must expose its scopes", scopeCount > 1)
                assertTeardownsWait(
                    dispatcher,
                    List(scopeCount) { index ->
                        HeldTeardown("scope $index", { fixtureScopes(it)[index] }) { it.appState.cancelAndJoinScopes() }
                    },
                )
            }
        }

    /**
     * The owners the state holds keep their own scopes. They are named here, so a teardown that forgets one fails
     * instead of shrinking the list it is checked against. A real voice-note owner also loads its drafts.
     */
    @Test
    fun everyTeardownWaitsForOffMainWorkInEachOwner() =
        runTest {
            val owners =
                mapOf<String, (WhiteNoiseAppState) -> Any>(
                    "attention" to { it.runtimeMirrors.attention },
                    "block list" to { it.runtimeMirrors.blocks },
                    "trusted fetch" to { it.runtimeMirrors.trustedFetch },
                    "voice notes" to { it.voiceNotes },
                    "network recovery" to { it.network },
                    "read-aloud history" to { it.readAloudOwner("ttsHistorySession").value },
                    "auto-read continuation" to { it.readAloudOwner("ttsAutoReadContinuation").value },
                    "stickers" to { it.stickersFor("another-account") },
                )
            val teardowns =
                mapOf<String, suspend (ConversationController) -> Unit>(
                    "app state" to { it.appState.cancelAndJoinScopes() },
                    "media" to { finishMediaFixture(it, it.appState) },
                    "conversation" to { clearAndAwaitConversationTestFixture(it) },
                )
            withCreatedStates { dispatcher ->
                assertTeardownsWait(
                    dispatcher,
                    owners.flatMap { (owner, find) ->
                        teardowns.map { (teardown, run) ->
                            HeldTeardown("$owner, $teardown teardown", { fixtureScopes(find(it)).single() }, run)
                        }
                    },
                )
            }
        }

    /** The download fixture pumps Main itself. The held read ends only once that pump runs, and must then finish. */
    @Test
    fun downloadTeardownDrainsVoiceNoteWork() =
        runTest {
            withCreatedStates { dispatcher ->
                val release = CountDownLatch(1)
                val fixture = MediaDownloadIntegrationFixture()
                try {
                    val scope = fixtureScopes(fixture.state.voiceNotes).single()
                    holdOffMain(scope, release)
                    launch(dispatcher) { release.countDown() }
                    fixture.closeAndDrain(dispatcher)
                    assertTrue("teardown skipped the voice-note scope", scope.coroutineContext.job.isCompleted)
                } finally {
                    release.countDown()
                    withContext(NonCancellable) { fixture.state.cancelAndJoinScopes() }
                }
            }
        }

    /** One scope to hold work in, and the teardown that must wait for it. */
    private class HeldTeardown(
        val name: String,
        val scope: (WhiteNoiseAppState) -> CoroutineScope,
        val teardown: suspend (ConversationController) -> Unit,
    )

    /** Installs a test Main for [exercise] and joins every created state before removing it, even on failure. */
    private suspend fun TestScope.withCreatedStates(exercise: suspend (TestDispatcher) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            exercise(dispatcher)
        } finally {
            joinScopesAndResetMain(*createdStates.toTypedArray())
        }
    }

    /** Runs every teardown while its scope holds an IO read, and reports all that returned early. */
    private suspend fun TestScope.assertTeardownsWait(
        dispatcher: CoroutineDispatcher,
        cases: List<HeldTeardown>,
    ) {
        val release = CountDownLatch(1)
        val controllers = mutableListOf<ConversationController>()
        try {
            val running =
                cases.map { case ->
                    val state = createdState(dispatcher)
                    val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
                    controllers += controller
                    val held = case.scope(state)
                    holdOffMain(held, release)
                    val teardown = launch { case.teardown(controller) }
                    runCurrent()
                    // Only the held read may keep a teardown busy, so one that skipped it has returned by now.
                    (state.ownedScopeJobs() - held.coroutineContext.job).joinAll()
                    case.name to teardown
                }
            runCurrent()
            assertEquals(
                "teardowns that skipped held work",
                emptyList<String>(),
                running.filter { (_, teardown) -> teardown.isCompleted }.map { (name, _) -> name },
            )
            release.countDown()
            running.forEach { (_, teardown) -> teardown.join() }
        } finally {
            release.countDown()
            withContext(NonCancellable) { controllers.forEach { finishMediaFixture(it, it.appState) } }
        }
    }

    /** Starts an IO read in [scope] that blocks its thread until [release], and returns once it is running. */
    private suspend fun holdOffMain(
        scope: CoroutineScope,
        release: CountDownLatch,
    ) {
        val started = CompletableDeferred<Unit>()
        scope.launch {
            withContext(Dispatchers.IO) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()
    }

    /** Creates an app state that the test joins before resetting Main, even when an assertion fails. */
    private fun createdState(dispatcher: CoroutineDispatcher): WhiteNoiseAppState {
        val state = mediaSendReconciliationAppState(dispatcher)
        createdStates += state
        return state
    }
}
