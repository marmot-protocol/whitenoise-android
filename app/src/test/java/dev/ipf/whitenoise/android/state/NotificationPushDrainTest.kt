package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationSubscriptionEventFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class NotificationPushDrainTest {
    /** An update emitted synchronously during startup must reach the already-armed waiter. */
    @Test
    fun immediateStartupUpdateCompletesDrain() =
        runTest {
            val signals = MutableSharedFlow<Long>()
            val drained =
                awaitNotificationPushDrain(
                    sequenceBeforeStart = 3L,
                    notificationDrainSignals = signals,
                    timeoutMs = 100L,
                    startRuntime = {
                        signals.emit(3L)
                        signals.emit(4L)
                        true
                    },
                    keepConnected = { false },
                )

            assertTrue(drained)
            assertEquals(0, signals.subscriptionCount.value)
        }

    /** One-shot fetch failure must cancel its drain waiter before the supervisor retries. */
    @Test
    fun failedCatchUpReleasesDrainSubscription() =
        runTest {
            val signals = MutableSharedFlow<Long>()
            val failure =
                runCatching {
                    awaitNotificationPushDrain(
                        sequenceBeforeStart = 0L,
                        notificationDrainSignals = signals,
                        timeoutMs = 100L,
                        startRuntime = { false },
                        keepConnected = { false },
                    )
                }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertEquals(0, signals.subscriptionCount.value)
        }

    /** Cancellation remains cancellation and releases the waiter even in Keep connected mode. */
    @Test
    fun cancelledStartupReleasesDrainSubscription() =
        runTest {
            val signals = MutableSharedFlow<Long>()
            val cancellation = CancellationException("runtime stopped")
            val failure =
                runCatching {
                    awaitNotificationPushDrain(
                        sequenceBeforeStart = 0L,
                        notificationDrainSignals = signals,
                        timeoutMs = 100L,
                        startRuntime = { throw cancellation },
                        keepConnected = { true },
                    )
                }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertEquals(cancellation.message, failure?.message)
            assertEquals(0, signals.subscriptionCount.value)
        }

    /** A wake whose own catch-up drains with no candidate ends at the marker, not at the 10 s cap (#4325). */
    @Test
    fun quietWakeEndsAtItsCatchUpDrainMarker() =
        runTest {
            val drains = CatchUpDrainMarkers()
            val runtime = runtime()
            val drained =
                awaitNotificationPushDrain(
                    sequenceBeforeStart = 0L,
                    notificationDrainSignals = MutableSharedFlow(),
                    timeoutMs = 10_000L,
                    startRuntime = {
                        drains.issued(drains.beginCatchUp(), runtime, 7UL)
                        launch {
                            delay(50L)
                            drains.drained(runtime, 7UL)
                        }
                        true
                    },
                    keepConnected = { false },
                    catchUpDrains = drains,
                )

            assertFalse(drained)
            assertEquals(50L, currentTime)
        }

    /** Markers for an earlier catch-up, an unknown ID or another runtime never end the wake, the cap still does. */
    @Test
    fun staleOrForeignMarkersLeaveTheWakeToItsCap() =
        runTest {
            val drains = CatchUpDrainMarkers()
            val runtime = runtime()
            drains.issued(drains.beginCatchUp(), runtime, 6UL)
            val drained =
                awaitNotificationPushDrain(
                    sequenceBeforeStart = 0L,
                    notificationDrainSignals = MutableSharedFlow(),
                    timeoutMs = 10_000L,
                    startRuntime = {
                        drains.issued(drains.beginCatchUp(), runtime, 7UL)
                        drains.drained(runtime, 6UL)
                        drains.drained(runtime, 8UL)
                        drains.drained(runtime(), 7UL)
                        true
                    },
                    keepConnected = { false },
                    catchUpDrains = drains,
                )

            assertFalse(drained)
            assertEquals(10_000L, currentTime)
        }

    /** A marker that arrives before MDK's catch-up call returns its ID still ends the wake. */
    @Test
    fun markerBeforeTheIdIsRecordedStillCounts() =
        runTest {
            val drains = CatchUpDrainMarkers()
            val runtime = runtime()
            val drained =
                awaitNotificationPushDrain(
                    sequenceBeforeStart = 0L,
                    notificationDrainSignals = MutableSharedFlow(),
                    timeoutMs = 10_000L,
                    startRuntime = {
                        val start = drains.beginCatchUp()
                        drains.drained(runtime, 9UL)
                        drains.issued(start, runtime, 9UL)
                        true
                    },
                    keepConnected = { false },
                    catchUpDrains = drains,
                )

            assertFalse(drained)
            assertEquals(0L, currentTime)
        }

    /** The listener records markers as it reads and hands back candidates in stream order. */
    @Test
    fun listenerRecordsMarkersBetweenCandidates() =
        runTest {
            val drains = CatchUpDrainMarkers()
            val runtime = runtime()
            val update = stateBNotificationUpdate()
            val events =
                ArrayDeque<NotificationSubscriptionEventFfi>(
                    listOf(
                        NotificationSubscriptionEventFfi.DrainedThrough(4UL),
                        NotificationSubscriptionEventFfi.Notification(update),
                    ),
                )
            val subscription =
                object : AppNotificationSubscription {
                    /** Unused: the listener reads events. */
                    override suspend fun next(): NotificationUpdateFfi? = error("listener must read events")

                    /** Replays the scripted events, then ends the stream. */
                    override suspend fun nextEvent() = events.removeFirstOrNull()

                    /** Nothing to release. */
                    override fun close() = Unit
                }
            val start = drains.beginCatchUp()
            drains.issued(start, runtime, 4UL)

            assertSame(update, subscription.nextCandidate(runtime, drains))
            drains.awaitDrainedAfter(start - 1)
            assertEquals(null, subscription.nextCandidate(runtime, drains))
        }

    /** A distinct runtime instance, markers only count on the runtime that issued the ID. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            _,
            ->
            error("unexpected native call ${method.name}")
        } as MarmotInterface
}
