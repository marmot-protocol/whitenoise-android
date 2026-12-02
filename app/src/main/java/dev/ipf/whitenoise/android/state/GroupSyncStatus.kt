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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** What a chat shows about its sync, most severe first. */
internal enum class GroupSyncIndicator {
    /** A group-scoped history notice exists, or the group cannot be recovered. */
    MayBeMissing,

    /** MDK escalated an epoch stall this session: the group cannot catch up on its own. */
    Stalled,

    /** MDK recently refused an event because the group's deferred-message store is full. */
    Delayed,

    /** MDK is fetching this group's history. */
    CatchingUp,
}

/** Ordinary catch-up shorter than this shows nothing, so a quick sync never flickers a spinner. */
internal const val GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS = 3_000L

/** How long a catching-up read is believed without a newer one. */
internal const val GROUP_SYNC_READ_TRUST_MS = 120_000L

/** How often catching-up is re-read while some group is in it, inside [GROUP_SYNC_READ_TRUST_MS]. */
internal const val GROUP_SYNC_REREAD_MS = 90_000L

/** How long a failed read waits before trying again. */
internal const val GROUP_SYNC_READ_RETRY_MS = 30_000L

/**
 * How long one refusal keeps a group Behind. MDK redelivers a refused event about every five minutes while the group
 * stays at capacity (mdk#3591), so a still-full group is refused again well inside this window. If MDK stops
 * redelivering, Behind would clear after this window while the group is still full; recheck on MarmotKit updates.
 */
internal const val GROUP_SYNC_REFUSAL_TTL_MS = 15 * 60_000L

/** A flood of refusals for one group rewrites its timestamp at most this often. */
internal const val GROUP_SYNC_REFUSAL_THROTTLE_MS = 10_000L

/** MDK keeps one stall run going for a day; the escalation is not shown longer than that. */
internal const val GROUP_SYNC_STALL_TTL_MS = 24 * 60 * 60_000L

/**
 * One account's sync facts. [catchingUpSince] and [noticeGroups] come from MDK's recovery status read; [refusedAt]
 * and [stalledAt] come from events, which MDK cannot be asked for again. Group ids are lowercase hex; times are
 * [SystemClock.elapsedRealtime].
 */
@Immutable
internal data class GroupSyncFacts(
    val catchingUpSince: Map<String, Long> = emptyMap(),
    val readAt: Long? = null,
    val noticeGroups: Set<String> = emptySet(),
    val refusedAt: Map<String, Long> = emptyMap(),
    val stalledAt: Map<String, Long> = emptyMap(),
)

/** Whether the group has a group-scoped history notice in the latest successful read. */
internal fun GroupSyncFacts?.hasNotice(group: String): Boolean = this != null && group.lowercase() in noticeGroups

/** The group's live sync activity at [now], ignoring history notices; null when nothing is known to be wrong. */
internal fun GroupSyncFacts?.activity(
    groupIdHex: String,
    now: Long,
): GroupSyncIndicator? {
    val facts = this ?: return null
    val group = groupIdHex.lowercase()
    val stalled = facts.stalledAt[group]
    val refused = facts.refusedAt[group]
    val catchingUp = facts.catchingUpSince[group]
    val readFresh = facts.readAt != null && now - facts.readAt < GROUP_SYNC_READ_TRUST_MS
    return when {
        stalled != null && now - stalled < GROUP_SYNC_STALL_TTL_MS -> GroupSyncIndicator.Stalled
        refused != null && now - refused < GROUP_SYNC_REFUSAL_TTL_MS -> GroupSyncIndicator.Delayed
        catchingUp != null && readFresh && now - catchingUp >= GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS ->
            GroupSyncIndicator.CatchingUp
        else -> null
    }
}

/** What a chat row shows: a history notice or an unrecoverable group outranks live activity. */
internal fun GroupSyncFacts?.indicator(
    groupIdHex: String,
    unrecoverable: Boolean,
    now: Long,
): GroupSyncIndicator? =
    when {
        unrecoverable || hasNotice(groupIdHex) -> GroupSyncIndicator.MayBeMissing
        else -> activity(groupIdHex, now)
    }

/** The next moment after [now] at which [activity] can change without a new event or read. */
internal fun GroupSyncFacts.nextDeadline(now: Long): Long? =
    buildList {
        catchingUpSince.values.forEach { add(it + GROUP_SYNC_CATCHING_UP_DEBOUNCE_MS) }
        readAt?.let { add(it + GROUP_SYNC_READ_TRUST_MS) }
        refusedAt.values.forEach { add(it + GROUP_SYNC_REFUSAL_TTL_MS) }
        stalledAt.values.forEach { add(it + GROUP_SYNC_STALL_TTL_MS) }
    }.filter { it > now }.minOrNull()

/**
 * Owns per-group sync facts for every signed-in account. Events arrive from the process-wide runtime event loop,
 * including while the app is in the background, because an escalation is sent once and cannot be read back. The
 * recovery status read runs only while the app is visible. Event intake never waits on a native call.
 */
@Stable
internal class GroupSyncStatus(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private class ReadOwner(
        val accountRef: String,
    )

    private val lock = Any()
    private var readOwner: ReadOwner? = null
    private val readRequests = MutableStateFlow(0L)
    private val changes = MutableStateFlow(0L)

    var facts by mutableStateOf<Map<String, GroupSyncFacts>>(emptyMap())
        private set

    /** The time the presentation evaluates against; [runClock] advances it at each deadline. */
    var now by mutableLongStateOf(clock())
        private set

    val events =
        GroupSyncEventListener(::onRuntimeEvent) {
            synchronized(lock) {
                readOwner = null
                facts = emptyMap()
            }
            changes.update { it + 1 }
        }

    /** Sync facts observed for [accountRef], when any have been recorded. */
    fun factsFor(accountRef: String?): GroupSyncFacts? = accountRef?.let { facts[it] }

    /** The chat row's indicator for one group of [accountRef]. */
    fun rowIndicator(
        accountRef: String?,
        groupIdHex: String,
        unrecoverable: Boolean,
    ): GroupSyncIndicator? = factsFor(accountRef).indicator(groupIdHex, unrecoverable, now)

    /** Applies one runtime event from any account. Cheap and non-suspending; it runs on the shared event loop. */
    fun onRuntimeEvent(event: MarmotEventFfi) {
        when (event) {
            is MarmotEventFfi.GroupEvent -> onGroupEvent(event.accountLabel, event.groupIdHex.lowercase(), event.event)
            is MarmotEventFfi.EpochStallEscalated ->
                update(event.accountLabel) { facts ->
                    facts.copy(stalledAt = facts.stalledAt + (event.groupIdHex.lowercase() to clock()))
                }
            is MarmotEventFfi.RecoveryStatusChanged -> requestRead(event.accountLabel)
            is MarmotEventFfi.HistoryNoticesChanged -> requestRead(event.accountLabel)
            else -> Unit
        }
    }

    private fun onGroupEvent(
        accountRef: String,
        group: String,
        kind: GroupEventKindFfi,
    ) {
        when (kind) {
            is GroupEventKindFfi.TransportObjectResourceRefused -> {
                val at = clock()
                val last = factsFor(accountRef)?.refusedAt?.get(group)
                if (last == null || at - last >= GROUP_SYNC_REFUSAL_THROTTLE_MS) {
                    update(accountRef) { facts -> facts.copy(refusedAt = facts.refusedAt + (group to at)) }
                }
            }
            // A new epoch means the group moved again; a group still full or stalled reports it again.
            is GroupEventKindFfi.EpochChanged -> {
                val current = factsFor(accountRef)
                if (current != null && (group in current.refusedAt || group in current.stalledAt)) {
                    update(accountRef) { facts ->
                        facts.copy(refusedAt = facts.refusedAt - group, stalledAt = facts.stalledAt - group)
                    }
                }
            }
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
            if (accountRef !in facts) return
            facts = facts - accountRef
        }
        changes.update { it + 1 }
    }

    /**
     * Reads [accountRef]'s recovery status now, again on each change event, every [GROUP_SYNC_REREAD_MS] while a
     * group is catching up, and [GROUP_SYNC_READ_RETRY_MS] after a failure. A failed read hides catching-up but
     * keeps notices.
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
            applyRead(owner, status)
            val wait =
                when {
                    status == null -> GROUP_SYNC_READ_RETRY_MS
                    status.catchingUpGroupIdsHex.isNotEmpty() -> GROUP_SYNC_REREAD_MS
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

    private fun applyRead(
        owner: ReadOwner,
        status: AccountRecoveryStatusFfi?,
    ) {
        val at = clock()
        update(owner.accountRef, owner) { facts ->
            // A start from a read that is no longer trusted would skip the debounce for a new catch-up.
            val trusted = facts.readAt != null && at - facts.readAt < GROUP_SYNC_READ_TRUST_MS
            val since = if (trusted) facts.catchingUpSince else emptyMap()
            if (status == null) {
                facts.copy(catchingUpSince = emptyMap(), readAt = null)
            } else {
                facts.copy(
                    catchingUpSince =
                        status.catchingUpGroupIdsHex.associate { raw ->
                            val group = raw.lowercase()
                            group to (since[group] ?: at)
                        },
                    readAt = at,
                    noticeGroups = status.notices.mapNotNullTo(mutableSetOf()) { it.groupIdHex?.lowercase() },
                )
            }
        }
    }

    private fun requestRead(accountRef: String) {
        val current = synchronized(lock) { readOwner?.accountRef == accountRef }
        if (current) readRequests.update { it + 1 }
    }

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
