package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.coroutines.coroutineContext

// Maximum number of `groupMembers` FFI roster reads running at once from the
// chat-list projection. Keeps large accounts from flooding IO at startup while
// still letting shared-group snapshots materialize in the background.
private const val MEMBER_FETCH_FANOUT = 4
private const val MEMBER_FETCH_INITIAL_RETRY_DELAY_MS = 250L
private const val MEMBER_FETCH_MAX_RETRY_DELAY_MS = 300_000L
internal const val MEMBER_FETCH_MAX_BACKOFF_TIER = 11
private const val LOG_GROUP_ID_CHARS = 8

internal fun memberSnapshotRetryDelayMillis(backoffTier: Int): Long {
    var delayMs = MEMBER_FETCH_INITIAL_RETRY_DELAY_MS
    repeat(backoffTier.coerceIn(0, MEMBER_FETCH_MAX_BACKOFF_TIER)) {
        delayMs = nextRetryBackoffMillis(delayMs, MEMBER_FETCH_MAX_RETRY_DELAY_MS)
    }
    return delayMs
}

/** Controller inputs the member-fetch owner reads at call time. */
internal interface ChatListMemberFetchesHost {
    val accountRef: String?
    val bindEpoch: Long
    val memberCacheEpoch: Long
    val memberCacheLifetime: StalenessGuard
    val recomputeScope: CoroutineScope

    /** Group ids of the rows currently materialized in the chat list. */
    val chatRowGroupIds: List<String>

    fun isActiveBindEpoch(epoch: Long): Boolean

    fun memberSnapshotNeedsFetch(groupIdHex: String): Boolean

    fun hasChatRow(groupIdHex: String): Boolean

    /** Publishes a fetched roster through the controller's lifetime-guarded cache writer. */
    fun publishFetchedMemberSnapshot(
        groupIdHex: String,
        members: List<AppGroupMemberRecordFfi>,
        epoch: Long,
        cacheEpoch: Long,
    )

    fun advanceMemberSnapshotsRevision()
}

/**
 * The chat list's member-snapshot fetch scheduler: which groups have a roster read in flight, waiting on a
 * backoff retry, failed, or terminally failed, and the bounded pool that runs the reads.
 */
@Suppress("TooManyFunctions") // ChatsController and its topic files reach this state only through this API.
internal class ChatListMemberFetches(
    private val host: ChatListMemberFetchesHost,
    private val memberSnapshotLoader: suspend (String, String) -> List<AppGroupMemberRecordFfi>,
    private val memberSnapshotRetryDelay: (Int) -> Long,
) {
    // Tracks groups whose member fetch is currently in flight, preventing
    // duplicate FFI work for the same group. Entries are added in
    // [schedulePendingMemberFetches] and removed in the same coroutine's
    // `finally`. Failed or transiently-empty loads schedule a backoff retry;
    // `bind()` clears the set alongside the cache to reset both at once.
    private val inFlightMemberFetches = mutableSetOf<String>()
    private val inFlightCompletions = mutableMapOf<String, CompletableDeferred<Boolean>>()

    // Exponential-backoff tier per group for roster reads that fail or return a
    // roster too incomplete to cache (e.g. empty while catch-up is still
    // materializing members). The tier is capped, while retries continue until
    // a roster lands or the group/account lifecycle ends, so Unknown cannot
    // become permanent after a finite retry budget.
    private val memberFetchRetryBackoffTierByGroup = mutableMapOf<String, Int>()
    private val memberFetchRetryJobsByGroup = mutableMapOf<String, Job>()
    private val failedMemberFetches = mutableSetOf<String>()
    private val terminalMemberFetches = mutableSetOf<String>()

    // A self-only direct roster gets one dedicated confirmation read before it
    // becomes authoritative. Keep this separate from the general backoff tier:
    // an earlier error or empty read must not consume the self-only grace retry.
    private val selfOnlyDirectGraceRetryGroups = mutableSetOf<String>()

    // Widening member snapshots to every group makes the chat-list projection
    // much more useful, but the app should not start one roster FFI call per
    // group on large accounts. Keep at most one fetch in flight per group while
    // bounding simultaneous FFI/IO work across all groups.
    private val memberFetchGate = Semaphore(MEMBER_FETCH_FANOUT)

    /** Groups whose last roster read failed and has not yet landed; read-only view. */
    val failedGroupIds: Set<String> get() = failedMemberFetches

    fun isInFlight(groupIdHex: String): Boolean = groupIdHex in inFlightMemberFetches

    fun isTerminal(groupIdHex: String): Boolean = groupIdHex in terminalMemberFetches

    fun hasActiveRetry(groupIdHex: String): Boolean = memberFetchRetryJobsByGroup[groupIdHex]?.isActive == true

    /** Whether a read is running or a backoff retry is waiting for this group. */
    fun isFetchPending(groupIdHex: String): Boolean = isInFlight(groupIdHex) || hasActiveRetry(groupIdHex)

    fun isSelfOnlyDirectGraceElapsed(groupIdHex: String): Boolean = groupIdHex in selfOnlyDirectGraceRetryGroups

    fun noteSelfOnlyDirectRoster(groupIdHex: String) {
        selfOnlyDirectGraceRetryGroups.add(groupIdHex)
    }

    /**
     * Waits the first retry delay for those of [groupIds] whose last read returned only this account, then
     * returns the ones still without a roster, whose next read is final. They count as in flight while they
     * wait, so no other read takes that final one early. Their mark is renewed because [retainOnly] drops it
     * for chats without a row. While other readers hold every one of them, their reads are awaited instead.
     * Empty when no group is left to read or the account changed.
     */
    suspend fun awaitSelfOnlyDirectConfirmation(groupIds: Set<String>): Set<String> {
        val epoch = host.bindEpoch
        val elapsed = groupIds.filter { isSelfOnlyDirectGraceElapsed(it) && host.memberSnapshotNeedsFetch(it) }
        val selfOnly = awaitOtherReaders(elapsed)
        if (selfOnly.isEmpty() || !host.isActiveBindEpoch(epoch)) return emptySet()
        val claimed = selfOnly.filterNot(::isInFlight)
        markInFlight(claimed)
        val claims = claimed.associateWith(inFlightCompletions::get)
        try {
            delay(memberSnapshotRetryDelay(0))
        } finally {
            // Compared by claim, not by epoch: a rebind that keeps the loaded chats keeps their claims as well.
            claims.forEach { (id, claim) -> if (inFlightCompletions[id] === claim) finishInFlight(id, read = false) }
        }
        if (!host.isActiveBindEpoch(epoch)) return emptySet()
        return selfOnly
            .filterTo(linkedSetOf(), host::memberSnapshotNeedsFetch)
            .also { selfOnlyDirectGraceRetryGroups.addAll(it) }
    }

    /**
     * Waits while other readers hold every one of [groupIds], and returns those they did not read: a reader
     * that only waited, or left, hands its chat over, but a read that failed is not repeated.
     */
    private suspend fun awaitOtherReaders(groupIds: List<String>): List<String> {
        var unread = groupIds
        while (unread.isNotEmpty() && unread.all(::isInFlight)) {
            val claims = unread.associateWith(inFlightCompletions::getValue)
            val read = claims.filterValues { it.await() }.keys
            unread = unread.filter { it !in read && host.memberSnapshotNeedsFetch(it) }
        }
        return unread
    }

    /**
     * Claims [groupIds] for a roster read started outside the scheduler, such as the initial member load.
     * The caller must release each claim with [finishInFlight] once that read publishes or fails.
     */
    fun markInFlight(groupIds: Collection<String>) {
        groupIds.forEach { groupIdHex ->
            inFlightMemberFetches.add(groupIdHex)
            inFlightCompletions.putIfAbsent(groupIdHex, CompletableDeferred())
        }
    }

    /**
     * The claims now held on [groupIds]. Each completes with whether it ended as a real read, even a failed one, rather
     * than being left or discarded.
     */
    fun claimsOf(groupIds: Collection<String>): Map<String, Deferred<Boolean>> =
        groupIds
            .mapNotNull { id -> inFlightCompletions[id]?.let { id to it } }
            .toMap()

    /** Releases a claim taken by [markInFlight]; [read] is false when its holder left or its result was discarded. */
    fun finishInFlight(
        groupIdHex: String,
        read: Boolean = true,
    ) {
        inFlightMemberFetches.remove(groupIdHex)
        inFlightCompletions.remove(groupIdHex)?.complete(read)
    }

    /** Releases the claims taken by [markInFlight] for [groupIds]. */
    fun finishInFlight(
        groupIds: Iterable<String>,
        read: Boolean = true,
    ) {
        groupIds.forEach { finishInFlight(it, read) }
    }

    /** Suspends until any currently in-flight roster fetch for [groupIds] completes or is cancelled. */
    suspend fun awaitInFlight(groupIds: Collection<String>) {
        val pending = groupIds.mapNotNull { inFlightCompletions[it] }
        pending.forEach { it.await() }
    }

    /** Runs [action] under the controller-wide permit pool shared by every roster read. */
    suspend fun <T> withPermit(action: suspend () -> T): T = memberFetchGate.withPermit { action() }

    /** Drops a group's retry, backoff, failure and self-only-grace state once its roster is settled or removed. */
    fun forget(groupIdHex: String) {
        cancelMemberSnapshotRetry(groupIdHex)
        memberFetchRetryBackoffTierByGroup.remove(groupIdHex)
        failedMemberFetches.remove(groupIdHex)
        selfOnlyDirectGraceRetryGroups.remove(groupIdHex)
    }

    /** Lets open pickers reread unresolved off-window groups after a roster update, including failed first reads. */
    var invalidationRevision by mutableLongStateOf(0L)
        private set

    /** Resets a group invalidated by a live update; its backoff tier survives, unlike [forget]. */
    fun forgetForInvalidation(groupIdHex: String) {
        cancelMemberSnapshotRetry(groupIdHex)
        failedMemberFetches.remove(groupIdHex)
        selfOnlyDirectGraceRetryGroups.remove(groupIdHex)
        invalidationRevision += 1L
    }

    /** Drops retry, backoff, failure and grace state for every group outside [liveGroupIds]. */
    fun retainOnly(liveGroupIds: Set<String>) {
        selfOnlyDirectGraceRetryGroups.retainAll(liveGroupIds)
        memberFetchRetryJobsByGroup.keys
            .filterNot { it in liveGroupIds }
            .toList()
            .forEach(::cancelMemberSnapshotRetry)
        memberFetchRetryBackoffTierByGroup.keys.retainAll(liveGroupIds)
        failedMemberFetches.retainAll(liveGroupIds)
    }

    /** Resets every group's fetch state with the backing projection. */
    fun clear() {
        inFlightMemberFetches.clear()
        inFlightCompletions.values.forEach { it.complete(false) }
        inFlightCompletions.clear()
        memberFetchRetryJobsByGroup.values.forEach(Job::cancel)
        memberFetchRetryJobsByGroup.clear()
        memberFetchRetryBackoffTierByGroup.clear()
        failedMemberFetches.clear()
        terminalMemberFetches.clear()
        selfOnlyDirectGraceRetryGroups.clear()
    }

    fun requestMemberSnapshots(groupIds: Iterable<String>) {
        schedulePendingMemberFetches(groupIds)
    }

    private fun cancelMemberSnapshotRetry(groupIdHex: String) {
        memberFetchRetryJobsByGroup.remove(groupIdHex)?.cancel()
    }

    fun retryMemberSnapshots(groupIds: Iterable<String>) {
        val targets = groupIds.distinct().toList()
        targets.forEach(::cancelMemberSnapshotRetry)
        if (failedMemberFetches.removeAll(targets.toSet())) host.advanceMemberSnapshotsRevision()
        schedulePendingMemberFetches(targets)
    }

    /** Starts bounded roster reads stamped with both binding and cache lifetimes. */
    @Suppress("TooGenericExceptionCaught") // A failed read of any kind must reschedule instead of dropping the group.
    fun schedulePendingMemberFetches(groupIds: Iterable<String> = host.chatRowGroupIds) {
        val account = host.accountRef ?: return
        val epoch = host.bindEpoch
        val cacheEpoch = host.memberCacheEpoch
        val liveGroupIds = host.chatRowGroupIds.toSet()
        val pending =
            groupIds
                .asSequence()
                .distinct()
                .filter { it in liveGroupIds }
                .filter { host.memberSnapshotNeedsFetch(it) }
                .filterNot { it in inFlightMemberFetches }
                .filterNot { hasActiveRetry(it) }
                .filterNot { it in terminalMemberFetches }
                .toList()
        if (pending.isEmpty()) return
        if (failedMemberFetches.removeAll(pending.toSet())) host.advanceMemberSnapshotsRevision()
        markInFlight(pending)
        pending.forEach { groupIdHex ->
            host.recomputeScope.launch {
                try {
                    memberFetchGate.withPermit {
                        if (!host.isActiveBindEpoch(epoch)) return@withPermit
                        val members = memberSnapshotLoader(account, groupIdHex)
                        host.publishFetchedMemberSnapshot(
                            groupIdHex = groupIdHex,
                            members = members,
                            epoch = epoch,
                            cacheEpoch = cacheEpoch,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (throwable: Throwable) {
                    chatsDebug(throwable) {
                        "member fetch failed group=${groupIdHex.take(LOG_GROUP_ID_CHARS)}: " +
                            (throwable.message ?: throwable.javaClass.simpleName)
                    }
                    if (host.isActiveBindEpoch(epoch)) {
                        markMemberSnapshotFetchFailed(groupIdHex, throwable)
                        scheduleMemberSnapshotRetry(groupIdHex, epoch)
                    }
                } finally {
                    // Only mutate the in-flight set if this job still
                    // belongs to the current bind. A later bind() has
                    // already cleared the set; removing again would be
                    // a no-op but obscures the invariant.
                    if (host.isActiveBindEpoch(epoch)) {
                        finishInFlight(groupIdHex, read = host.memberCacheLifetime.isCurrent(cacheEpoch))
                        if (
                            !host.memberCacheLifetime.isCurrent(cacheEpoch) &&
                            host.memberSnapshotNeedsFetch(groupIdHex)
                        ) {
                            // The chat list can be hidden behind an open
                            // conversation while the system-share picker is
                            // visible. Retry the invalidated targeted fetch
                            // directly: recompute() deliberately skips member
                            // fan-out while hidden, and the picker's effect key
                            // is unchanged until a roster lands.
                            schedulePendingMemberFetches(listOf(groupIdHex))
                        }
                    }
                }
            }
        }
    }

    fun markMemberSnapshotFetchFailed(
        groupIdHex: String,
        throwable: Throwable? = null,
    ) {
        if (throwable != null && isTerminalMemberFetchFailure(throwable)) terminalMemberFetches += groupIdHex
        if (failedMemberFetches.add(groupIdHex)) host.advanceMemberSnapshotsRevision()
    }

    fun scheduleMemberSnapshotRetry(
        groupIdHex: String,
        epoch: Long,
    ) {
        memberFetchRetryJobsByGroup[groupIdHex]?.let { existing ->
            if (existing.isActive) return
            memberFetchRetryJobsByGroup.remove(groupIdHex)
        }
        val backoffTier = memberFetchRetryBackoffTierByGroup.getOrDefault(groupIdHex, 0)
        val shouldRetry =
            host.isActiveBindEpoch(epoch) &&
                groupIdHex !in terminalMemberFetches &&
                host.memberSnapshotNeedsFetch(groupIdHex) &&
                host.hasChatRow(groupIdHex)
        if (!shouldRetry) return
        memberFetchRetryBackoffTierByGroup[groupIdHex] =
            if (backoffTier >= MEMBER_FETCH_MAX_BACKOFF_TIER) {
                MEMBER_FETCH_MAX_BACKOFF_TIER
            } else {
                backoffTier + 1
            }
        val readsFinalList = isSelfOnlyDirectGraceElapsed(groupIdHex)
        val retryJob =
            host.recomputeScope.launch(start = CoroutineStart.LAZY) {
                val currentJob = coroutineContext[Job]
                val shouldFetch =
                    try {
                        delay(memberSnapshotRetryDelay(backoffTier))
                        awaitTurnForRetry(groupIdHex, readsFinalList)
                        host.isActiveBindEpoch(epoch) &&
                            host.memberSnapshotNeedsFetch(groupIdHex) &&
                            host.hasChatRow(groupIdHex)
                    } finally {
                        if (memberFetchRetryJobsByGroup[groupIdHex] === currentJob) {
                            memberFetchRetryJobsByGroup.remove(groupIdHex)
                        }
                    }
                if (shouldFetch) schedulePendingMemberFetches(listOf(groupIdHex))
            }
        memberFetchRetryJobsByGroup[groupIdHex] = retryJob
        retryJob.start()
    }

    /**
     * Waits until no other reader holds [groupIdHex]: a reader may leave or fail, so a due retry outlasts its
     * claim. Unless the retry was scheduled for the final read ([readsFinalList]), a list with only this account
     * that arrived since then makes its read the final one, so it waits the first retry delay again.
     */
    private suspend fun awaitTurnForRetry(
        groupIdHex: String,
        readsFinalList: Boolean,
    ) {
        var delayed = readsFinalList
        while (isInFlight(groupIdHex) || (!delayed && isSelfOnlyDirectGraceElapsed(groupIdHex))) {
            if (isInFlight(groupIdHex)) {
                awaitInFlight(listOf(groupIdHex))
            } else {
                delayed = true
                delay(memberSnapshotRetryDelay(0))
            }
        }
    }
}
