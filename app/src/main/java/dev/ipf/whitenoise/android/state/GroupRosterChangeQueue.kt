package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

/** One account's app-owned member change queue for this group, until that account signs out or is wiped. */
internal data class GroupRosterQueueOwner(
    val accountRef: String,
    val groupIdHex: String,
    val memberChanges: Long,
) {
    // A visit owns the feedback, never the queue. Keep this out of the data class equality and hash.
    var feedbackVisit: Long? = null
        private set

    /** Capture the presenting account visit on a fresh owner before submitting its change. */
    fun forVisit(visit: Long): GroupRosterQueueOwner = apply { feedbackVisit = visit }
}

/**
 * One result per queued change. [stillSending] says for each whether MDK keeps it unconfirmed, so it has not failed. A
 * change that was never handed to MDK is not one of those, also when it was batched with one that was.
 */
internal data class GroupRosterChangeResult(
    val confirmed: List<Boolean>,
    val authorityUncertain: Boolean = false,
    val stillSending: List<Boolean> = confirmed.map { false },
) {
    /** Whether any of these changes is neither done nor still being sent. */
    val failed: Boolean get() = confirmed.zip(stillSending).any { (done, sending) -> !done && !sending }
}

/** A running turn may still shed local invite targets until its first handoff. */
internal class GroupRosterChangeTurn(
    val mutations: List<OptimisticGroupRosterMutation>,
    val pendingInvite: () -> OptimisticGroupRosterMutation.Invite?,
    val handoffInvite: () -> OptimisticGroupRosterMutation.Invite?,
    /** Takes back a handoff whose invitation did not reach native, so it can start over or be cancelled. */
    val returnInvite: () -> Unit,
)

private const val MAX_PENDING_ROSTER_CHANGES = 32

/**
 * Main-confined admission and serialization for confirmed member changes. Callers use the existing app mutation
 * scope. The native commit lock remains inside [submit]'s executor so roster ordering survives a caution prompt
 * without holding up other operations that use that lock.
 */
internal class GroupRosterChangeQueue {
    private class Ticket(
        mutation: OptimisticGroupRosterMutation,
        val waited: Boolean,
        val onStillSending: () -> Unit,
    ) {
        var mutation by mutableStateOf(mutation)
        var inviteHandedOff by mutableStateOf(false)
        val turn = CompletableDeferred<Unit>()
        var result: Boolean? = null
    }

    private class Lane {
        val tickets = mutableStateListOf<Ticket>()
        val projected by derivedStateOf { tickets.map(Ticket::mutation) }
        var executing by mutableStateOf(emptyList<Ticket>())
        var authorityUncertain = false
    }

    private val lanes = mutableStateMapOf<GroupRosterQueueOwner, Lane>()

    /** Returns the optimistic roster projection for the current account and group. */
    fun pending(owner: GroupRosterQueueOwner): List<OptimisticGroupRosterMutation> = lanes[owner]?.projected.orEmpty()

    /** Every group's pending changes by owner, for a lookup that spans groups. */
    val pendingByOwner: Map<GroupRosterQueueOwner, List<OptimisticGroupRosterMutation>>
        get() = lanes.mapValues { (_, lane) -> lane.projected }

    /** Bounds retained local work for one account and group. */
    fun canAdmit(owner: GroupRosterQueueOwner): Boolean {
        val pendingCount = lanes[owner]?.tickets?.size ?: 0
        return pendingCount < MAX_PENDING_ROSTER_CHANGES
    }

    /**
     * Publishes locally before invoking [onAdmitted]. The executor returns one outcome for every confirmed action, and
     * [onStillSending] runs before this one returns when MDK keeps this very change, also one sent by an earlier entry.
     */
    suspend fun submit(
        owner: GroupRosterQueueOwner,
        mutation: OptimisticGroupRosterMutation,
        onAdmitted: () -> Unit = {},
        onStillSending: () -> Unit = {},
        execute: suspend (GroupRosterChangeTurn, refreshAuthority: Boolean) -> GroupRosterChangeResult,
    ): Boolean {
        if (!canAdmit(owner)) return false
        val lane = lanes.getOrPut(owner, ::Lane)
        val ticket = Ticket(mutation, waited = lane.tickets.isNotEmpty(), onStillSending)
        lane.tickets += ticket
        try {
            onAdmitted()
            signalHead(lane)
            ticket.turn.await()
            ticket.result?.let { return it }
            val batch = batchAtHead(lane)
            lane.executing = batch
            try {
                val pendingInvite = {
                    if (lanes[owner] === lane && ticket.result == null && !ticket.inviteHandedOff) {
                        ticket.mutation as? OptimisticGroupRosterMutation.Invite
                    } else {
                        null
                    }
                }
                val turn =
                    GroupRosterChangeTurn(
                        batch.map(Ticket::mutation),
                        pendingInvite,
                        handoffInvite = { pendingInvite()?.also { ticket.inviteHandedOff = true } },
                        returnInvite = { ticket.inviteHandedOff = false },
                    )
                val result = execute(turn, ticket.waited || lane.authorityUncertain)
                check(result.confirmed.size == batch.size)
                lane.authorityUncertain = result.authorityUncertain
                batch.forEachIndexed { index, item ->
                    if (item.result == null) settle(lane, item, result.confirmed[index], result.stillSending[index])
                }
            } finally {
                val unconfirmed = batch.filter { it.result == null }
                if (unconfirmed.isNotEmpty()) lane.authorityUncertain = true
                unconfirmed.forEach { settle(lane, it, false) }
                lane.executing = emptyList()
            }
            return checkNotNull(ticket.result)
        } finally {
            if (ticket.result == null && ticket !in lane.executing) settle(lane, ticket, false)
            pruneOrSignal(owner, lane)
        }
    }

    /** Reports whether exactly this local recipient is still cancellable before handoff. */
    fun canCancelPendingInvite(
        owner: GroupRosterQueueOwner,
        memberIdHex: String,
    ): Boolean = lanes[owner]?.let { cancellableInvite(it, memberIdHex) } != null

    /** Retires only an unstarted local invite target. An accepted or ambiguous native action cannot be undone. */
    fun cancelPendingInvite(
        owner: GroupRosterQueueOwner,
        memberIdHex: String,
    ): Boolean {
        val lane = lanes[owner] ?: return false
        val match = cancellableInvite(lane, memberIdHex) ?: return false
        val invitation = match.mutation as OptimisticGroupRosterMutation.Invite
        val remaining = invitation.memberRefs.filterNot { it.equals(memberIdHex, ignoreCase = true) }
        if (remaining.isEmpty()) {
            settle(lane, match, false)
            pruneOrSignal(owner, lane)
        } else {
            match.mutation = invitation.copy(memberRefs = remaining)
        }
        return true
    }

    /**
     * Drops [accountRef]'s queued work, or every account's when it is null and the runtime ends. Already invoked work
     * still reports its original outcome. Every lane is removed before its waiting tickets settle, so none starts.
     */
    fun clear(accountRef: String? = null) {
        val owners = lanes.keys.filter { accountRef == null || it.accountRef == accountRef }
        for (lane in owners.mapNotNull(lanes::remove)) {
            lane.tickets.filterNot { it in lane.executing }.forEach { settle(lane, it, false) }
        }
    }

    /** Finds one owning ticket for a recipient that has not entered the native command. */
    private fun cancellableInvite(
        lane: Lane,
        memberIdHex: String,
    ): Ticket? =
        lane.tickets
            .singleOrNull { ticket ->
                (ticket.mutation as? OptimisticGroupRosterMutation.Invite)
                    ?.memberRefs
                    ?.any { it.equals(memberIdHex, ignoreCase = true) } == true
            }?.takeUnless(Ticket::inviteHandedOff)

    /** Coalesces adjacent removals without reordering invitations or role changes. */
    private fun batchAtHead(lane: Lane): List<Ticket> {
        val head = lane.tickets.first()
        return if (head.mutation is OptimisticGroupRosterMutation.Remove) {
            lane.tickets.takeWhile { it.mutation is OptimisticGroupRosterMutation.Remove }
        } else {
            listOf(head)
        }
    }

    /** Publishes the result, drops its optimistic ticket and wakes its waiting caller, told first of a kept change. */
    private fun settle(
        lane: Lane,
        ticket: Ticket,
        outcome: Boolean,
        stillSending: Boolean = false,
    ) {
        if (stillSending) ticket.onStillSending()
        ticket.result = outcome
        lane.tickets.remove(ticket)
        ticket.turn.complete(Unit)
    }

    /** Preserves an uncertain lane until a later command can recheck authoritative state. */
    private fun pruneOrSignal(
        owner: GroupRosterQueueOwner,
        lane: Lane,
    ) {
        if (lanes[owner] !== lane) return
        if (lane.tickets.isEmpty() && !lane.authorityUncertain) {
            lanes.remove(owner)
        } else {
            signalHead(lane)
        }
    }

    /** Starts only the first remaining ticket, and only after the current executor retires. */
    private fun signalHead(lane: Lane) {
        if (lane.executing.isEmpty()) {
            lane.tickets
                .firstOrNull()
                ?.turn
                ?.complete(Unit)
        }
    }
}

/** Lowercase ids of the groups where this account is still inviting [memberIdHex]. */
internal fun GroupRosterChangeQueue.groupsInviting(
    accountRef: String,
    memberChanges: Long,
    memberIdHex: String,
): Set<String> =
    pendingByOwner
        .filter { (owner, mutations) ->
            owner.accountRef == accountRef &&
                owner.memberChanges == memberChanges &&
                pendingGroupInviteRefs(emptyList(), mutations).any { it.equals(memberIdHex, ignoreCase = true) }
        }.keys
        .mapTo(mutableSetOf()) { it.groupIdHex.lowercase() }
