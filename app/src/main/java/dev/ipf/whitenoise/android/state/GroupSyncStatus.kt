package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withTimeoutOrNull

/** The sync warnings a chat can show. */
internal enum class GroupSyncIndicator {
    /** A group-scoped history or recovery problem exists. */
    MayBeMissing,

    /** MDK escalated an epoch stall this session. */
    Stalled,
}

/** How often recovery notices are refreshed while MDK is still checking some group's history. */
internal const val GROUP_SYNC_REREAD_MS = 90_000L

/** How long a failed read waits before trying again. */
internal const val GROUP_SYNC_READ_RETRY_MS = 30_000L

/** MDK keeps one stall run going for a day; the escalation is not shown longer than that. */
internal const val GROUP_SYNC_STALL_TTL_MS = 24 * 60 * 60_000L

/** Maximum number of recently read chats whose confirmed epoch can reconcile queued stall events. */
internal const val MAX_GROUP_SYNC_PROGRESS_CHATS = 128

/** A single escalation, with its own identity even if another arrives in the same millisecond. */
@Immutable
internal class GroupSyncStall(
    val epoch: ULong,
    val reportedAt: Long,
)

/**
 * One account's sync facts. [noticeGroups] and [catchingUp] come from MDK's recovery status read; [readRequest] is
 * the read request that read began at, so a caller can tell a read that began after its own request from an older
 * one. [stalls] comes from one-time events. Group ids are lowercase hex. Times are
 * [SystemClock.elapsedRealtime].
 */
@Immutable
internal data class GroupSyncFacts(
    val noticeGroups: Set<String> = emptySet(),
    val stalls: Map<String, GroupSyncStall> = emptyMap(),
    val catchingUp: Boolean = false,
    val readRequest: Long = NO_RECOVERY_READ,
)

/** [GroupSyncFacts.readRequest] before any recovery status read has succeeded. */
internal const val NO_RECOVERY_READ = -1L

/** What MDK's recovery status says about message recovery since a caller's read request. */
internal enum class MessageRecoveryEvidence {
    /** No read that began at or after the request has succeeded yet. */
    Unknown,

    /** MDK still lists a group or the inbox as catching up on history. */
    Outstanding,

    /** MDK lists nothing catching up. */
    Settled,
}

/**
 * Message recovery as of reads that began at or after [readFloor]. A null floor, or only older reads, is
 * [MessageRecoveryEvidence.Unknown]:
 * a chat-list window, a group update or a catch-up return never stands in for this read.
 */
internal fun GroupSyncFacts?.messageRecovery(readFloor: Long?): MessageRecoveryEvidence =
    when {
        this == null || readFloor == null || readRequest < readFloor -> MessageRecoveryEvidence.Unknown
        catchingUp -> MessageRecoveryEvidence.Outstanding
        else -> MessageRecoveryEvidence.Settled
    }

/** Whether the group has a group-scoped history notice in the latest successful read. */
internal fun GroupSyncFacts?.hasNotice(group: String): Boolean = this != null && group.lowercase() in noticeGroups

/** The group's unexpired stall at [now]. History notices are checked separately. */
internal fun GroupSyncFacts?.activity(
    groupIdHex: String,
    now: Long,
): GroupSyncIndicator? {
    val stall = this?.stalls?.get(groupIdHex.lowercase()) ?: return null
    return GroupSyncIndicator.Stalled.takeIf { now - stall.reportedAt < GROUP_SYNC_STALL_TTL_MS }
}

/** The next moment after [now] at which [activity] can change without a new event or read. */
internal fun GroupSyncFacts.nextDeadline(now: Long): Long? =
    stalls.values
        .map { it.reportedAt + GROUP_SYNC_STALL_TTL_MS }
        .filter { it > now }
        .minOrNull()

/**
 * Owns per-group sync facts for every signed-in account. Events arrive from the process-wide runtime event loop,
 * including while the app is in the background, because an escalation is sent once and cannot be read back. The
 * recovery status read runs only while the app is visible. Event intake never waits on a native call.
 */
@Stable
internal class GroupSyncStatus(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val currentRuntimeGeneration: () -> Int = { 0 },
) {
    private class ReadOwner(
        val accountRef: String,
    )

    /** The chat, runtime and stall observed before the convergence read can suspend. */
    internal class ProgressRead(
        val accountRef: String,
        val group: String,
        val runtimeGeneration: Int,
        val groupOwner: Any,
        val observedStall: GroupSyncStall?,
    )

    private val lock = Any()
    private var readOwner: ReadOwner? = null
    private val progress = GroupProgressEvidence()
    private val readRequests = MutableStateFlow(0L)
    private val changes = MutableStateFlow(0L)
    private val relayEventsMutable = MutableStateFlow(0L)

    /** Moves after every change to [facts]. */
    val factChanges = changes.asStateFlow()

    /** Monotonic wake counter bumped on runtime relay/recovery/error events for immediate health resampling. */
    val relayEvents = relayEventsMutable.asStateFlow()

    var facts by mutableStateOf<Map<String, GroupSyncFacts>>(emptyMap())
        private set

    /** The time the presentation evaluates against; [runClock] advances it at each deadline. */
    var now by mutableLongStateOf(clock())
        private set

    val events =
        GroupSyncEventListener(::onRuntimeEvent) {
            synchronized(lock) {
                readOwner = null
                progress.clear()
                facts = emptyMap()
            }
            changes.update { it + 1 }
        }

    /** Sync facts observed for [accountRef], when any have been recorded. */
    fun factsFor(accountRef: String?): GroupSyncFacts? = accountRef?.let { facts[it] }

    /** Captures the same ownership boundary even when the process event stream has yet to record a stall. */
    fun captureGroupProgressRead(
        accountRef: String,
        groupIdHex: String,
        runtimeGeneration: Int,
    ): ProgressRead =
        synchronized(lock) {
            val group = groupIdHex.lowercase()
            val groupOwner = progress.readOwners.getOrPut(accountRef to group, ::Any)
            ProgressRead(accountRef, group, runtimeGeneration, groupOwner, factsFor(accountRef)?.stalls?.get(group))
        }

    /**
     * Keeps an owned epoch for queued events and clears only its captured stall after advancement.
     * Returns true when another read must capture a newly recorded stall that this answer has already passed.
     */
    fun confirmGroupProgress(
        read: ProgressRead,
        epoch: ULong?,
    ): Boolean {
        if (epoch == null) return false
        val group = read.group
        val key = read.accountRef to group
        val runtimeGeneration = read.runtimeGeneration
        var rereadNeeded = false
        update(read.accountRef) { current ->
            val stall = current.stalls[group]
            if (
                progress.readOwners[key] !== read.groupOwner ||
                runtimeGeneration != currentRuntimeGeneration()
            ) {
                return@update current
            }
            if (stall !== read.observedStall) {
                rereadNeeded = stall != null && epoch > stall.epoch
                return@update current
            }
            val confirmed = progress.confirmed[key]
            if (confirmed == null || confirmed.runtimeGeneration != runtimeGeneration || epoch > confirmed.epoch) {
                progress.confirmed.put(key, ConfirmedProgress(epoch, runtimeGeneration))
            }
            current.afterGroupProgress(group, epoch)
        }
        return rereadNeeded
    }

    /** Applies one runtime event from any account. Cheap and non-suspending; it runs on the shared event loop. */
    fun onRuntimeEvent(event: MarmotEventFfi) {
        fun requestRead(accountRef: String) {
            val isVisible = synchronized(lock) { readOwner?.accountRef == accountRef }
            if (isVisible) requestRecoveryRead()
        }

        when (event) {
            is MarmotEventFfi.GroupJoined -> {
                val group = event.groupIdHex.lowercase()
                update(event.accountLabel) { facts ->
                    // A rejoin replaces the local copy, which can start below the epoch the previous copy reached.
                    progress.retire(event.accountLabel to group)
                    facts.copy(stalls = facts.stalls - group)
                }
            }
            is MarmotEventFfi.GroupEvent -> {
                val change = event.event
                if (change is GroupEventKindFfi.EpochChanged) {
                    val group = event.groupIdHex.lowercase()
                    update(event.accountLabel) { facts ->
                        // After a rollback the higher epoch is no longer progress that can outrank a later stall.
                        if (change.to < change.from) progress.retire(event.accountLabel to group)
                        facts.afterGroupProgress(group, change.to)
                    }
                }
            }
            is MarmotEventFfi.EpochStallEscalated -> {
                val group = event.groupIdHex.lowercase()
                update(event.accountLabel) { facts ->
                    val confirmed = progress.confirmed[event.accountLabel to group]
                    if (confirmed?.isAheadOf(event.stalledEpoch, currentRuntimeGeneration()) == true) {
                        return@update facts
                    }
                    facts.afterStall(group, event.stalledEpoch, clock())
                }
            }
            is MarmotEventFfi.RecoveryStatusChanged -> {
                requestRead(event.accountLabel)
                relayEventsMutable.update { it + 1L }
            }
            is MarmotEventFfi.RelayHealthChanged,
            is MarmotEventFfi.AccountError,
            -> relayEventsMutable.update { it + 1L }
            is MarmotEventFfi.HistoryNoticesChanged -> requestRead(event.accountLabel)
            else -> Unit
        }
    }

    /** Fences the pending visible read during account teardown, leaving warnings intact until removal commits. */
    fun invalidateRead(accountRef: String) {
        synchronized(lock) {
            if (readOwner?.accountRef == accountRef) readOwner = null
        }
    }

    /** Drops sync facts after the account has been signed out or removed. */
    fun forgetAccount(accountRef: String) {
        synchronized(lock) {
            if (readOwner?.accountRef == accountRef) readOwner = null
            progress.retireAccount(accountRef)
            if (accountRef !in facts) return
            facts = facts - accountRef
        }
        changes.update { it + 1 }
    }

    /** Retires evidence from a removed local copy before a fresh Welcome can reuse its group id. */
    fun forgetGroupProgress(
        accountRef: String,
        groupIdHex: String,
    ) {
        synchronized(lock) { progress.retire(accountRef to groupIdHex.lowercase()) }
    }

    /**
     * Reads [accountRef]'s recovery status now, again on each change event, every [GROUP_SYNC_REREAD_MS] while a
     * group or the inbox is catching up, and [GROUP_SYNC_READ_RETRY_MS] after a failure. A failed read keeps the
     * last notices.
     */
    suspend fun runReads(
        accountRef: String,
        read: suspend () -> AccountRecoveryStatusFfi,
    ) {
        val owner = ReadOwner(accountRef)
        synchronized(lock) { readOwner = owner }
        while (true) {
            val request = readRequests.value
            val status = runCatchingCancellable { read() }.getOrNull()
            if (status != null) {
                update(owner.accountRef, owner) { facts ->
                    facts.afterRecoveryRead(status, request) { readRequests.value == request }
                }
            }
            val wait =
                when {
                    status == null -> GROUP_SYNC_READ_RETRY_MS
                    status.isCatchingUp() -> GROUP_SYNC_REREAD_MS
                    else -> null
                }
            if (wait == null) {
                readRequests.first { it != request }
            } else {
                withTimeoutOrNull(wait) { readRequests.first { it != request } }
            }
        }
    }

    /** Advances [now] at each deadline and after each change, so time-bounded states settle without polling. */
    suspend fun runClock() {
        while (true) {
            val version = changes.value
            val current = clock()
            now = current
            val deadline = facts.values.mapNotNull { it.nextDeadline(current) }.minOrNull()
            if (deadline == null) {
                changes.first { it != version }
            } else {
                withTimeoutOrNull(deadline - current) { changes.first { it != version } }
            }
        }
    }

    /**
     * Asks the visible account's read loop for a fresh recovery status read and returns the floor a read must have
     * begun at to count as evidence for the caller. The floor always moves, so a read that began earlier never counts;
     * a read loop that has not started yet begins at the floor.
     */
    fun requestRecoveryRead(): Long = readRequests.updateAndGet { it + 1 }

    private fun update(
        accountRef: String,
        owner: ReadOwner? = null,
        change: (GroupSyncFacts) -> GroupSyncFacts,
    ) {
        synchronized(lock) {
            if (owner != null && readOwner !== owner) return
            val before = facts[accountRef] ?: GroupSyncFacts()
            val after = change(before)
            if (after == before) return
            facts = facts + (accountRef to after)
        }
        changes.update { it + 1 }
    }
}

/** Each stall recorded for the chat, starting with the current one, so an open chat can check it once. */
internal fun GroupSyncStatus.recordedStalls(
    accountRef: String,
    groupIdHex: String,
): Flow<GroupSyncStall> {
    val group = groupIdHex.lowercase()
    return factChanges.map { factsFor(accountRef)?.stalls?.get(group) }.distinctUntilChanged().mapNotNull { it }
}

/** What open-chat reads have proved about each chat's progress. Use only while holding the owner's lock. */
private class GroupProgressEvidence {
    val readOwners = BoundedEntryCache<Pair<String, String>, Any>(MAX_GROUP_SYNC_PROGRESS_CHATS)
    val confirmed = BoundedEntryCache<Pair<String, String>, ConfirmedProgress>(MAX_GROUP_SYNC_PROGRESS_CHATS)

    /** Drops the chat's confirmed epoch and disowns reads still in flight. */
    fun retire(key: Pair<String, String>) {
        readOwners.remove(key)
        confirmed.remove(key)
    }

    /** Retires every chat of an account that has been signed out or removed. */
    fun retireAccount(accountRef: String) {
        readOwners.removeAll { (account, _) -> account == accountRef }
        confirmed.removeAll { (account, _) -> account == accountRef }
    }

    /** Retires everything when the event stream restarts. */
    fun clear() {
        readOwners.clear()
        confirmed.clear()
    }
}

/** The highest epoch a read confirmed, valid only for the runtime that answered it. */
private class ConfirmedProgress(
    val epoch: ULong,
    val runtimeGeneration: Int,
) {
    /** Whether this runtime already observed progress past the reported stall. */
    fun isAheadOf(
        stallEpoch: ULong,
        generation: Int,
    ): Boolean = runtimeGeneration == generation && epoch > stallEpoch
}

/** Records a stall reported at [reportedAt] unless a later epoch is already known to have stalled. */
private fun GroupSyncFacts.afterStall(
    group: String,
    epoch: ULong,
    reportedAt: Long,
): GroupSyncFacts {
    val stall = stalls[group]
    return if (stall == null || epoch >= stall.epoch) {
        copy(stalls = stalls + (group to GroupSyncStall(epoch, reportedAt)))
    } else {
        this
    }
}

/** Settles this group's warning only after an epoch beyond the one that stalled. */
private fun GroupSyncFacts.afterGroupProgress(
    group: String,
    epoch: ULong,
): GroupSyncFacts {
    val stall = stalls[group] ?: return this
    return if (epoch > stall.epoch) copy(stalls = stalls - group) else this
}

/** A newer request invalidates just the catch-up verdict, leaving independently sampled notices available. */
private fun GroupSyncFacts.afterRecoveryRead(
    status: AccountRecoveryStatusFfi,
    request: Long,
    isLatest: () -> Boolean,
): GroupSyncFacts {
    val notices = status.notices.mapNotNullTo(mutableSetOf()) { it.groupIdHex?.lowercase() }
    return if (isLatest()) {
        copy(noticeGroups = notices, catchingUp = status.isCatchingUp(), readRequest = request)
    } else {
        copy(noticeGroups = notices)
    }
}

/** Whether MDK lists a group or the inbox as still catching up on history. */
private fun AccountRecoveryStatusFfi.isCatchingUp(): Boolean = catchingUpGroupIdsHex.isNotEmpty() || inboxCatchingUp
