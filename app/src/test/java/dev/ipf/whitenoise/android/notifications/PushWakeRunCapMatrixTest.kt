package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.content.Context
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkRequest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Every way a push-wake request can reach WorkManager's run cap (#6391). It drives the production worker contract,
 * push store and scheduler through a model of WorkManager's retry and append rules, from a request at each run with
 * and without a pending backoff, with the first enqueues rejected up to past the hand-off budget, and with every fetch
 * succeeding or failing. Two invariants hold in every combination: a pending episode with attempts left never ends
 * without a request unless the hand-off budget is spent, and the episode never makes more than its native attempts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PushWakeRunCapMatrixTest {
    private lateinit var store: PushTokenStore

    /** Starts each combination from an empty push store. */
    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("run-cap-matrix", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = PushTokenStore(prefs)
    }

    /** No combination strands a pending episode, loops without bound or exceeds the native attempt cap. */
    @Test
    fun noCombinationStrandsAnEpisodeOrExceedsTheAttemptCap() =
        runTest {
            val violations =
                allCases().flatMap { case ->
                    setUp()
                    Scenario(case).violations()
                }
            assertTrue(violations.joinToString("\n"), violations.isEmpty())
        }

    /**
     * A request on its last run finds a backoff still pending and WorkManager rejects its hand-off enqueue. The
     * episode still reaches its next attempt, with no further push.
     */
    @Test
    fun aLastRunWithABackoffAndARejectedEnqueueStillReachesItsNextAttempt() =
        runTest {
            val lastRun = PUSH_WAKE_MAX_ATTEMPTS - 1
            val scenario = Scenario(Case(lastRun, backoff = true, rejected = 1, fetchSucceeds = true))
            scenario.run()

            assertEquals("the rejected enqueue was never tried", 0, scenario.rejectionsLeft)
            assertEquals("the next attempt never ran", 1, scenario.fetches)
            assertFalse(store.pushWakeCatchUpPending())
        }

    /** One combination of the matrix. */
    private data class Case(
        val runs: Int,
        val backoff: Boolean,
        val rejected: Int,
        val fetchSucceeds: Boolean,
    )

    /** One request in WorkManager's model: its runs so far and when it may run next. */
    private class Request(
        var runs: Int,
        var readyAtMs: Long,
    )

    /**
     * One combination from its first run until WorkManager holds no request. WorkManager reruns a retried request after
     * its exponential backoff, appends a new request behind the one that enqueues it, and rejects the first
     * [Case.rejected] enqueues.
     */
    private inner class Scenario(
        private val case: Case,
    ) {
        var nowMs = START_MS
        var rejectionsLeft = case.rejected
        var fetches = 0
        private var workerSchedules = 0
        private val queue = ArrayDeque<Request>()
        private val initialAttempts = if (case.backoff) 1 else 0

        init {
            assertTrue(store.recordPendingPushWakeCatchUp())
            if (case.backoff) {
                assertTrue(store.claimPushWakeAttempt(nowMs) != null)
                assertTrue(store.deferPushWakeRetry(nowMs))
            }
            queue.addLast(Request(case.runs, nowMs))
        }

        /** Runs the combination, then a wake if the budget ran out, and lists every broken invariant. */
        suspend fun violations(): List<String> {
            val violations = mutableListOf<String>()
            run()
            if (owedWithAttemptsLeft() && store.pushWakeHandOffs() < PUSH_WAKE_MAX_HANDOFFS) {
                violations += "$case: pending with ${store.pushWakeAttempts()} attempts and no request"
            }
            if (owedWithAttemptsLeft()) {
                // The budget is spent, so the next wake must pick the episode up.
                rejectionsLeft = 0
                assertTrue(store.recordPendingPushWakeCatchUpAndAdmitEpisode(nowMs))
                assertTrue(schedule(caller = null))
                run()
            }
            when {
                initialAttempts + fetches > PUSH_WAKE_MAX_ATTEMPTS ->
                    violations += "$case: ${initialAttempts + fetches} native attempts"
                case.fetchSucceeds && store.pushWakeCatchUpPending() -> violations += "$case: never caught up"
                !case.fetchSucceeds && store.pushWakeAttempts() < PUSH_WAKE_MAX_ATTEMPTS ->
                    violations += "$case: ended after ${store.pushWakeAttempts()} attempts"
            }
            if (workerSchedules > MAX_WORKER_SCHEDULES) violations += "$case: $workerSchedules worker enqueues"
            return violations
        }

        /** Runs WorkManager's model until no request is left, failing on a run count no bounded design reaches. */
        suspend fun run() {
            var steps = 0
            while (queue.isNotEmpty()) {
                check(++steps <= STEP_LIMIT) { "$case: $steps runs without settling" }
                val request = queue.first()
                nowMs = maxOf(nowMs, request.readyAtMs)
                val result =
                    executePushWakeWork(
                        runAttemptCount = request.runs,
                        loadStore = { store },
                        recoveryAllowed = { true },
                        recover = { recover() },
                        schedule = { schedule(caller = request) },
                        nowMs = { nowMs },
                    )
                if (result == Result.retry()) {
                    request.runs++
                    request.readyAtMs = nowMs + backoffMs(request.runs)
                } else {
                    queue.removeFirst()
                    queue.firstOrNull()?.let { next -> next.readyAtMs = maxOf(next.readyAtMs, nowMs) }
                }
            }
        }

        /** Makes one native attempt as the recovery controller does: settles it, and throws when the fetch fails. */
        private fun recover() {
            if (store.reservePushWakeAttempt(nowMs) !is PushTokenStore.PushWakeAttemptReservation.Claimed) return
            fetches++
            if (case.fetchSucceeds) {
                assertTrue(store.completePushWakeAttempt())
                store.clearPendingPushWakeCatchUp()
            } else {
                assertTrue(store.deferPushWakeRetry(nowMs))
                throw IOException("relay unavailable")
            }
        }

        /** The production scheduler, whose enqueue appends to the model or is rejected while rejections are left. */
        private fun schedule(caller: Request?): Boolean {
            if (caller != null) workerSchedules++
            return PushWakeRecoveryScheduler.schedule(
                store = store,
                states = { queue.filter { it !== caller }.map { WorkInfo.State.ENQUEUED } },
                nowMs = { nowMs },
                enqueue = { delayMs ->
                    if (rejectionsLeft > 0) {
                        rejectionsLeft--
                        throw IllegalStateException("enqueue rejected")
                    }
                    queue.addLast(Request(0, nowMs + delayMs))
                },
            )
        }

        /** True while a wake is pending and the episode still has native attempts left. */
        private fun owedWithAttemptsLeft(): Boolean {
            val attemptsLeft = store.pushWakeAttempts() < PUSH_WAKE_MAX_ATTEMPTS
            return store.pushWakeCatchUpPending() && attemptsLeft
        }
    }

    private companion object {
        const val START_MS = 1_000_000L

        /** Each run before the cap, with and without a backoff, rejections up to past the budget, either fetch. */
        fun allCases(): List<Case> =
            (0 until PUSH_WAKE_MAX_ATTEMPTS).flatMap { runs ->
                listOf(false, true).flatMap { backoff ->
                    (0..PUSH_WAKE_MAX_HANDOFFS + 1).flatMap { rejected ->
                        listOf(true, false).map { fetchSucceeds -> Case(runs, backoff, rejected, fetchSucceeds) }
                    }
                }
            }

        /** More runs than any bounded combination needs: four attempts, their waits and every hand-off retry. */
        const val STEP_LIMIT = 64

        /** Worker enqueues allowed per episode: one budget for each settled attempt, the start and the wake. */
        const val MAX_WORKER_SCHEDULES = PUSH_WAKE_MAX_HANDOFFS * (PUSH_WAKE_MAX_ATTEMPTS + 2)

        /** WorkManager's exponential backoff before run [runs], as push-wake requests configure it. */
        fun backoffMs(runs: Int): Long {
            val exponentialMs = PUSH_WAKE_BACKOFF_MS shl (runs - 1).coerceIn(0, 20)
            return minOf(exponentialMs, WorkRequest.MAX_BACKOFF_MILLIS)
        }
    }
}
