package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.state.ErrorPresentation

/**
 * The selected account's direct-follow availability as MDK reports it: network-free keyset pages, the current
 * refresh status, a bounded refresh that suspends until it ends, and cancellation of the named refresh.
 */
internal interface FollowAvailabilityReader {
    suspend fun page(
        after: String?,
        limit: UInt,
    ): FollowAvailabilityPageFfi

    suspend fun status(): FollowAvailabilityRefreshStatusFfi

    suspend fun refresh(): FollowAvailabilityRefreshStatusFfi

    suspend fun cancel(operationId: ULong): Boolean
}

/** Where the People you follow check stands. [Waiting] sits between bounded MDK refresh rounds. */
internal enum class FriendsOnMarmotPhase { Idle, Loading, Checking, Waiting, Done, Failed }

/**
 * Transient screen state rendered from MDK rows. [checked] counts follows that need no further check this visit;
 * [failed] counts follows whose check this visit ended without an answer. [readyIds] keeps MDK's order.
 */
@Immutable
internal data class FriendsOnMarmotState(
    val phase: FriendsOnMarmotPhase = FriendsOnMarmotPhase.Idle,
    val loaded: Boolean = false,
    val total: Int = 0,
    val checked: Int = 0,
    val failed: Int = 0,
    val readyIds: List<String> = emptyList(),
    val error: ErrorPresentation? = null,
)

/** Poll and retry cadence around MDK's 100-follow rounds and 60-second refresh cadence. */
internal data class FriendsOnMarmotTiming(
    val pollMillis: Long = 1_500,
    val roundGapMillis: Long = 61_000,
    val throttleRetryMillis: Long = 10_000,
    val throttleBudgetMillis: Long = 70_000,
)

/** One aggregated read of every row; [needsCheck] rows are unknown and not yet checked since the visit began. */
internal data class FollowAvailabilitySummary(
    val total: Int,
    val needsCheck: Int,
    val failed: Int,
    val readyIds: List<String>,
)

internal const val FOLLOW_AVAILABILITY_PAGE_LIMIT = 100

/** Folds one complete read. A row checked at or after [sessionStartSec] that is still unknown failed this visit. */
internal fun summarizeFollowAvailability(
    rows: List<FollowAvailabilityFfi>,
    sessionStartSec: Long,
): FollowAvailabilitySummary {
    val start = sessionStartSec.coerceAtLeast(0).toULong()
    var needsCheck = 0
    var failed = 0
    val ready = ArrayList<String>()
    rows.forEach { row ->
        when (row.state) {
            FollowAvailabilityStateFfi.READY -> ready += row.accountIdHex
            FollowAvailabilityStateFfi.NOT_FOUND -> Unit
            FollowAvailabilityStateFfi.UNKNOWN -> {
                val checkedAt = row.checkedAt
                if (checkedAt == null || checkedAt < start) needsCheck++ else failed++
            }
        }
    }
    return FollowAvailabilitySummary(rows.size, needsCheck, failed, ready)
}

/** MDK checks at most 100 follows per refresh, so a visit runs one round per hundred follows plus one. */
internal fun followAvailabilityRoundCap(total: Int): Int =
    (total + FOLLOW_AVAILABILITY_PAGE_LIMIT - 1) / FOLLOW_AVAILABILITY_PAGE_LIMIT + 1

/** Reads every keyset page; a repeated or empty-page cursor ends the walk instead of looping. */
internal suspend fun FollowAvailabilityReader.pageAll(): List<FollowAvailabilityFfi> {
    val rows = ArrayList<FollowAvailabilityFfi>()
    var cursor: String? = null
    do {
        val page = page(cursor, FOLLOW_AVAILABILITY_PAGE_LIMIT.toUInt())
        rows += page.rows
        val next = page.nextCursor
        val advanced = next != null && next != cursor && page.rows.isNotEmpty()
        cursor = next
    } while (advanced)
    return rows
}
