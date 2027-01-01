package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppLockBackgroundGraceTest {
    /** Rolling the wall clock backwards during deferred foreground IO expires grace and keeps the lock engaged. */
    @Test
    fun wallClockRollbackDuringDeferredEvaluationExpiresGrace() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            var nowWall = 105_000L
            var nowElapsed = 5_000L
            var rollBackOnProbe = false
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    elapsedRealtime = { nowElapsed },
                    currentTimeMillis = { nowWall },
                    probe = {
                        if (rollBackOnProbe) nowWall = 50_000L
                        AppLockCredentialAvailability.Available
                    },
                )
            lock.markUnlockSucceeded(
                nowMillis = 100_000L,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = 1_000L,
            )
            testScheduler.runCurrent()

            // Control: foreground return while background validation is pending unlocks when wall clock stays in grace.
            inForeground = false
            lock.onAppBackgrounded(nowMillis = 102_000L, nowElapsedRealtime = 2_000L)
            inForeground = true
            lock.onAppForegrounded(nowMillis = 105_000L)
            assertTrue(lock.evaluationPending)
            testScheduler.runCurrent()
            assertFalse(lock.evaluationPending)
            assertFalse(lock.screenVisible)

            // Rollback during IO behind the 100_000L unlock baseline must expire grace and engage App Lock.
            rollBackOnProbe = true
            inForeground = false
            lock.onAppBackgrounded(nowMillis = 106_000L, nowElapsedRealtime = 6_000L)
            inForeground = true
            nowWall = 107_000L
            nowElapsed = 7_000L
            lock.onAppForegrounded(nowMillis = 107_000L)
            assertTrue(lock.evaluationPending)
            testScheduler.runCurrent()

            assertFalse(lock.evaluationPending)
            assertTrue("wall-clock rollback during IO must expire grace", lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)
        }

    /** Background probe confirming credential removal expires grace so credential recovery requires a fresh unlock. */
    @Test
    fun backgroundRemovalFollowedByRecoveryRequiresFreshAppLockChallenge() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            var currentAvailability = AppLockCredentialAvailability.Available
            var nowWall = 100_000L
            var nowElapsed = 1_000L
            val writes = mutableListOf<AppLockBaseline>()
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    timestampWrite = { writes += it },
                    elapsedRealtime = { nowElapsed },
                    currentTimeMillis = { nowWall },
                    probe = { currentAvailability },
                )
            lock.onAppForegrounded(nowMillis = nowWall)
            lock.markUnlockSucceeded(
                nowMillis = nowWall,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = nowElapsed,
            )
            testScheduler.runCurrent()
            assertEquals(listOf(AppLockBaseline(100_000L, 1_000L)), writes)

            // Credential is removed while app stays visible (e.g. split screen), then app backgrounds.
            currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            inForeground = false
            nowWall = 110_000L
            nowElapsed = 11_000L
            lock.onAppBackgrounded(nowMillis = nowWall, nowElapsedRealtime = nowElapsed)
            assertEquals("background must not persist before validation", 1, writes.size)
            assertFalse(lock.notificationActionsAllowed)
            testScheduler.runCurrent()

            assertFalse(lock.credentialAvailable)
            assertEquals(listOf(AppLockBaseline(100_000L, 1_000L), AppLockBaseline.Expired), writes)

            // Credential is restored well within the 5-minute delay; foreground return must require a fresh challenge.
            currentAvailability = AppLockCredentialAvailability.Available
            inForeground = true
            nowWall = 120_000L
            nowElapsed = 21_000L
            lock.onAppForegrounded(nowMillis = nowWall)
            assertTrue(lock.screenVisible)
            assertTrue(lock.evaluationPending)
            testScheduler.runCurrent()

            assertFalse(lock.evaluationPending)
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(lock.sessions.activeSessionId != null)
        }

    /** A quick return stays covered during validation and starts grace at the verified background time. */
    @Test
    fun foregroundReturnDuringPendingBackgroundValidationKeepsScreenCovered() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            val writes = mutableListOf<AppLockBaseline>()
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    elapsedRealtime = { 601_000L },
                    currentTimeMillis = { 701_000L },
                    timestampWrite = { writes += it },
                    probe = { AppLockCredentialAvailability.Available },
                )
            lock.markUnlockSucceeded(
                nowMillis = 100_000L,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = 1_000L,
            )
            testScheduler.runCurrent()

            inForeground = false
            // The session has been in the foreground for longer than its configured away-time delay.
            val generationBeforeBackground = lock.lockGeneration
            lock.onAppBackgrounded(nowMillis = 700_000L, nowElapsedRealtime = 600_000L)

            // Foreground returns before the off-main background validation probe completes.
            inForeground = true
            lock.onAppForegrounded(nowMillis = 701_000L)
            assertTrue(lock.screenVisible)
            assertTrue(lock.evaluationPending)
            assertFalse(lock.foregroundWorkAllowed)

            testScheduler.runCurrent()
            assertFalse(lock.evaluationPending)
            assertFalse(lock.screenVisible)
            assertTrue(lock.foregroundWorkAllowed)
            assertEquals(generationBeforeBackground, lock.lockGeneration)
            assertEquals(AppLockBaseline(700_000L, 600_000L), writes.last())
        }

    /** Playback stops at the captured deadline when the app returns covered and validation is still pending. */
    @Test
    fun playbackDeadlineSurvivesQuickReturnWhileCredentialProbeIsPending() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val queuedIo = ArrayDeque<Runnable>()
            val ioDispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        queuedIo.addLast(block)
                    }
                }
            var inForeground = true
            var nowElapsed = 1_000L
            var stops = 0
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = ioDispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    elapsedRealtime = { nowElapsed },
                    stopSpeaking = { stops += 1 },
                    probe = { AppLockCredentialAvailability.Available },
                )
            lock.markUnlockSucceeded(nowMillis = 100_000L, nowElapsedRealtime = nowElapsed)
            inForeground = false
            lock.onAppBackgrounded(nowMillis = 100_000L, nowElapsedRealtime = nowElapsed)
            lock.scheduleTtsStopAtLockBoundary()
            testScheduler.runCurrent()

            inForeground = true
            lock.onAppForegrounded(nowMillis = 101_000L)
            testScheduler.runCurrent()
            assertTrue(lock.evaluationPending)
            assertEquals(0, stops)

            nowElapsed += AppLockDelay.FiveMinutes.delayMillis
            testScheduler.advanceTimeBy(5_001L)
            assertTrue(lock.evaluationPending)
            assertEquals(1, stops)

            while (queuedIo.isNotEmpty()) {
                queuedIo.removeFirst().run()
                testScheduler.runCurrent()
            }
            assertFalse(lock.evaluationPending)
            assertTrue(lock.screenVisible)
        }

    /** Validated background grace uses the lifecycle-edge timestamp rather than a later post-probe clock reading. */
    @Test
    fun backgroundValidationAvailableGrantsLifecycleEdgeTimestampGrace() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            var nowWall = 200_000L
            var nowElapsed = 50_000L
            val writes = mutableListOf<AppLockBaseline>()
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    timestampWrite = { writes += it },
                    elapsedRealtime = { nowElapsed },
                    currentTimeMillis = { nowWall },
                    probe = {
                        // Clocks advance while the off-main probe is in flight.
                        nowWall = 230_000L
                        nowElapsed = 80_000L
                        AppLockCredentialAvailability.Available
                    },
                )
            lock.markUnlockSucceeded(
                nowMillis = 100_000L,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = 1_000L,
            )
            testScheduler.runCurrent()

            inForeground = false
            lock.onAppBackgrounded(nowMillis = 200_000L, nowElapsedRealtime = 50_000L)
            assertEquals("grace must not be persisted before probe completes", 1, writes.size)
            assertFalse(lock.isNotificationActionsAllowedAt(50_000L))
            testScheduler.runCurrent()

            val expected = AppLockBaseline(200_000L, 50_000L)
            assertEquals(expected, writes.last())
            assertTrue(lock.isNotificationActionsAllowedAt(50_000L + AppLockDelay.FiveMinutes.delayMillis - 1L))
            assertFalse(lock.isNotificationActionsAllowedAt(50_000L + AppLockDelay.FiveMinutes.delayMillis))
        }

    /** An Indeterminate background probe fails closed: no fresh grace, no baseline write, and lock stays active. */
    @Test
    fun backgroundValidationIndeterminateFailsClosedWithoutGrantingGrace() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            var audioStops = 0
            val writes = mutableListOf<AppLockBaseline>()
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    timestampWrite = { writes += it },
                    stopSpeaking = { audioStops += 1 },
                    elapsedRealtime = { 10_000L },
                    currentTimeMillis = { 200_000L },
                    probe = { AppLockCredentialAvailability.Indeterminate },
                )
            lock.markUnlockSucceeded(
                nowMillis = 100_000L,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = 1_000L,
            )
            testScheduler.runCurrent()
            val stopsBeforeBackground = audioStops

            inForeground = false
            lock.onAppBackgrounded(nowMillis = 200_000L, nowElapsedRealtime = 10_000L)
            testScheduler.runCurrent()

            assertTrue(lock.required)
            assertTrue(lock.credentialAvailable)
            assertEquals("Indeterminate must not persist a fresh background baseline", 1, writes.size)
            assertFalse(lock.isNotificationActionsAllowedAt(10_000L))
            assertEquals(stopsBeforeBackground + 1, audioStops)
        }

    /** #6351: leaving from the lock screen uncovers nothing to hide, and returning still asks to unlock. */
    @Test
    fun leavingTheLockScreenStopsCoveringTheAppButStaysLocked() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            val lock =
                appLockFailClosedTestController(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    probe = { AppLockCredentialAvailability.Available },
                )
            lock.onAppForegrounded(nowMillis = 100_000L)
            testScheduler.runCurrent()
            assertTrue(lock.coversApp)

            inForeground = false
            lock.onAppBackgrounded(nowMillis = 101_000L)
            testScheduler.runCurrent()
            assertFalse(lock.coversApp)
            assertFalse(lock.notificationActionsAllowed)

            inForeground = true
            lock.onAppForegrounded(nowMillis = 102_000L)
            testScheduler.runCurrent()
            assertTrue(lock.coversApp)
        }
}
