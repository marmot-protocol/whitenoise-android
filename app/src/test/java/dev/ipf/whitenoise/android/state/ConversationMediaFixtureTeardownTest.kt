package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fixtureScopes
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val release = CountDownLatch(1)
            try {
                val scopeCount = fixtureScopes(createdState(dispatcher)).size
                assertTrue("the app state must expose its scopes", scopeCount > 1)
                val teardowns =
                    List(scopeCount) { index ->
                        val state = createdState(dispatcher)
                        val started = CompletableDeferred<Unit>()
                        fixtureScopes(state)[index].launch {
                            withContext(Dispatchers.IO) {
                                started.complete(Unit)
                                release.await()
                            }
                        }
                        started.await()
                        launch { state.cancelAndJoinScopes() }
                    }
                runCurrent()
                teardowns.forEachIndexed { index, teardown ->
                    assertFalse("teardown skipped work in scope $index", teardown.isCompleted)
                }
                release.countDown()
                teardowns.joinAll()
            } finally {
                release.countDown()
                withContext(NonCancellable) { createdStates.forEach { it.cancelAndJoinScopes() } }
                Dispatchers.resetMain()
            }
        }

    /** Creates an app state that the test joins before resetting Main, even when an assertion fails. */
    private fun createdState(dispatcher: CoroutineDispatcher): WhiteNoiseAppState {
        val state = mediaSendReconciliationAppState(dispatcher)
        createdStates += state
        return state
    }
}
