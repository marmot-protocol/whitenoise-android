package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanHoldReasonFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a plan card says about where its plan stands. */
internal enum class GroupInvitePlanPhase {
    /** MDK is adding the next batch. */
    ADDING,

    /** Paused until an earlier group change reaches relays. */
    PAUSED_UNDELIVERED,

    /** Paused until the group catches up. */
    PAUSED_CATCHING_UP,

    /** Waits for an earlier active plan to finish. */
    QUEUED,

    /** Finished, but some people could not be added. */
    PARTIAL_FAILURE,

    /** Finished without adding anyone. */
    FAILED,
    ;

    /** Whether MDK is still working through this plan. */
    val active: Boolean get() = this != PARTIAL_FAILURE && this != FAILED
}

/** One failed person on a plan card: their resolved [label], reason and whether inbox instructions can help them. */
@Immutable
internal data class GroupInvitePlanFailureLine(
    val memberIdHex: String,
    val label: String,
    @StringRes val reasonRes: Int,
    val copiesInboxInstructions: Boolean,
)

/**
 * One plan as the Members screen shows it, with labels already resolved. [planId] only keys the card and is never
 * shown. [groupWideFailureRes] replaces [failures] when every failed person shares a group-wide reason.
 */
@Immutable
internal data class GroupInvitePlanCard(
    val planId: String,
    val phase: GroupInvitePlanPhase,
    val totalCount: Int,
    val addedCount: Int,
    val remainingCount: Int,
    val failedCount: Int,
    @StringRes val groupWideFailureRes: Int? = null,
    val failures: List<GroupInvitePlanFailureLine> = emptyList(),
    val hiddenFailureCount: Int = 0,
    val hasMissingInboxRoute: Boolean = false,
    val updatedAtMs: Long = 0L,
)

/** The plan cards for one group, and who active plans are still adding so the picker can leave them out. */
@Immutable
internal data class GroupInvitePlansPresentation(
    val cards: List<GroupInvitePlanCard> = emptyList(),
    val activeInviteeIds: Set<String> = emptySet(),
) {
    /** Whether any shown plan is still running, which is the only time the screen polls MDK. */
    val hasActivePlan: Boolean get() = cards.any { it.phase.active }
}

/** How many failed people a card names before summing the rest. */
internal const val MAX_VISIBLE_PLAN_FAILURES = 5

/** A finished plan's failures stay on the Members screen this long unless dismissed first. */
internal const val FINISHED_PLAN_VISIBLE_MS = 24L * 60 * 60 * 1000

/** Initial backoff when the first invite-plan read fails before any snapshot has loaded. */
internal const val INITIAL_PLAN_RETRY_BASE_MS = 2_000L

/** Upper cap for exponential backoff when the initial invite-plan read keeps failing. */
internal const val INITIAL_PLAN_RETRY_MAX_MS = 30_000L

/**
 * Projects MDK's [plans] into cards. Active plans come first in MDK's order; the first one adds or is paused and later
 * ones without a batch in flight are queued. Finished plans with failures follow, newest first, while updated after
 * their entry in [dismissedByPlanId] and within [FINISHED_PLAN_VISIBLE_MS] of [nowMs]. [label] gives each failed
 * person's name.
 */
internal fun projectInvitePlans(
    plans: List<AppInvitePlanFfi>,
    dismissedByPlanId: Map<String, Long>,
    nowMs: Long,
    label: (String) -> String,
): GroupInvitePlansPresentation {
    val active = plans.filter { it.status == AppInvitePlanStatusFfi.ACTIVE }.sortedBy { it.createdAtMs }
    val finished =
        plans
            .filter { it.showsFinishedFailures(dismissedByPlanId, nowMs) }
            .sortedByDescending { it.updatedAtMs }
    val activeCards =
        active.mapIndexed { index, plan ->
            val phase =
                when {
                    index > 0 && plan.inFlight == null -> GroupInvitePlanPhase.QUEUED
                    plan.heldReason == AppInvitePlanHoldReasonFfi.GROUP_COMMIT_UNDELIVERED ->
                        GroupInvitePlanPhase.PAUSED_UNDELIVERED
                    plan.heldReason == AppInvitePlanHoldReasonFfi.GROUP_CATCHING_UP ->
                        GroupInvitePlanPhase.PAUSED_CATCHING_UP
                    else -> GroupInvitePlanPhase.ADDING
                }
            plan.toCard(phase, label)
        }
    val finishedCards =
        finished.map { plan ->
            val phase =
                if (plan.status == AppInvitePlanStatusFfi.FAILED) {
                    GroupInvitePlanPhase.FAILED
                } else {
                    GroupInvitePlanPhase.PARTIAL_FAILURE
                }
            plan.toCard(phase, label)
        }
    val activeInvitees =
        active
            .flatMap { it.members }
            .filter { it.status.stillAdding }
            .mapTo(HashSet()) { planMemberKey(it.accountIdHex) }
    return GroupInvitePlansPresentation(activeCards + finishedCards, activeInvitees)
}

/** The plans [projectInvitePlans] shows a card for, so labels are resolved only for people a card can name. */
internal fun shownInvitePlans(
    plans: List<AppInvitePlanFfi>,
    dismissedByPlanId: Map<String, Long>,
    nowMs: Long,
): List<AppInvitePlanFfi> =
    plans.filter {
        it.status == AppInvitePlanStatusFfi.ACTIVE || it.showsFinishedFailures(dismissedByPlanId, nowMs)
    }

/** The people in [plans] whose failures a card may name, for resolving their labels before projection. */
internal fun failedPlanMembers(plans: List<AppInvitePlanFfi>): List<String> =
    plans.flatMap { plan ->
        plan.members.filter { it.status is AppInvitePlanMemberStatusFfi.Failed }.map { it.accountIdHex }
    }

private val AppInvitePlanMemberStatusFfi.stillAdding: Boolean
    get() = this == AppInvitePlanMemberStatusFfi.Pending || this == AppInvitePlanMemberStatusFfi.InFlight

private fun AppInvitePlanFfi.showsFinishedFailures(
    dismissedByPlanId: Map<String, Long>,
    nowMs: Long,
): Boolean {
    val updated = updatedAtMs.toLong()
    val dismissedAt = dismissedByPlanId[planId] ?: 0L
    return (status == AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES || status == AppInvitePlanStatusFfi.FAILED) &&
        members.any { it.status is AppInvitePlanMemberStatusFfi.Failed } &&
        updated > dismissedAt &&
        nowMs - updated <= FINISHED_PLAN_VISIBLE_MS
}

private fun AppInvitePlanFfi.toCard(
    phase: GroupInvitePlanPhase,
    label: (String) -> String,
): GroupInvitePlanCard {
    val ordered = members.sortedBy { it.position }
    val failures =
        ordered.mapNotNull { member ->
            val failed = member.status as? AppInvitePlanMemberStatusFfi.Failed ?: return@mapNotNull null
            failed.failure.toPlanFailure(member.accountIdHex)
        }
    val groupWide = failures.sharedGroupWideRes()
    val lines =
        if (groupWide != null) {
            emptyList()
        } else {
            failures.map { failure ->
                GroupInvitePlanFailureLine(
                    memberIdHex = failure.invitee.accountIdHex,
                    label = label(failure.invitee.accountIdHex).trim(),
                    reasonRes = failure.invitee.reasonRes,
                    copiesInboxInstructions = failure.missingInboxRoute,
                )
            }
        }
    val visible = lines.take(MAX_VISIBLE_PLAN_FAILURES)
    return GroupInvitePlanCard(
        planId = planId,
        phase = phase,
        totalCount = members.size,
        addedCount =
            members.count {
                it.status is AppInvitePlanMemberStatusFfi.Confirmed ||
                    it.status == AppInvitePlanMemberStatusFfi.AlreadyMember
            },
        remainingCount = members.count { it.status.stillAdding },
        failedCount = failures.size,
        groupWideFailureRes = groupWide,
        failures = visible,
        hiddenFailureCount = if (groupWide != null) 0 else (failures.size - visible.size).coerceAtLeast(0),
        hasMissingInboxRoute = groupWide == null && failures.any { it.missingInboxRoute },
        updatedAtMs = updatedAtMs.toLong(),
    )
}

/**
 * Mirrors MDK's durable invite plans for one group of one account, shared by Overview, Members and Add members through
 * the conversation controller. MDK owns the plans: each [refresh] re-reads them and resolves failed people's labels
 * off the main thread through [present] before publishing. Reads are serialized so an older read never replaces a
 * newer one, and nothing is published once [owns] says the account or runtime has moved on. [dismissedThroughMs] hides
 * finished plans the user dismissed, by MDK's update time rather than by how long a screen stayed open.
 */
@Stable
internal class GroupInvitePlans(
    val accountRef: String,
    val groupIdHex: String,
    private val readPlans: suspend () -> List<AppInvitePlanFfi>,
    private val present: suspend (List<AppInvitePlanFfi>, Map<String, Long>) -> GroupInvitePlansPresentation,
    val owns: () -> Boolean,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    var presentation by mutableStateOf(GroupInvitePlansPresentation())
        private set

    var dismissedByPlanId by mutableStateOf<Map<String, Long>>(emptyMap())
        private set

    private var hasSuccessfulRead = false
    private var needsInitialReadRetry by mutableStateOf(false)
    private val reads = Mutex()
    private val observerLock = Mutex()

    /** Runs [block] exclusively for this holder so overlapping transitions never open duplicate streams or pollers. */
    suspend fun runExclusiveObserver(block: suspend () -> Unit) {
        observerLock.withLock { block() }
    }

    /** Re-reads the plans; a failed advisory read keeps what is shown and schedules retry if none succeeded yet. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior state.
    suspend fun refresh() {
        reads.withLock {
            if (!owns()) return
            val next =
                try {
                    present(readPlans(), dismissedByPlanId)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    if (!hasSuccessfulRead) needsInitialReadRetry = true
                    return
                }
            // A dismissal made while this read ran still applies to it.
            if (owns()) {
                hasSuccessfulRead = true
                needsInitialReadRetry = false
                presentation = next.withoutDismissed(dismissedByPlanId)
            }
        }
    }

    /** Hides the finished plan identified by [planId] through [updatedAtMs]; other finished plans stay visible. */
    fun dismissFinished(
        planId: String,
        updatedAtMs: Long,
    ) {
        val current = dismissedByPlanId[planId] ?: 0L
        if (updatedAtMs > current) {
            dismissedByPlanId = dismissedByPlanId + (planId to updatedAtMs)
        }
        presentation = presentation.withoutDismissed(dismissedByPlanId)
    }

    /**
     * Reads once, then re-reads after each event [isChange] accepts, until the stream ends or fails or [owns] stops
     * holding, so a holder that lost its account or runtime takes no further event from the stream.
     */
    @Suppress("TooGenericExceptionCaught") // A closed subscription is retried by the lifecycle owner.
    suspend fun <T : Any> observe(
        nextEvent: suspend () -> T?,
        isChange: (T) -> Boolean,
    ) {
        refresh()
        try {
            while (owns()) {
                val event = nextEvent() ?: return
                if (isChange(event)) refresh()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return
        }
    }

    /**
     * Re-reads every [intervalMs] while a plan is active, and retries a failed initial read with bounded exponential
     * backoff until one succeeds. Successful empty reads never poll. Exits immediately once [owns] stops holding.
     */
    suspend fun pollWhileActive(
        intervalMs: Long,
        initialRetryBaseMs: Long = INITIAL_PLAN_RETRY_BASE_MS,
        maxRetryMs: Long = INITIAL_PLAN_RETRY_MAX_MS,
    ) {
        var retryDelayMs = initialRetryBaseMs
        while (owns()) {
            snapshotFlow { !owns() || presentation.hasActivePlan || needsInitialReadRetry }.first { it }
            if (!owns()) return
            if (presentation.hasActivePlan) {
                retryDelayMs = initialRetryBaseMs
                delay(intervalMs)
            } else {
                delay(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(maxRetryMs)
            }
            refresh()
        }
    }

    /**
     * Drops finished cards locally once their 24-hour visibility window expires, without polling native storage while
     * no active plan is running. Exits immediately once [owns] stops holding.
     */
    suspend fun expireFinishedCards() {
        while (owns()) {
            val earliestExpiryMs =
                snapshotFlow {
                    if (!owns()) {
                        Long.MIN_VALUE
                    } else {
                        presentation.cards
                            .filterNot { it.phase.active }
                            .minOfOrNull { it.updatedAtMs + FINISHED_PLAN_VISIBLE_MS + 1L }
                    }
                }.mapNotNull { it }
                    .first()
            if (!owns() || earliestExpiryMs == Long.MIN_VALUE) return
            val remainingMs = (earliestExpiryMs - clockMillis()).coerceAtLeast(0L)
            if (remainingMs > 0L) delay(remainingMs)
            if (owns()) presentation = presentation.withoutExpiredFinished(clockMillis())
        }
    }
}

/** Drops finished cards dismissed at or after their `updatedAtMs`; active cards and other plans always stay. */
internal fun GroupInvitePlansPresentation.withoutDismissed(dismissed: Map<String, Long>) =
    copy(cards = cards.filter { it.phase.active || it.updatedAtMs > (dismissed[it.planId] ?: 0L) })

/** Drops finished cards whose 24-hour visibility window has elapsed at [nowMs]; active cards always stay. */
internal fun GroupInvitePlansPresentation.withoutExpiredFinished(nowMs: Long): GroupInvitePlansPresentation =
    copy(cards = cards.filter { it.phase.active || nowMs - it.updatedAtMs <= FINISHED_PLAN_VISIBLE_MS })

/**
 * Whether [event] can change this group's invite plans: a group state update or an invitation delivery change for
 * [accountRef] in [groupIdHex]. Unrelated groups, accounts and generic group events never trigger a read.
 */
internal fun MarmotEventFfi.changesInvitePlans(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    when (this) {
        is MarmotEventFfi.GroupStateUpdated ->
            accountLabel == accountRef && this.groupIdHex.equals(groupIdHex, ignoreCase = true)
        is MarmotEventFfi.InviteDeliveryChanged ->
            accountLabel == accountRef && delivery.groupIdHex.equals(groupIdHex, ignoreCase = true)
        else -> false
    }
