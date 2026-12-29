package dev.ipf.whitenoise.android.notifications

import android.app.Application
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A wake, unlock or network return during the four-minute exhausted cooldown reopens one episode when the cooldown
 * ends, and that episode runs a real native catch-up (#6391). Spent work with no such edge stays parked, so a failing
 * device never re-arms itself. Runs the real WorkManager database, scheduler, worker contract, recovery controller
 * and encrypted push store, with a controllable wall clock and a counting native catch-up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushWakeExhaustedCooldownCoverageTest : PushWakeCooldownTestHarness() {
    /** Wakes during the cooldown queue one successor, timed for its end, that runs one real catch-up then. */
    @Test
    fun wakesDuringTheCooldownRunOneCatchUpWhenItEnds() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            for (beforeEnd in listOf(200_000L, 150_000L, 100_000L)) {
                clock.set(cooldownEndsAt - beforeEnd)
                assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            }

            val queued = unfinished().single()
            assertEquals(WorkInfo.State.ENQUEUED, queued.state)
            assertEquals(200_000L, queued.initialDelayMillis)
            assertEquals(0, nativeCatchUps.get())

            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /** An unlock or network return during the cooldown reopens one episode when it ends, as a wake does. */
    @Test
    fun lifecycleEdgeDuringTheCooldownRunsOneCatchUpWhenItEnds() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            clock.set(cooldownEndsAt - 60_000L)

            controller.resumePushWakeEpisodeFromLifecycle()
            // The edge schedules durable work before its independent drain starts the runtime.
            awaitCondition { runtimeStarts.get() == 1 && !controller.isDrainActive() }

            assertEquals(60_000L, unfinished().single().initialDelayMillis)
            assertEquals(0, nativeCatchUps.get())

            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Spent work with no external edge during its cooldown stays parked: internal scheduling during and after the
     * cooldown (app start, service stop) queues nothing, and a stray worker run after it does no native work.
     */
    @Test
    fun spentWorkWithoutAnEdgeDuringTheCooldownStaysParked() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            clock.set(cooldownEndsAt - 10_000L)
            assertTrue(schedule())
            assertTrue(unfinished().isEmpty())

            clock.set(cooldownEndsAt)
            assertTrue(schedule())
            assertTrue(unfinished().isEmpty())
            enqueueStrayWorker()
            runDueWorkAndSettle()

            assertEquals(0, nativeCatchUps.get())
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            assertTrue(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: the final attempt reserves the last unit and pre-sets the cooldown, a wake lands while its native
     * call is held, then that call fails. The wake's successor starts when the attempt ends, hands off to one successor
     * timed for the cooldown, and that one catches up once the cooldown ends.
     */
    @Test
    fun wakeDuringAFailingFinalAttemptRunsOneCatchUpAfterTheCooldown() =
        runBlocking {
            holdFinalAttempt(failing = true)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.Normal))
            assertEquals(WorkInfo.State.BLOCKED, unfinished().single { it.state != WorkInfo.State.RUNNING }.state)

            releaseNative.countDown()
            awaitCondition {
                unfinished().none { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
            }
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())
            assertTrue(cooldownEndsAt > clock.get())
            runDueWorkAndSettle(initialDelayMet = false)
            assertEquals(1, nativeCatchUps.get())

            val timed = unfinished().single()
            assertEquals(cooldownEndsAt - clock.get(), timed.initialDelayMillis)

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(2, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: a wake lands while the final attempt's native call is held, then that call succeeds. The newer
     * wake's catch-up starts as soon as the attempt ends, without waiting out the cooldown the attempt pre-set.
     */
    @Test
    fun wakeDuringASucceedingFinalAttemptCatchesUpAtOnce() =
        runBlocking {
            holdFinalAttempt(failing = false)
            coordinator().receive(PushWakePriority.Normal)

            releaseNative.countDown()
            awaitCondition { unfinished().none { it.state == WorkInfo.State.RUNNING } }
            assertEquals(0L, unfinished().single().initialDelayMillis)
            runDueWorkAndSettle(initialDelayMet = false)

            assertEquals(2, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: the final attempt runs outside WorkManager (the service or the app owns it), a wake during it
     * queues a successor timed for the cooldown, then that attempt succeeds. The next wake pulls the queued successor
     * forward, so neither wake waits out the cooldown the attempt pre-set.
     */
    @Test
    fun successOutsideWorkManagerPullsTheCooldownSuccessorForward() =
        runBlocking {
            failAllButTheFinalAttempt()
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(COOLDOWN_MS, unfinished().single().initialDelayMillis)

            assertTrue(store.completePushWakeAttempt())
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.Normal))
            assertEquals(0L, unfinished().single().initialDelayMillis)
            runDueWorkAndSettle(initialDelayMet = false)

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: one queued request fails four runs through WorkManager retries and spends the budget, then a wake
     * lands during the cooldown. The failed final run parks instead of retrying, so the wake queues its own successor
     * rather than joining a retry that the run cap would end unread, and the catch-up runs once the cooldown ends.
     */
    @Test
    fun fourFailedRunsOfOneRequestStillServeAWakeDuringTheCooldown() =
        runBlocking {
            onNativeCatchUp = { throw IOException("relay unavailable") }
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(schedule())
            failRuns(unfinished().single().id, PUSH_WAKE_MAX_ATTEMPTS)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, nativeCatchUps.get())
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())
            assertTrue(cooldownEndsAt > clock.get())

            clock.set(cooldownEndsAt - 100_000L)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(100_000L, unfinished().single().initialDelayMillis)

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(PUSH_WAKE_MAX_ATTEMPTS + 1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: one queued request fails three runs, then the system stops its fourth run after it reserved the
     * final attempt, so WorkManager requeues it at the run cap. A wake during the cooldown appends its own successor
     * behind that capped request with no delay, since WorkManager would count one from the capped request's exit.
     * The capped request exits partway through the cooldown without reading the store, the successor hands off to
     * one due exactly when the cooldown ends, and that one catches up once.
     */
    @Test
    fun aWakeNeverJoinsARequestRequeuedAtTheRunCap() =
        runBlocking {
            onNativeCatchUp = { throw IOException("relay unavailable") }
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(schedule())
            val request = unfinished().single().id
            failRuns(request, PUSH_WAKE_MAX_ATTEMPTS - 1)
            val started = CompletableDeferred<Unit>()
            onNativeCatchUp = {
                started.complete(Unit)
                releaseNative.await(WAIT_MS, TimeUnit.MILLISECONDS)
                throw IOException("relay unavailable")
            }
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
            driver.setAllConstraintsMet(request)
            withTimeout(WAIT_MS) { started.await() }
            driver.stopRunningWorkWithReason(request, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)
            releaseNative.countDown()
            awaitCondition { manager.getWorkInfoById(request).get()?.state == WorkInfo.State.ENQUEUED }
            awaitWorkerBodies()
            // Stopping the worker cancels its wait. The controller still timestamps the retry in its own scope.
            val controllerJob = scope.coroutineContext.job
            awaitCondition { controllerJob.children.none() }
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, manager.getWorkInfoById(request).get()?.runAttemptCount)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())

            clock.set(cooldownEndsAt - 150_000L)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            val successor = unfinished().single { it.id != request }
            assertEquals(WorkInfo.State.BLOCKED, successor.state)
            assertEquals(0L, successor.initialDelayMillis)

            clock.set(cooldownEndsAt - 100_000L)
            runDueWorkAndSettle()
            awaitCondition { unfinished().singleOrNull()?.id == successor.id }
            runDueWorkAndSettle()
            assertEquals(cooldownEndsAt, unfinished().single().nextScheduleTimeMillis)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, nativeCatchUps.get())

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(PUSH_WAKE_MAX_ATTEMPTS + 1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: one queued request fails three runs, an attempt outside WorkManager spends the final one while
     * that request waits to retry, and a wake during the cooldown joins it. Android runs the request after the
     * cooldown and the first fetch fails. A later attempt still runs and catches up, with no further wake.
     */
    @Test
    fun aReopenFoundByARetriedRequestStillGetsLaterAttempts() =
        runBlocking {
            val request = spendFinalAttemptBesideARetriedRequest()
            val cooldownEndsAt = clock.get() + COOLDOWN_MS

            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(request, unfinished().single().id)

            val fetches = AtomicInteger()
            onNativeCatchUp = { if (fetches.getAndIncrement() == 0) throw IOException("relay unavailable") }
            clock.set(cooldownEndsAt)
            runUntilIdle()

            assertEquals("no attempt ran after the first fetch failed", 2, fetches.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: as above, but WorkManager rejects the request's hand-off enqueue, so its last run makes the
     * reopened episode's first attempt itself, and every fetch fails. The three attempts left still run with no
     * further wake, and the spent episode then parks with nothing queued.
     */
    @Test
    fun aReopenWhoseHandOffIsRejectedStillGetsItsRemainingAttempts() =
        runBlocking {
            val request = spendFinalAttemptBesideARetriedRequest()
            val cooldownEndsAt = clock.get() + COOLDOWN_MS

            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(request, unfinished().single().id)

            val fetches = AtomicInteger()
            onNativeCatchUp = {
                fetches.incrementAndGet()
                throw IOException("relay unavailable")
            }
            rejectedWorkerEnqueues.set(1)
            clock.set(cooldownEndsAt)
            runUntilIdle()

            assertTrue("the hand-off enqueue was never rejected", rejectedWorkerEnqueues.get() < 1)
            assertEquals("the reopened episode's remaining attempts never ran", PUSH_WAKE_MAX_ATTEMPTS, fetches.get())
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            assertTrue(unfinished().isEmpty())
        }

    /**
     * Interleaving: one request fails three runs, so its last run starts while the third failure's backoff is still
     * pending, and WorkManager rejects that run's hand-off enqueue. The episode's last attempt still runs and catches
     * up, with no further wake: the run cap reads the store and hands the episode on.
     */
    @Test
    fun aLastRunWithABackoffAndARejectedEnqueueStillGetsItsLastAttempt() =
        runBlocking {
            val fetches = AtomicInteger()
            onNativeCatchUp = {
                if (fetches.incrementAndGet() < PUSH_WAKE_MAX_ATTEMPTS) throw IOException("relay unavailable")
            }
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(schedule())
            val request = unfinished().single().id
            failRuns(request, PUSH_WAKE_MAX_ATTEMPTS - 1)
            assertTrue(store.pushWakeRetryDelay(clock.get()) > 0L)

            rejectedWorkerEnqueues.set(1)
            runOnceWithoutMovingTheClock(request)
            assertTrue("the hand-off enqueue was never rejected", rejectedWorkerEnqueues.get() < 1)
            runUntilIdle()

            assertEquals("the episode's last attempt never ran", PUSH_WAKE_MAX_ATTEMPTS, fetches.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertTrue(unfinished().isEmpty())
        }

    /**
     * Interleaving: as above, but the wake arrives after the cooldown and reopens the episode at once. It queues its
     * own successor instead of joining the request that has already retried, whose last run could make only one
     * attempt. After a failed first fetch a later attempt still runs and catches up, with no further wake.
     */
    @Test
    fun aWakeAfterTheCooldownNeverJoinsARetriedRequest() =
        runBlocking {
            val request = spendFinalAttemptBesideARetriedRequest()
            clock.addAndGet(COOLDOWN_MS)

            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(0, store.pushWakeAttempts())
            val successor = unfinished().singleOrNull { it.id != request }
            assertEquals("the wake joined the retried request", WorkInfo.State.BLOCKED, successor?.state)

            val fetches = AtomicInteger()
            onNativeCatchUp = { if (fetches.getAndIncrement() == 0) throw IOException("relay unavailable") }
            runUntilIdle()

            assertEquals("no attempt ran after the first fetch failed", 2, fetches.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: a foreground activation during the cooldown passes its policy check, and its off-main admission
     * waits while the app leaves the foreground and the background transfer finds nothing owed. The reopen that the
     * admission then records still gets a durable successor, which catches up once the cooldown ends.
     */
    @Test
    fun aReopenRecordedAfterTheBackgroundTransferStillGetsASuccessor() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            clock.set(cooldownEndsAt - 60_000L)
            val admission = CountDownLatch(1).also { holdNextAdmission = it }
            foreground = true
            val activation = scope.launch { controller.catchUpAfterForegroundActivation() }
            withTimeout(WAIT_MS) { admissionHeld.await() }

            foreground = false
            controller.transferUnownedPushWakeRecovery()
            awaitCondition { controllerSchedules.get() == 1 }
            assertTrue(unfinished().isEmpty())
            admission.countDown()
            activation.join()

            val successor = unfinished().singleOrNull()
            assertEquals("the owed reopen has no durable successor", 60_000L, successor?.initialDelayMillis)
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: workers spend all hand-offs while native attempts still remain, so recovery stalls until an unlock
     * or network return. That lifecycle edge must refill the hand-off counter in `admitPushWakeEpisode`; otherwise the
     * fresh request it schedules inherits all spent hand-offs and gives up at the run cap if its runs fail before any
     * native attempt settles (#6391).
     */
    @Test
    fun lifecycleEdgeRefillsSpentHandOffsWhileNativeAttemptsRemain() =
        runBlocking {
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertTrue(store.deferPushWakeRetry(clock.get()))
            assertTrue("backoff keeps the inline drain from settling", store.pushWakeRetryDelay(clock.get()) > 0L)
            repeat(PUSH_WAKE_MAX_HANDOFFS) {
                assertEquals(PushWakeHandOff.Rejected, store.handOffPushWake { false })
            }
            assertEquals(PUSH_WAKE_MAX_HANDOFFS, store.pushWakeHandOffs())
            assertEquals(1, store.pushWakeAttempts())

            controller.resumePushWakeEpisodeFromLifecycle()
            awaitCondition { runtimeStarts.get() == 1 && !controller.isDrainActive() }
            assertEquals("lifecycle admission must refill spent hand-offs", 0, store.pushWakeHandOffs())
            assertEquals("lifecycle admission must preserve spent attempts", 1, store.pushWakeAttempts())
            assertEquals("lifecycle edge must queue durable work", 1, unfinished().size)

            // Simulate the freshly queued request reaching the run cap after transient bootstrap failures without
            // settling any native attempt: with refilled hand-offs it still hands off cleanly instead of giving up.
            val handedOff = AtomicInteger()
            val atCap =
                executePushWakeWork(
                    runAttemptCount = PUSH_WAKE_MAX_ATTEMPTS,
                    loadStore = { store },
                    recoveryAllowed = { true },
                    recover = { error("run past cap must not run native work") },
                    schedule = {
                        handedOff.incrementAndGet()
                        true
                    },
                    nowMs = clock::get,
                )
            assertEquals(ListenableWorker.Result.success(), atCap)
            assertEquals("fresh request at run cap must still hand off", 1, handedOff.get())
            assertEquals(1, store.pushWakeHandOffs())

            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            runDueWorkAndSettle()
            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * A successor appended behind a request at the run cap drops any stored retry delay even when native attempts
     * still remain, so WorkManager does not restart the backoff after the capped request exits (#6391).
     */
    @Test
    fun behindCappedSuccessorDropsRedundantBackoffDelayWhileAttemptsRemain() {
        assertTrue(store.recordPendingPushWakeCatchUp())
        repeat(PUSH_WAKE_MAX_ATTEMPTS - 1) { attempt ->
            if (attempt > 0) clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertTrue(store.deferPushWakeRetry(clock.get()))
        }
        assertEquals(PUSH_WAKE_MAX_ATTEMPTS - 1, store.pushWakeAttempts())
        val remainingBackoff = store.pushWakeRetryDelay(clock.get())
        assertTrue("backoff must still be pending", remainingBackoff > 0L)

        assertEquals(0L, pushWakeSuccessorDelayMs(store, emptyList(), clock.get(), behindCapped = true))
        assertEquals(remainingBackoff, pushWakeSuccessorDelayMs(store, emptyList(), clock.get(), behindCapped = false))
    }
}
