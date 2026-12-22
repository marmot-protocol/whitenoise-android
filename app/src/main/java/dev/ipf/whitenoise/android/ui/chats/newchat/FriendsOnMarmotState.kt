package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.state.ErrorPresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The selected account's direct-follow availability as MDK reports it: network-free keyset pages, the current
 * refresh status, a bounded refresh that suspends until it ends, and cancellation of the named refresh.
 */
internal interface FollowAvailabilityReader {
    /** Up to [limit] cached rows after the [after] cursor, without network access. */
    suspend fun page(
        after: String?,
        limit: UInt,
    ): FollowAvailabilityPageFfi

    /** The latest refresh operation; its counts cover only that operation's follows. */
    suspend fun status(): FollowAvailabilityRefreshStatusFfi

    /** Runs one bounded refresh and returns its final status, or THROTTLED inside MDK's cadence. */
    suspend fun refresh(): FollowAvailabilityRefreshStatusFfi

    /** Cancels the refresh [operationId]; false when it already ended. */
    suspend fun cancel(operationId: ULong): Boolean
}

/** People you follow callbacks; chat and profile reuse the New message flow's guarded owners. */
internal data class FriendsOnMarmotActions(
    val back: () -> Unit,
    val chat: (RecipientSearch.Candidate, Rect?) -> Unit,
    val profile: (RecipientSearch.Candidate, Rect?) -> Unit,
    val invite: () -> Unit,
    val retry: () -> Unit,
    val retryChat: () -> Unit,
    val copyError: (String) -> Unit,
)

/** Where the People you follow check stands. [Waiting] sits between bounded MDK refresh rounds. */
internal enum class FriendsOnMarmotPhase { Idle, Loading, Checking, Waiting, Done, Failed }

/** Result of one Worker attempt, including the final round's unanswered cohort on completion. */
internal data class FriendsOnMarmotVisitOutcome(
    val phase: FriendsOnMarmotPhase,
    val unansweredFingerprint: String? = null,
)

/**
 * Transient screen state rendered from MDK rows. [checked] counts follows that need no further check this visit;
 * [failed] counts follows whose check this visit ended without an answer and [unchecked] those not checked yet, so a
 * finished visit with either is incomplete. [readyIds] keeps MDK's order.
 */
@Immutable
internal data class FriendsOnMarmotState(
    val phase: FriendsOnMarmotPhase = FriendsOnMarmotPhase.Idle,
    val loaded: Boolean = false,
    val total: Int = 0,
    val checked: Int = 0,
    val failed: Int = 0,
    val unchecked: Int = 0,
    val readyIds: List<String> = emptyList(),
    val error: ErrorPresentation? = null,
    val loadedRevision: Long? = null,
) {
    /** Follows a finished visit could not answer for: failed this visit or never reached. */
    val missing: Int get() = failed + unchecked
}

/**
 * Poll and retry cadence around MDK's refresh limits at the pinned MarmotKit: `MAX_FOLLOW_AVAILABILITY_TARGETS` (100
 * follows per refresh) and `FOLLOW_AVAILABILITY_REFRESH_CADENCE` (60 seconds per account). MDK enforces the cadence by
 * answering THROTTLED. The app waits only after that answer, and [throttleBudgetMillis] must exceed the cadence.
 * [pollMillis] paces status reads during a round and [rowRereadMillis] the full row reads for its progress.
 */
internal data class FriendsOnMarmotTiming(
    val pollMillis: Long = 1_500,
    val rowRereadMillis: Long = 6_000,
    val throttleRetryMillis: Long = 10_000,
    val throttleBudgetMillis: Long = 70_000,
)

/** One aggregated read of every row; [needsCheck] rows are unknown and not yet checked since the visit began. */
internal data class FollowAvailabilitySummary(
    val total: Int,
    val needsCheck: Int,
    val failed: Int,
    val readyIds: List<String>,
    val unansweredFingerprint: String? = null,
)

/** Rows per page, and MDK's `MAX_FOLLOW_AVAILABILITY_TARGETS`, the follows one refresh checks. */
internal const val FOLLOW_AVAILABILITY_PAGE_LIMIT = 100

/**
 * Folds one complete read. An unknown row MDK wrote as a failed check (no freshness or key package) at or after
 * [sessionStartSec] failed this visit. A negative answer returned during the request still counts as answered for
 * that request once it expires at [retainExpiredNegativesAtSec]. Omit that time when deciding whether opening the
 * page needs new work. Earlier checks and invalidated answers that have yet to expire still need a check.
 * [captureUnanswered] fingerprints the rows that still need checking for comparison against a later entry.
 *
 * The failure test follows how the pinned MDK records a failed lookup (`AvailabilityWrite::unknown`: `checked_at` set,
 * no `fresh_until`); MDK's API guide does not yet promise it, so a row MDK writes that way for another reason also
 * counts as failed. marmot-protocol/mdk#3884 asks MDK for a per-row failure flag to replace this inference. Readiness
 * itself is MDK's READY state and does not depend on this.
 */
internal fun summarizeFollowAvailability(
    rows: List<FollowAvailabilityFfi>,
    sessionStartSec: Long,
    retainExpiredNegativesAtSec: Long? = null,
    captureUnanswered: Boolean = false,
): FollowAvailabilitySummary {
    val start = sessionStartSec.coerceAtLeast(0).toULong()
    val observedAt = retainExpiredNegativesAtSec?.coerceAtLeast(0)?.toULong()
    var needsCheck = 0
    var failed = 0
    val ready = ArrayList<String>()
    val unanswered = if (captureUnanswered) ArrayList<String>() else null
    rows.forEach { row ->
        when (row.state) {
            FollowAvailabilityStateFfi.READY -> ready += row.accountIdHex
            FollowAvailabilityStateFfi.NOT_FOUND -> Unit
            FollowAvailabilityStateFfi.UNKNOWN -> {
                val checkedAt = row.checkedAt
                val expiresAt = row.freshUntil
                val checkedThisVisit = checkedAt != null && checkedAt >= start
                when {
                    checkedThisVisit && expiresAt == null -> failed++
                    checkedThisVisit && row.hasExpiredAnswerAt(observedAt) && row.keyPackageEventId == null -> Unit
                    else -> {
                        needsCheck++
                        unanswered?.add(row.accountIdHex)
                    }
                }
            }
        }
    }
    return FollowAvailabilitySummary(rows.size, needsCheck, failed, ready, unanswered?.followAvailabilityFingerprint())
}

/** An answer with a known end of freshness expires at the inclusive boundary. */
internal fun FollowAvailabilityFfi.hasExpiredAnswerAt(at: ULong?): Boolean {
    val expiry = freshUntil ?: return false
    return at != null && expiry <= at
}

/** Identifies unanswered rows independently of page order and keeps individual follow IDs out of the receipt. */
internal fun List<String>.followAvailabilityFingerprint() = sha256Hex(sorted().joinToString("\u0000"))

/** MDK checks at most 100 follows per refresh, so a visit runs one round per hundred follows plus one. */
internal fun followAvailabilityRoundCap(total: Int): Int {
    val pages = (total + FOLLOW_AVAILABILITY_PAGE_LIMIT - 1) / FOLLOW_AVAILABILITY_PAGE_LIMIT
    return pages + 1
}

/**
 * Whether a visit should run another refresh round: follows still need a check, or this is the first round and only
 * this visit's failures remain, so Try again within the same second still asks MDK. [followAvailabilityRoundCap]
 * bounds the rounds.
 */
internal fun followAvailabilityWantsRound(
    summary: FollowAvailabilitySummary,
    rounds: Int,
    retryFirstFailure: Boolean = true,
): Boolean {
    val unanswered = summary.needsCheck > 0 || (retryFirstFailure && rounds == 0 && summary.failed > 0)
    return unanswered && rounds < followAvailabilityRoundCap(summary.total)
}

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

/**
 * Serializes one account's native refresh cancels across People you follow screens. A visit's refresh waits for an
 * earlier screen's cancel, so the cancel never lands on the new refresh. [pending] is app-wide in production.
 */
internal class FollowAvailabilityCleanup(
    val scope: CoroutineScope,
    private val accountRef: String,
    private val pending: MutableMap<String, Job> = appPendingFollowAvailabilityCancels,
) {
    /** Suspends until this account's queued cancels have run. */
    suspend fun awaitPending() {
        synchronized(pending) { pending[accountRef] }?.join()
    }

    /** Runs [block] on [scope] after this account's earlier cancels; a visit's refresh waits for it. */
    fun enqueue(block: suspend () -> Unit) {
        synchronized(pending) {
            val previous = pending[accountRef]
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    previous?.join()
                    block()
                }
            pending[accountRef] = job
            job.invokeOnCompletion {
                synchronized(pending) { if (pending[accountRef] === job) pending.remove(accountRef) }
            }
            job.start()
        }
    }
}

private val appPendingFollowAvailabilityCancels = HashMap<String, Job>()
