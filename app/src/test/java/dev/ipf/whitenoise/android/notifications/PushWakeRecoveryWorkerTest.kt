package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.content.Context
import androidx.work.ListenableWorker.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Tests actual worker policy with controlled runtime and durable scheduling boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PushWakeRecoveryWorkerTest {
    private lateinit var store: PushTokenStore
    private var allowed = true
    private var runs = 0
    private var schedules = 0

    /** Clears only fixture bookkeeping before each worker invocation. */
    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("worker-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = PushTokenStore(prefs)
    }

    /** Idle workers never construct the runtime or touch the network. */
    @Test
    fun noPendingWorkDoesNotBootstrap() =
        runTest {
            allowed = false
            val result =
                executePushWakeWork(
                    runAttemptCount = 0,
                    loadStore = { store },
                    recoveryAllowed = { error("idle bootstrap") },
                    recover = { error("idle native") },
                    schedule = { error("idle schedule") },
                )
            assertEquals(Result.success(), result)
        }

    /** Suppressed recovery preserves its generation without spending the finite budget. */
    @Test
    fun destructiveBoundaryWaitsForLifecycle() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            allowed = false
            assertEquals(Result.success(), execute { runs++ })
            assertEquals(0, runs)
            assertEquals(0, store.pushWakeAttempts())
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** Quiet success acknowledges once and never retries merely because no notification was posted. */
    @Test
    fun quietSuccessHasNoSuccessor() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            val result = execute { store.clearPendingPushWakeCatchUp(store.pendingPushWakeCatchUpGeneration()) }
            assertEquals(Result.success(), result)
            assertEquals(0, schedules)
        }

    /** A wake after acknowledgement but before doWork returns is durably handed to a successor. */
    @Test
    fun completionBoundaryWakeGetsSuccessor() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            assertEquals(
                Result.success(),
                execute {
                    store.clearPendingPushWakeCatchUp(store.pendingPushWakeCatchUpGeneration())
                    store.recordPendingPushWakeCatchUp()
                },
            )
            assertEquals(1, schedules)
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** A worker that finds an owed reopen before the cooldown ends hands off to one successor without native work. */
    @Test
    fun owedReopenFoundDuringTheCooldownHandsOffWithoutNativeWork() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            repeat(PUSH_WAKE_MAX_ATTEMPTS) { assertTrue(store.claimPushWakeAttempt(500L) != null) }
            assertTrue(store.admitPushWakeEpisode(900L))

            assertEquals(Result.success(), execute { runs++ })
            assertEquals(1, schedules)
            assertEquals(
                Result.retry(),
                executePushWakeWork(0, { store }, { allowed }, { runs++ }, { false }, { 1_000L }),
            )

            assertEquals(0, runs)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            assertTrue(store.pushWakeReopenRequested())
        }

    /** A failed attempt that spends the budget parks rather than retrying, and hands on a reopen a wake owed. */
    @Test
    fun failedFinalAttemptParksInsteadOfRetrying() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            repeat(PUSH_WAKE_MAX_ATTEMPTS - 1) { assertTrue(store.claimPushWakeAttempt(500L) != null) }

            val result =
                execute {
                    assertTrue(store.claimPushWakeAttempt(1_000L) != null)
                    assertTrue(store.admitPushWakeEpisode(1_000L))
                    throw IOException("relay unavailable")
                }

            assertEquals(Result.success(), result)
            assertEquals(1, schedules)
            assertTrue(store.pushWakeReopenRequested())
        }

    /**
     * A backoff left by a failed attempt waits within the request while it has a run left. On its last run, which the
     * run cap would end without reading the store, the episode's remaining attempts go to a fresh request, whether the
     * run found the backoff waiting or its own attempt failed and threw.
     */
    @Test
    fun aBackoffOnTheLastRunGoesToAFreshRequest() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            assertTrue(store.claimPushWakeAttempt(900L) != null)
            assertTrue(store.deferPushWakeRetry(900L))

            assertEquals(Result.retry(), execute(PUSH_WAKE_MAX_ATTEMPTS - 2) { runs++ })
            assertEquals(Result.success(), execute(PUSH_WAKE_MAX_ATTEMPTS - 1) { runs++ })
            assertEquals(0, runs)
            assertEquals(1, schedules)

            store.recordPendingPushWakeCatchUp()
            val thrown =
                executePushWakeWork(PUSH_WAKE_MAX_ATTEMPTS - 1, { store }, { allowed }, {
                    assertTrue(store.claimPushWakeAttempt(40_000L) != null)
                    assertTrue(store.deferPushWakeRetry(40_000L))
                    throw IOException("relay unavailable")
                }, {
                    schedules++
                    true
                }, { 40_000L })

            assertEquals(Result.success(), thrown)
            assertEquals(2, schedules)
            assertEquals(2, store.pushWakeAttempts())
        }

    /**
     * Failures before any attempt retry within each request, and each run cap hands the pending episode on, but every
     * hand-off spends the persisted budget, so the chain stops after [PUSH_WAKE_MAX_HANDOFFS] fresh requests and leaves
     * the episode pending for the next external edge.
     */
    @Test
    fun bootstrapAndStorageErrorsCannotAppendForever() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            repeat(PUSH_WAKE_MAX_HANDOFFS + 1) {
                repeat(PUSH_WAKE_MAX_ATTEMPTS) { attempt ->
                    assertEquals(Result.retry(), execute(attempt) { error("failure") })
                }
                assertEquals(Result.success(), execute(PUSH_WAKE_MAX_ATTEMPTS) { error("must not run") })
            }
            assertEquals(PUSH_WAKE_MAX_HANDOFFS, schedules)
            assertEquals(0, store.pushWakeAttempts())
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** Cold AppState construction participates in the same finite retry boundary as native recovery. */
    @Test
    fun coldRuntimeInitializationFailureRetriesAndPreservesGeneration() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            val generation = store.pendingPushWakeCatchUpGeneration()
            val result =
                executePushWakeWork(
                    runAttemptCount = 0,
                    loadStore = { store },
                    recoveryAllowed = { throw IOException("runtime construction temporarily unavailable") },
                    recover = { error("must not reach native recovery") },
                    schedule = { error("the current worker owns this retry") },
                )

            assertEquals(Result.retry(), result)
            assertEquals(generation, store.pendingPushWakeCatchUpGeneration())
            assertEquals(0, schedules)
        }

    /** Store construction failures retry the same WorkSpec four times, then end it at the run cap without appending. */
    @Test
    fun storeInitializationFailureHasIndependentFiniteBound() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            val generation = store.pendingPushWakeCatchUpGeneration()
            repeat(PUSH_WAKE_MAX_ATTEMPTS) { attempt ->
                assertEquals(
                    Result.retry(),
                    executePushWakeWork(
                        runAttemptCount = attempt,
                        loadStore = { throw IOException("keystore temporarily unavailable") },
                        recoveryAllowed = { error("must not evaluate eligibility") },
                        recover = { error("must not reach native recovery") },
                        schedule = { error("must not append a successor") },
                    ),
                )
            }
            assertEquals(
                Result.success(),
                executePushWakeWork(
                    runAttemptCount = PUSH_WAKE_MAX_ATTEMPTS,
                    loadStore = { throw IOException("keystore still unavailable") },
                    recoveryAllowed = { error("exhaustion must not evaluate eligibility") },
                    recover = { error("exhaustion must not recover") },
                    schedule = { error("exhaustion must not append") },
                ),
            )
            assertEquals(generation, store.pendingPushWakeCatchUpGeneration())
            assertEquals(0, schedules)
        }

    /** Fatal VM errors are never converted into an ordinary background retry. */
    @Test(expected = AssertionError::class)
    fun fatalInitializationErrorPropagates() =
        runTest {
            executePushWakeWork(
                runAttemptCount = 0,
                loadStore = { throw AssertionError("fatal") },
                recoveryAllowed = { true },
                recover = { },
                schedule = { true },
            )
            Unit
        }

    /** Cancellation is returned to WorkManager, never turned into success or another retry owner. */
    @Test(expected = CancellationException::class)
    fun cancellationPropagates() =
        runTest {
            store.recordPendingPushWakeCatchUp()
            execute { throw CancellationException("cancelled") }
            Unit
        }

    /** Invokes the production worker contract with one owned native operation. */
    private suspend fun execute(
        attempt: Int = 0,
        recover: suspend () -> Unit,
    ): Result =
        executePushWakeWork(attempt, { store }, { allowed }, recover, {
            schedules++
            true
        }, { 1_000L })
}
