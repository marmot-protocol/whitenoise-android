package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductAnalyticsActivityFfi
import dev.ipf.marmotkit.RelayTelemetrySettingsFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.marmotkit.UsageDiagnosticsSettingsFfi
import dev.ipf.marmotkit.UsageDiagnosticsStatusFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Background product-analytics flush behavior, concurrency, cancellation, and timeout bounds (#5971). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UsageDiagnosticsBackgroundFlushTest {
    /** #5971: backgrounding with granted ready diagnostics updates activity and flushes off-main. */
    @Test
    fun backgroundTransitionFlushesOffMainAfterActivityUpdateWhenGrantedAndReady() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            val callerThread = Thread.currentThread()
            var flushThread: Thread? = null
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            native.events.clear()
            native.onFlush = { flushThread = Thread.currentThread() }

            state.setForeground(false)
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)

            assertEquals(listOf("activity:BACKGROUND", "flush"), native.events.toList())
            assertNotNull(flushThread)
            assertNotEquals("background flush must run off the caller thread", callerThread, flushThread)
        }

    /** Foreground, account switches, unconsented, unready, or unbound runtimes never invoke flush. */
    @Test
    fun nonBackgroundUnconsentedUnreadyAndStaleRuntimeNeverFlush() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            state.refresh(native.engine)
            state.setForeground(false)
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(0, native.flushCount.get())

            assertTrue(state.choose(native.engine, false))
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(0, native.flushCount.get())

            assertTrue(state.choose(native.engine, true))
            state.setForeground(true)
            state.activity(native.engine, ProductAnalyticsActivityFfi.FOREGROUND)
            state.activity(native.engine, ProductAnalyticsActivityFfi.ACCOUNT_CHANGED)
            assertEquals(0, native.flushCount.get())

            native.configured = false
            state.refresh(native.engine)
            state.setForeground(false)
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(0, native.flushCount.get())

            native.configured = true
            state.refresh(native.engine)
            val stale = FakeDiagnosticsEngine()
            state.activity(stale.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(0, stale.flushCount.get())
        }

    /** Returning to foreground cancels a slow explicit flush without stalling foreground activity. */
    @Test
    fun rapidForegroundReturnCancelsActiveFlushWithoutStallingForegroundActivity() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val flushEntered = CompletableDeferred<Unit>()
            val flushCancelled = CompletableDeferred<Unit>()
            native.onFlush = {
                flushEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancel: CancellationException) {
                    flushCancelled.complete(Unit)
                    throw cancel
                }
            }

            state.setForeground(false)
            val backgroundJob = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            withTimeout(TEST_WAIT_MS) { flushEntered.await() }

            state.setForeground(true)
            withTimeout(TEST_WAIT_MS) {
                state.activity(native.engine, ProductAnalyticsActivityFfi.FOREGROUND)
                flushCancelled.await()
                backgroundJob.join()
            }
            assertFalse("cancelling the flush child must not fail the caller job", backgroundJob.isCancelled)

            native.onFlush = {}
            state.setForeground(false)
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(2, native.flushCount.get())
        }

    /** Foreground return during setProductAnalyticsActivity(BACKGROUND) skips flush and delivers FOREGROUND. */
    @Test
    fun foregroundReturnDuringBackgroundActivitySetterSkipsFlushAndDeliversForeground() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val setterEntered = CompletableDeferred<Unit>()
            val releaseSetter = CompletableDeferred<Unit>()
            native.onSetActivity = { activity ->
                if (activity == ProductAnalyticsActivityFfi.BACKGROUND) {
                    setterEntered.complete(Unit)
                    releaseSetter.await()
                }
            }

            state.setForeground(false)
            val backgroundJob = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            val foregroundJob =
                try {
                    withTimeout(TEST_WAIT_MS) { setterEntered.await() }
                    state.setForeground(true)
                    launch { state.activity(native.engine, ProductAnalyticsActivityFfi.FOREGROUND) }
                } finally {
                    releaseSetter.complete(Unit)
                }
            withTimeout(TEST_WAIT_MS) {
                backgroundJob.join()
                foregroundJob.join()
            }

            assertEquals(0, native.flushCount.get())
            assertEquals("activity:FOREGROUND", native.events.last())
        }

    /** Background -> foreground -> background while the first setter is suspended drops the stale flush. */
    @Test
    fun backgroundForegroundBackgroundWhileSetterSuspendedDropsStaleFlush() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val setterEntered = CompletableDeferred<Unit>()
            val releaseSetter = CompletableDeferred<Unit>()
            native.onSetActivity = { activity ->
                if (activity == ProductAnalyticsActivityFfi.BACKGROUND && !setterEntered.isCompleted) {
                    setterEntered.complete(Unit)
                    releaseSetter.await()
                }
            }

            state.setForeground(false)
            val staleBackground = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            try {
                withTimeout(TEST_WAIT_MS) { setterEntered.await() }
                // Intervening foreground return invalidates the stale background request even if backgrounded again.
                state.setForeground(true)
                state.setForeground(false)
            } finally {
                releaseSetter.complete(Unit)
            }
            withTimeout(TEST_WAIT_MS) { staleBackground.join() }
            assertEquals(0, native.flushCount.get())

            // The newer background transition still flushes cleanly and was not suppressed by the stale request.
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(1, native.flushCount.get())
        }

    /** Replacing the runtime or revoking consent cancels an active flush without stalling behind it. */
    @Test
    fun runtimeReplacementAndConsentRevocationCancelActiveFlushWithoutStalling() =
        runBlocking {
            val first = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(first.engine, true))
            val firstEntered = CompletableDeferred<Unit>()
            val firstCancelled = CompletableDeferred<Unit>()
            first.onFlush = {
                firstEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancel: CancellationException) {
                    firstCancelled.complete(Unit)
                    throw cancel
                }
            }
            state.setForeground(false)
            val firstJob = launch { state.activity(first.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            withTimeout(TEST_WAIT_MS) { firstEntered.await() }

            val replacement = FakeDiagnosticsEngine()
            state.bind(replacement.engine)
            withTimeout(TEST_WAIT_MS) {
                firstCancelled.await()
                firstJob.join()
            }

            state.setForeground(true)
            assertTrue(state.choose(replacement.engine, true))
            val secondEntered = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()
            replacement.onFlush = {
                secondEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancel: CancellationException) {
                    secondCancelled.complete(Unit)
                    throw cancel
                }
            }
            state.setForeground(false)
            val secondJob = launch { state.activity(replacement.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            withTimeout(TEST_WAIT_MS) { secondEntered.await() }

            val revoked = withTimeout(TEST_WAIT_MS) { state.choose(replacement.engine, false) }
            assertTrue(revoked)
            assertFalse(state.granted)
            withTimeout(TEST_WAIT_MS) {
                secondCancelled.await()
                secondJob.join()
            }
        }

    /** Revoking consent while setProductAnalyticsActivity(BACKGROUND) is in flight skips flush. */
    @Test
    fun consentRevocationDuringBackgroundActivitySetterSkipsFlush() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val setterEntered = CompletableDeferred<Unit>()
            val releaseSetter = CompletableDeferred<Unit>()
            native.onSetActivity = { activity ->
                if (activity == ProductAnalyticsActivityFfi.BACKGROUND) {
                    setterEntered.complete(Unit)
                    releaseSetter.await()
                }
            }

            state.setForeground(false)
            val backgroundJob = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            val revokeJob =
                try {
                    withTimeout(TEST_WAIT_MS) { setterEntered.await() }
                    async { state.choose(native.engine, false) }.also {
                        withTimeout(TEST_WAIT_MS) {
                            while (state.granted) {
                                withContext(Dispatchers.Default) {}
                            }
                        }
                    }
                } finally {
                    releaseSetter.complete(Unit)
                }
            withTimeout(TEST_WAIT_MS) {
                backgroundJob.join()
                assertTrue(revokeJob.await())
            }
            assertEquals(0, native.flushCount.get())
        }

    /** Overlapping background transitions coalesce into one active flush and release the slot afterward. */
    @Test
    fun overlappingBackgroundTransitionsCoalesceToSingleFlightFlush() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val flushEntered = CompletableDeferred<Unit>()
            val releaseFlush = CompletableDeferred<Unit>()
            native.onFlush = {
                flushEntered.complete(Unit)
                releaseFlush.await()
            }

            state.setForeground(false)
            val first = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            try {
                withTimeout(TEST_WAIT_MS) { flushEntered.await() }
                withTimeout(TEST_WAIT_MS) {
                    state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
                }
                assertEquals(1, native.flushCount.get())
            } finally {
                releaseFlush.complete(Unit)
            }
            withTimeout(TEST_WAIT_MS) { first.join() }

            native.onFlush = {}
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(2, native.flushCount.get())
        }

    /** Caller cancellation during background flush cleans up the slot for future background transitions. */
    @Test
    fun callerCancellationReleasesFlushSlotForLaterBackgroundTransitions() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            val flushEntered = CompletableDeferred<Unit>()
            val flushCancelled = CompletableDeferred<Unit>()
            native.onFlush = {
                flushEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancel: CancellationException) {
                    flushCancelled.complete(Unit)
                    throw cancel
                }
            }

            state.setForeground(false)
            val callerJob = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            withTimeout(TEST_WAIT_MS) { flushEntered.await() }
            callerJob.cancel()
            withTimeout(TEST_WAIT_MS) {
                flushCancelled.await()
                callerJob.join()
            }

            native.onFlush = {}
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(2, native.flushCount.get())
        }

    /** Invalidating state before the queued flush body runs skips MDK flush and leaves the slot clear. */
    @Test
    fun invalidationBeforeQueuedFlushStartsSkipsMdkFlushAndClearsSlot() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val queuedBlocks = Collections.synchronizedList(mutableListOf<Runnable>())
            var holdNextDispatch = false
            val gatedIo =
                object : CoroutineDispatcher() {
                    /** Captures one queued flush dispatch so the test can invalidate state before it runs. */
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        if (holdNextDispatch) {
                            holdNextDispatch = false
                            queuedBlocks.add(block)
                        } else {
                            Dispatchers.IO.dispatch(context, block)
                        }
                    }
                }
            val state = UsageDiagnosticsController(ioDispatcher = gatedIo)
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))

            state.setForeground(false)
            native.onSetActivity = { holdNextDispatch = true }
            val first = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            withTimeout(TEST_WAIT_MS) {
                while (queuedBlocks.isEmpty()) {
                    withContext(Dispatchers.Default) {}
                }
            }
            // Invalidate while the flush child's IO dispatch is still queued before entering MDK.
            state.setForeground(true)
            queuedBlocks.removeAt(0).run()
            withTimeout(TEST_WAIT_MS) { first.join() }
            assertEquals(0, native.flushCount.get())

            native.onSetActivity = {}
            state.setForeground(false)
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(1, native.flushCount.get())
        }

    /** A hanging explicit flush is bounded by flushTimeoutMs and releases the slot for later flushes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun slowFlushTimesOutCleanlyAndClearsSlotForLaterFlush() =
        runTest {
            val native = FakeDiagnosticsEngine()
            val state =
                UsageDiagnosticsController(
                    flushTimeoutMs = 3_000L,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))

            val flushEntered = CompletableDeferred<Unit>()
            val timedOut = CompletableDeferred<Unit>()
            native.onFlush = {
                flushEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancel: CancellationException) {
                    timedOut.complete(Unit)
                    throw cancel
                }
            }
            state.setForeground(false)
            val backgroundJob = launch { state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND) }
            runCurrent()
            assertTrue(flushEntered.isCompleted)
            assertFalse(timedOut.isCompleted)

            advanceTimeBy(3_000L)
            runCurrent()
            assertTrue(timedOut.isCompleted)
            assertTrue(backgroundJob.isCompleted)
            assertFalse(backgroundJob.isCancelled)
            assertEquals(1, native.flushCount.get())

            native.onFlush = {}
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(2, native.flushCount.get())
        }

    /** Throwing flush or activity-setter calls never crash and recover cleanly on subsequent transitions. */
    @Test
    fun failingFlushOrActivitySetterRecoversWithoutCrashing() =
        runBlocking {
            val native = FakeDiagnosticsEngine()
            val state = UsageDiagnosticsController()
            state.setForeground(true)
            assertTrue(state.choose(native.engine, true))
            state.setForeground(false)

            native.onFlush = { error("synthetic flush failure") }
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(1, native.flushCount.get())

            native.onSetActivity = { error("synthetic activity failure") }
            native.onFlush = {}
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(1, native.flushCount.get())

            native.onSetActivity = {}
            state.activity(native.engine, ProductAnalyticsActivityFfi.BACKGROUND)
            assertEquals(2, native.flushCount.get())
        }

    /** Minimal native boundary with real suspending activity/flush hooks for cancellation and timeout tests. */
    private class FakeDiagnosticsEngine {
        var configured = true
        var decision = UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED
        var onSetActivity: suspend (ProductAnalyticsActivityFfi) -> Unit = {}
        var onFlush: suspend () -> Unit = {}
        val flushCount = AtomicInteger(0)
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val proxyEngine =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "setUsageDiagnosticsConsent" -> {
                        decision =
                            if (args!![0] == true) {
                                UsageDiagnosticsDecisionFfi.GRANTED
                            } else {
                                UsageDiagnosticsDecisionFfi.DECLINED
                            }
                        settings()
                    }
                    "usageDiagnosticsSettings" -> settings()
                    "usageDiagnosticsStatus" ->
                        UsageDiagnosticsStatusFfi(
                            decision,
                            DiagnosticsExporterStatusFfi.UNCONFIGURED,
                            if (configured) {
                                DiagnosticsExporterStatusFfi.READY
                            } else {
                                DiagnosticsExporterStatusFfi.UNCONFIGURED
                            },
                            0uL,
                            0uL,
                            0uL,
                            0uL,
                        )
                    "relayTelemetrySettings" -> RelayTelemetrySettingsFfi(false, 60uL)
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface

        val engine: MarmotInterface =
            object : MarmotInterface by proxyEngine {
                /** Records activity edges and runs the test's suspending hook. */
                override suspend fun setProductAnalyticsActivity(activity: ProductAnalyticsActivityFfi) {
                    events.add("activity:$activity")
                    onSetActivity(activity)
                }

                /** Counts explicit flush invocations and runs the test's suspending hook. */
                override suspend fun flushProductAnalytics() {
                    flushCount.incrementAndGet()
                    events.add("flush")
                    onFlush()
                }
            }

        /** Returns a synthetic receipt reflecting the current test consent decision. */
        private fun settings() = UsageDiagnosticsSettingsFfi(decision, "policy", "registry", 0L, false)
    }

    private companion object {
        const val TEST_WAIT_MS = 5_000L
    }
}
