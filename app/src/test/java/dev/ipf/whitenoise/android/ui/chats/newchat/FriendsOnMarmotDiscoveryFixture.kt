package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.ContinuationInterceptor

/** A scripted follow availability reader and discovery on the test scheduler's clock, shared by the discovery tests. */
internal abstract class FriendsOnMarmotDiscoveryFixture {
    /**
     * A discovery over [reader] whose clock follows the test scheduler, with a cancel queue private to the test. Its
     * reads publish into [readyPeople] when one is given.
     */
    protected fun TestScope.discovery(
        reader: FakeReader,
        pending: MutableMap<String, Job> = mutableMapOf(),
        readyPeople: ReadyPeopleSource? = null,
    ): FriendsOnMarmotDiscovery {
        val clock = { BASE_SECONDS + testScheduler.currentTime / 1_000 }
        nowSource = clock
        val cleanup = FollowAvailabilityCleanup(this, "account", pending)
        val dispatcher = coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: Dispatchers.Default
        return FriendsOnMarmotDiscovery(reader, this, cleanup, clock, TIMING, readyPeople, dispatcher)
    }

    private var nowSource: () -> Long = { BASE_SECONDS }

    /** The current second on the clock of the discovery built last. */
    protected fun now(): ULong = nowSource().toULong()

    /** Serves [rows] in pages and records every status, refresh, cancel and page call for the tests to script. */
    protected class FakeReader(
        var rows: List<FollowAvailabilityFfi>,
    ) : FollowAvailabilityReader {
        val pageCursors = mutableListOf<String?>()
        val cancelled = mutableListOf<ULong>()
        var refreshes = 0
        var statusReads = 0
        var pageAttempts = 0
        var onCancel: suspend () -> Unit = {}

        /** Receives the rows a page read captured and returns the rows it reports. */
        var onPage: suspend (List<FollowAvailabilityFfi>) -> List<FollowAvailabilityFfi> = { it }
        var pageFailure: Exception? = null
        var statusValue = status(FollowAvailabilityRefreshPhaseFfi.IDLE)
        var onRefresh: suspend (Int) -> FollowAvailabilityRefreshStatusFfi = {
            status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
        }

        override suspend fun page(
            after: String?,
            limit: UInt,
        ): FollowAvailabilityPageFfi {
            pageAttempts++
            pageFailure?.let { throw it }
            pageCursors += after
            val visible = onPage(rows)
            val start = after?.toInt() ?: 0
            val end = minOf(visible.size, start + limit.toInt())
            return FollowAvailabilityPageFfi(visible.subList(start, end), end.takeIf { it < visible.size }?.toString())
        }

        override suspend fun status(): FollowAvailabilityRefreshStatusFfi {
            statusReads++
            return statusValue
        }

        override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi = onRefresh(++refreshes)

        override suspend fun cancel(operationId: ULong): Boolean {
            cancelled += operationId
            onCancel()
            return true
        }
    }

    protected companion object {
        const val BASE_SECONDS = 1_800_000_000L
        val TIMING = FriendsOnMarmotTiming()
        val READY = FollowAvailabilityStateFfi.READY
        val UNKNOWN = FollowAvailabilityStateFfi.UNKNOWN
        val NOT_FOUND = FollowAvailabilityStateFfi.NOT_FOUND

        /** A 64-character hex key unique to [index]. */
        fun hex(index: Int) = index.toString(16).padStart(64, '0')

        /** A follow row for [hex] of [index] in [state]. */
        fun row(
            index: Int,
            state: FollowAvailabilityStateFfi,
            checkedAt: ULong?,
            freshUntil: ULong? = null,
            eventId: String? = null,
        ) = FollowAvailabilityFfi(
            hex(index),
            state,
            checkedAt,
            freshUntil,
            eventId,
            FollowAvailabilitySourceFfi.NETWORK,
        )

        /** A refresh status in [phase]; [completed] doubles as the total. */
        fun status(
            phase: FollowAvailabilityRefreshPhaseFfi,
            truncated: Boolean = false,
            operationId: ULong? = null,
            completed: UInt = 0u,
            ready: UInt = 0u,
        ) = FollowAvailabilityRefreshStatusFfi(operationId, phase, completed, completed, ready, 0u, 0u, 0u, truncated)
    }
}
