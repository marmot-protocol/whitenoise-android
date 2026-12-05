package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Resume reads the battery policy off Main without letting a stale read replace a newer one. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationBatteryPolicyRefreshTest {
    private val scheduler = TestCoroutineScheduler()
    private val main = StandardTestDispatcher(scheduler, name = "main")
    private val io = StandardTestDispatcher(scheduler, name = "io")
    private val scope = CoroutineScope(main)
    private var live = NotificationBatteryPolicy.Optimized
    private var reads = 0
    private val published = mutableListOf<NotificationBatteryPolicy>()
    private val refresh =
        NotificationBatteryPolicyRefresh(
            scope = scope,
            readDispatcher = io,
            read = {
                reads += 1
                live
            },
            publish = { published += it },
        )

    @After
    fun tearDown() = scope.cancel()

    /** The screen's refresh publishes before returning, on the caller's thread. */
    @Test
    fun refreshNowPublishesSynchronously() {
        refresh.refreshNow()

        assertEquals(listOf(NotificationBatteryPolicy.Optimized), published)
        assertEquals(1, reads)
    }

    /** The resume refresh returns before reading, then reads on the read dispatcher and publishes the live value. */
    @Test
    fun backgroundRefreshReadsOffTheCallerAndPublishes() {
        refresh.refreshInBackground()
        assertEquals(emptyList<NotificationBatteryPolicy>(), published)
        // Nothing was read on the caller's thread.
        assertEquals(0, reads)

        live = NotificationBatteryPolicy.Unrestricted
        scheduler.advanceUntilIdle()

        assertEquals(listOf(NotificationBatteryPolicy.Unrestricted), published)
        assertEquals(1, reads)
    }

    /** A screen refresh that starts after a pending resume read wins, even though the resume read lands later. */
    @Test
    fun laterSynchronousRefreshWinsOverPendingBackgroundRead() {
        refresh.refreshInBackground()
        live = NotificationBatteryPolicy.Restricted
        refresh.refreshNow()
        live = NotificationBatteryPolicy.Optimized

        scheduler.advanceUntilIdle()

        assertEquals(listOf(NotificationBatteryPolicy.Restricted), published)
    }

    /** Only the latest of overlapping resume reads publishes. */
    @Test
    fun overlappingBackgroundRefreshesPublishOnlyTheLatest() {
        refresh.refreshInBackground()
        refresh.refreshInBackground()
        live = NotificationBatteryPolicy.Unrestricted

        scheduler.advanceUntilIdle()

        assertEquals(listOf(NotificationBatteryPolicy.Unrestricted), published)
    }
}
