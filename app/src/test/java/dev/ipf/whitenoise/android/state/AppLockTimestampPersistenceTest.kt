package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppLockTimestampPersistenceTest {
    /** The first foreground only releases its cover once the current credential check completes. */
    @Test
    fun initialCredentialProbeSurvivesForegroundReentry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                for (available in listOf(false, true)) {
                    val state = baselineState(dispatcher, credentialAvailable = available) {}
                    val lock = state.appLock
                    val expired = System.currentTimeMillis() + AppLockDelay.OneMinute.delayMillis
                    try {
                        lock.onAppForegrounded(expired)
                        assertTrue(lock.screenVisible)
                        assertTrue(lock.evaluationPending)
                        assertFalse(lock.notificationActionsAllowed)
                        assertEquals(0L, lock.promptRequestId)
                        lock.onAppBackgrounded()
                        assertTrue(lock.screenVisible)
                        assertTrue(lock.evaluationPending)
                        lock.onAppForegrounded(expired)
                        runCurrent()
                        assertFalse(lock.evaluationPending)
                        assertEquals(available, lock.screenVisible)
                        assertEquals(available, lock.promptRequestId > 0L)
                    } finally {
                        state.cancelAndJoinScopes()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A blocked real worker must leave authentication completion and the live grace period usable. */
    @Test
    fun blockedTimestampStorageDoesNotHoldUnlockOrItsLiveGracePeriod() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val caller = Thread.currentThread()
            val writerThreads = CopyOnWriteArrayList<Thread>()
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val state =
                state(io) {
                    writerThreads += Thread.currentThread()
                    started.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    finished.countDown()
                }
            try {
                state.appLock.requestUnlock()
                assertTrue(state.appLock.screenVisible)
                state.appLock.sessions.clear()
                state.appLock.markUnlockSucceeded(1_000L, dismissRetainedVisibleConversation = false)
                assertFalse(state.appLock.screenVisible)
                state.appLock.maybeShowForForeground(1_001L)
                assertFalse(state.appLock.screenVisible)
                runCurrent()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                assertNotEquals(caller, writerThreads.single())
                assertEquals(1L, release.count)
            } finally {
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                state.cancelAndJoinScopes()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Persist callback order rather than sorting by timestamps or worker completion. */
    @Test
    fun lifecycleWritesKeepInvocationOrderEvenWhenTheClockMovesBackwards() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val firstStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val firstFinished = CountDownLatch(1)
            val secondFinished = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<Long>()
            val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
            val state =
                state(io) { value ->
                    if (value == 2_000L) {
                        firstStarted.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    }
                    writes += value
                    if (value == 2_000L) firstFinished.countDown() else secondFinished.countDown()
                }
            try {
                state.appLock.markUnlockSucceeded(2_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
                state.appLock.markUnlockSucceeded(1_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                assertTrue(writes.isEmpty())
                release.countDown()
                assertTrue(firstFinished.await(5, TimeUnit.SECONDS))
                // The IO continuation must return to Main before the waiting write can acquire the mutex.
                state.mutationsScope.coroutineContext[Job]!!
                    .children
                    .toList()
                    .joinAll()
                assertEquals(0L, secondFinished.count)
                assertEquals(listOf(2_000L, 1_000L), writes)
            } finally {
                release.countDown()
                state.cancelAndJoinScopes()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Cancellation drops waiting writes while allowing the already-running synchronous call to finish. */
    @Test
    fun cancelledProcessScopeDoesNotStartAQueuedTimestampWrite() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<Long>()
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val state =
                state(io) { value ->
                    started.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    writes += value
                    finished.countDown()
                }
            try {
                state.appLock.markUnlockSucceeded(1_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                state.appLock.markUnlockSucceeded(2_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                state.mutationsScope.cancel()
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                state.mutationsScope.coroutineContext[Job]!!.join()
                assertEquals(listOf(1_000L), writes)
            } finally {
                release.countDown()
                state.cancelAndJoinScopes()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Only an authenticated background transition admits notification actions until the grace period expires. */
    @Test
    fun backgroundLifecycleKeepsTheLockedGateAndEnqueuesOnlyAnUnlockedBaseline() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val writes = mutableListOf<AppLockBaseline>()
            val state = baselineState(dispatcher) { writes += it }
            try {
                assertFalse(state.appLock.screenVisible)
                assertFalse(state.appLock.notificationActionsAllowed)
                state.appLock.requestUnlock()
                state.setAppInForeground(false)
                runCurrent()
                assertTrue(writes.isEmpty())
                assertFalse(state.appLock.notificationActionsAllowed)
                state.appLock.sessions.clear()
                state.appLock.markUnlockSucceeded(1_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                assertEquals(listOf(1_000L), writes.map { it.wallMillis })
                val before = System.currentTimeMillis()
                val backgroundedAtElapsed = SystemClock.elapsedRealtime()
                state.setAppInForeground(false)
                val after = System.currentTimeMillis()
                runCurrent()
                assertEquals(2, writes.size)
                assertTrue(writes.last().wallMillis in before..after)
                assertEquals(backgroundedAtElapsed, writes.last().elapsedRealtimeMillis)
                assertTrue(state.appLock.notificationActionsAllowed)
                assertEquals(state.appLock.lockGeneration, state.dictation.unlockedDictationTranslationGeneration())
                ShadowSystemClock.advanceBy(Duration.ofMillis(AppLockDelay.OneMinute.delayMillis))
                assertFalse(state.appLock.screenVisible)
                assertFalse(state.appLock.notificationActionsAllowed)
                assertEquals(null, state.dictation.unlockedDictationTranslationGeneration())
            } finally {
                state.cancelAndJoinScopes()
                Dispatchers.resetMain()
            }
        }

    /** An open app without a device credential can send translated dictation while it stays in the foreground. */
    @Test
    fun translatedDictationCanFinishInTheForegroundWithoutADeviceCredential() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val state = baselineState(dispatcher, credentialAvailable = false) {}
            try {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                assertEquals(null, state.dictation.unlockedDictationTranslationGeneration())
                runCurrent()
                assertTrue(state.appLock.required)
                assertTrue(state.appLock.foregroundWorkAllowed)
                assertFalse(state.appLock.notificationActionsAllowed)
                assertEquals(state.appLock.lockGeneration, state.dictation.unlockedDictationTranslationGeneration())

                state.setAppInForeground(false)
                assertEquals(null, state.dictation.unlockedDictationTranslationGeneration())
            } finally {
                state.cancelAndJoinScopes()
                Dispatchers.resetMain()
            }
        }

    /** A wall clock set back inside, or before, the window cannot extend the grace period in one process. */
    @Test
    fun clockSetBackCannotKeepTheGracePeriodOpen() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val writes = mutableListOf<AppLockBaseline>()
            val state = baselineState(dispatcher) { writes += it }
            try {
                val unlockedAtElapsed = SystemClock.elapsedRealtime()
                state.appLock.markUnlockSucceeded(10_000L, dismissRetainedVisibleConversation = false)
                runCurrent()
                assertEquals(listOf(AppLockBaseline(10_000L, unlockedAtElapsed)), writes)
                state.appLock.maybeShowForForeground(10_001L)
                assertFalse(state.appLock.screenVisible)
                // Wall clock before the baseline: expired.
                state.appLock.maybeShowForForeground(5_000L)
                assertTrue(state.appLock.screenVisible)
                state.appLock.sessions.clear()
                state.appLock.markUnlockSucceeded(10_000L, dismissRetainedVisibleConversation = false)
                assertFalse(state.appLock.screenVisible)
                // The delay passes on the boot clock while the wall clock was set back into the window.
                ShadowSystemClock.advanceBy(Duration.ofMillis(AppLockDelay.OneMinute.delayMillis))
                state.appLock.maybeShowForForeground(10_001L)
                assertTrue(state.appLock.screenVisible)
            } finally {
                state.cancelAndJoinScopes()
                Dispatchers.resetMain()
            }
        }

    /** Build credentialed host state with a controlled blocking sink and I/O dispatcher. */
    private fun state(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        write: (Long) -> Unit,
    ): WhiteNoiseAppState = baselineState(dispatcher) { write(it.wallMillis) }

    private fun baselineState(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        credentialAvailable: Boolean = true,
        write: (AppLockBaseline) -> Unit,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(credentialAvailable)
        val preferences = context.getSharedPreferences("app-lock-timestamp-test", Context.MODE_PRIVATE)
        preferences
            .edit()
            .clear()
            .putBoolean("require_app_unlock", true)
            .putString("app_lock_delay", "1m")
            .commit()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { it },
            accounts = emptyList(),
            activeAccountRef = null,
            preferences = preferences,
            appLockTimestampWrite = write,
            appLockPersistenceDispatcher = dispatcher,
        )
    }
}
