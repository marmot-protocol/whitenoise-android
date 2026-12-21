package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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

/**
 * Projects MDK's [plans] into cards. Active plans come first in MDK's order; the first one adds or is paused and later
 * ones without a batch in flight are queued. Finished plans with failures follow, newest first, while updated after
 * [dismissedThroughMs] and within [FINISHED_PLAN_VISIBLE_MS] of [nowMs]. [label] gives each failed person's name.
 */
internal fun projectInvitePlans(
    plans: List<AppInvitePlanFfi>,
    dismissedThroughMs: Long,
    nowMs: Long,
    label: (String) -> String,
): GroupInvitePlansPresentation {
    val active = plans.filter { it.status == AppInvitePlanStatusFfi.ACTIVE }.sortedBy { it.createdAtMs }
    val finished =
        plans
            .filter { it.showsFinishedFailures(dismissedThroughMs, nowMs) }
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
    dismissedThroughMs: Long,
    nowMs: Long,
): List<AppInvitePlanFfi> =
    plans.filter {
        it.status == AppInvitePlanStatusFfi.ACTIVE || it.showsFinishedFailures(dismissedThroughMs, nowMs)
    }

/** The people in [plans] whose failures a card may name, for resolving their labels before projection. */
internal fun failedPlanMembers(plans: List<AppInvitePlanFfi>): List<String> =
    plans.flatMap { plan ->
        plan.members.filter { it.status is AppInvitePlanMemberStatusFfi.Failed }.map { it.accountIdHex }
    }

private val AppInvitePlanMemberStatusFfi.stillAdding: Boolean
    get() = this == AppInvitePlanMemberStatusFfi.Pending || this == AppInvitePlanMemberStatusFfi.InFlight

private fun AppInvitePlanFfi.showsFinishedFailures(
    dismissedThroughMs: Long,
    nowMs: Long,
): Boolean {
    val updated = updatedAtMs.toLong()
    return (status == AppInvitePlanStatusFfi.COMPLETED_WITH_FAILURES || status == AppInvitePlanStatusFfi.FAILED) &&
        members.any { it.status is AppInvitePlanMemberStatusFfi.Failed } &&
        updated > dismissedThroughMs &&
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
    private val present: suspend (List<AppInvitePlanFfi>, Long) -> GroupInvitePlansPresentation,
    val owns: () -> Boolean,
) {
    var presentation by mutableStateOf(GroupInvitePlansPresentation())
        private set

    var dismissedThroughMs by mutableLongStateOf(0L)
        private set

    private val reads = Mutex()
    private val observerLock = Mutex()

    /** Runs [block] exclusively for this holder so overlapping transitions never open duplicate streams or pollers. */
    suspend fun runExclusiveObserver(block: suspend () -> Unit) {
        observerLock.withLock { block() }
    }

    /** Re-reads the plans; a failed advisory read keeps what is shown. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior state.
    suspend fun refresh() {
        reads.withLock {
            if (!owns()) return
            val next =
                try {
                    present(readPlans(), dismissedThroughMs)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    return
                }
            // A dismissal made while this read ran still applies to it.
            if (owns()) presentation = next.withoutFinishedThrough(dismissedThroughMs)
        }
    }

    /** Hides every finished plan shown now; a plan MDK updates later appears again. */
    fun dismissFinished() {
        val newest = presentation.cards.filterNot { it.phase.active }.maxOfOrNull { it.updatedAtMs } ?: return
        dismissedThroughMs = maxOf(dismissedThroughMs, newest)
        presentation = presentation.withoutFinishedThrough(dismissedThroughMs)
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
     * Re-reads every [intervalMs] only while a plan is active, so held, retried or failed batches that raise no event
     * still show. With no active plan it waits for one without reading. It reads MDK's local store and never sends.
     */
    suspend fun pollWhileActive(intervalMs: Long) {
        while (owns()) {
            snapshotFlow { presentation.hasActivePlan }.first { it }
            delay(intervalMs)
            refresh()
        }
    }
}

/** Drops finished cards last updated at or before [throughMs]; active cards always stay. */
internal fun GroupInvitePlansPresentation.withoutFinishedThrough(throughMs: Long): GroupInvitePlansPresentation =
    copy(cards = cards.filter { it.phase.active || it.updatedAtMs > throughMs })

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
