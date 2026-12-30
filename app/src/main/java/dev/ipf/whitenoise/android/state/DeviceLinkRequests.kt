package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.ui.devices.DeviceManagement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A link request on one of this installation's profiles, named by MDK's opaque prompt id. [open] says whether it
 * still needs this user or is still in progress; a settled request only reports its outcome. [repeated] says Link is
 * no longer offered for it, because its profile had more requests lately than one person linking would make.
 * [blockedSlot] names the sign-in of a request that was refused for it, until the user dismisses that notice.
 */
internal data class DeviceLinkRequest(
    val accountRef: String,
    val promptId: String,
    val requestedAtSeconds: Long,
    val open: Boolean = true,
    val comparing: Boolean = false,
    val repeated: Boolean = false,
    val blockedSlot: String? = null,
) {
    val id: Pair<String, String> get() = accountRef to promptId
}

/**
 * Whether a prompt still needs this user or is still in progress. A prompt that linked, was added by another device
 * or ended is settled and only reports its outcome.
 */
internal fun DeviceLinkPromptStateFfi.isOpen(): Boolean =
    when (this) {
        DeviceLinkPromptStateFfi.Preparing,
        is DeviceLinkPromptStateFfi.Comparing,
        DeviceLinkPromptStateFfi.CompetingRequests,
        is DeviceLinkPromptStateFfi.RateLimited,
        is DeviceLinkPromptStateFfi.CannotLink,
        DeviceLinkPromptStateFfi.UpdateNewDevice,
        DeviceLinkPromptStateFfi.UpdateThisDevice,
        DeviceLinkPromptStateFfi.TooManyDevices,
        DeviceLinkPromptStateFfi.Linking,
        -> true
        DeviceLinkPromptStateFfi.Linked,
        is DeviceLinkPromptStateFfi.AddedElsewhere,
        is DeviceLinkPromptStateFfi.Ended,
        -> false
    }

/**
 * Every link request across [snapshots] (one per profile), oldest first. This only reads: a request on a profile
 * that is not active is listed so the user can be told about it, and is answered only after that profile is activated
 * and its prompt re-read. A request still waiting for an answer on a profile in [repeatedAccounts] is marked repeated.
 */
internal fun deviceLinkRequests(
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
    repeatedAccounts: Set<String> = emptySet(),
): List<DeviceLinkRequest> =
    snapshots
        .flatMap { (accountRef, snapshot) ->
            snapshot.prompts.map { prompt ->
                DeviceLinkRequest(
                    accountRef,
                    prompt.promptId,
                    prompt.requestedAt.toLong(),
                    open = prompt.state.isOpen(),
                    comparing = prompt.state is DeviceLinkPromptStateFfi.Comparing,
                    repeated = accountRef in repeatedAccounts && prompt.state.isWaiting(),
                    blockedSlot = prompt.blockedSlot(),
                )
            }
        }.sortedWith(
            compareBy(DeviceLinkRequest::requestedAtSeconds)
                .thenBy(DeviceLinkRequest::accountRef)
                .thenBy(DeviceLinkRequest::promptId),
        )

/**
 * Which link request the chat list announces and which one the app shell presents. Nothing is presented on its own:
 * MDK's requests only feed the chat list's [notice], and a request is presented only when the user [open]s it there.
 * A presented request stays presented while MDK still lists it, through to its outcome, so a newer request never
 * replaces a comparison in progress. Closing the prompt only returns the request to the notice, and putting the notice
 * off hides that request until MDK drops it. Neither answers anything: declining is a separate native action.
 */
internal data class DeviceLinkRequestQueue(
    val requests: List<DeviceLinkRequest> = emptyList(),
    val presented: DeviceLinkRequest? = null,
    val dismissed: Set<Pair<String, String>> = emptySet(),
) {
    /**
     * The one request the chat list announces: an open request that is neither on screen nor put off, a repeated one
     * first and otherwise the oldest, so a burst of requests still makes one notice. Without one, it is the newest
     * request that was blocked, which can't be opened and only says why.
     */
    val notice: DeviceLinkRequest?
        get() {
            val announced = requests.filter { it.id != presented?.id && it.id !in dismissed }
            val open = announced.filter(DeviceLinkRequest::open).sortedByDescending(DeviceLinkRequest::repeated)
            return open.firstOrNull() ?: announced.lastOrNull { it.blockedSlot != null }
        }

    /** The queue after MDK's latest [requests]. Requests MDK no longer lists are forgotten. */
    fun offer(requests: List<DeviceLinkRequest>): DeviceLinkRequestQueue {
        val listed = requests.associateBy(DeviceLinkRequest::id)
        return DeviceLinkRequestQueue(
            requests = requests,
            presented = presented?.let { listed[it.id] },
            dismissed = dismissed.filterTo(mutableSetOf()) { it in listed },
        )
    }

    /**
     * The queue after the user tapped the notice for [request]. Only a request MDK still lists as open opens, never
     * while the shell is [blocked] and never over a request already on screen.
     */
    fun open(
        request: DeviceLinkRequest,
        blocked: Boolean,
    ): DeviceLinkRequestQueue {
        if (blocked || presented != null) return this
        val current = requests.firstOrNull { it.id == request.id && it.open }
        return current?.let { copy(presented = it, dismissed = dismissed - it.id) } ?: this
    }

    /** The queue after the user put the notice for [request] off: hidden until MDK drops it, and answered nothing. */
    fun dismiss(request: DeviceLinkRequest): DeviceLinkRequestQueue =
        if (requests.none { it.id == request.id }) this else copy(dismissed = dismissed + request.id)

    /** The queue after the user closed the presented request without answering it: it is announced again. */
    fun close(): DeviceLinkRequestQueue = copy(presented = null)
}

/**
 * Watches link requests on every signed-in profile for the app shell. It only reads MDK's snapshots: nothing is
 * answered here, and a request on a profile that is not active waits until the user activates that profile. Reads
 * happen when observation starts (which is each time the app returns to the foreground) and when MDK reports a
 * change, never on a timer of the watcher's own, so an expired request is never revived or extended by the host. The
 * one timed read is Review's: while a reviewed request is unchecked and the app is started, its profile is read
 * again until one read succeeds.
 *
 * MDK forgets a declined request at once and a settled one minutes after it settles. For one hour, the watcher
 * keeps when it first saw each refused request, including across process restarts. That is
 * all it needs to tell repeated requests apart; see [refusedLinkRequests].
 */
@Stable
@Suppress("TooManyFunctions")
internal class DeviceLinkRequestWatcher(
    private val readSnapshot: suspend (accountRef: String) -> DeviceLinkSnapshotFfi,
    private val owns: () -> Boolean = { true },
    private val canPresentOutcome: (String) -> Boolean = { true },
    private val nowMs: () -> Long = ::monotonicNowMs,
    private val historyNowMs: () -> Long = nowMs,
    private val records: DeviceLinkRequestRecords? = null,
    private val blockedNotices: BlockedLinkNotices? = null,
    private val beginLinkRead: (accountRef: String) -> ((Long) -> Unit)? = { null },
) {
    var snapshots by mutableStateOf<Map<String, DeviceLinkSnapshotFfi>>(emptyMap())
        private set

    /** Per profile, how many reads of it have succeeded and been published, so a caller can wait for a fresh one. */
    var successfulReads by mutableStateOf<Map<String, Long>>(emptyMap())
        private set

    /** Per profile, when [awaitingChatCount] saw its own link become Linked, by [monotonicNowMs]. */
    var linkedAwaitingCount by mutableStateOf<Map<String, Long>>(emptyMap())
        private set

    var queue by mutableStateOf(DeviceLinkRequestQueue())
        private set

    /** Whether the shell was last reported blocked, so a tap on the chat list's notice opens nothing until unlock. */
    var blocked by mutableStateOf(false)

    /** Per profile, when each refused request was first seen, by [historyNowMs]. */
    private var refused = records?.refused?.read().orEmpty()

    val attempts: DeviceLinkAttemptHistory? get() = records?.attempts

    /** Device management whose page closed during an action, kept so a reopened page shows that action. */
    var unfinishedManagement: DeviceManagement? = null

    private var watchedAccounts: Set<String>? = null

    /** How many command results each profile has had published, so a read begun before one can tell it is stale. */
    private var accepted = emptyMap<String, Long>()

    // Guards watcher state and active read tokens so account removals and read publications settle atomically.
    private val stateLock = Any()
    private val activeReads = mutableSetOf<InFlightRead>()

    // Runs between releasing stateLock in removeAccounts and committing record cleanup, so tests can interleave reads.
    @Volatile
    internal var beforeDurableRemovalForTests: (() -> Unit)? = null

    // Serializes read-and-publish so an older read can never replace a newer one.
    private val reads = Mutex()

    private class InFlightRead(
        val accounts: Set<String>,
    ) {
        val retiredAccounts = mutableSetOf<String>()
    }

    /** The prompt behind the presented request as MDK last described it, or null once MDK dropped it. */
    val presentedPrompt: DeviceLinkPromptFfi?
        get() = queue.presented?.let { request -> prompt(request.accountRef, request.promptId) }

    /** MDK's latest description of [promptId] on [accountRef], or null when it is not listed. */
    fun prompt(
        accountRef: String,
        promptId: String,
    ): DeviceLinkPromptFfi? = snapshots[accountRef]?.prompts?.firstOrNull { it.promptId == promptId }

    /**
     * Re-reads [accounts] and drops profiles no longer signed in. A profile whose read fails keeps its last
     * snapshot, so a transient failure never dismisses a comparison on screen.
     */
    suspend fun refresh(accounts: List<String>) {
        val inFlight = InFlightRead(accounts.toSet())
        synchronized(stateLock) { activeReads += inFlight }
        try {
            reads.withLock {
                val before = synchronized(stateLock) { accepted }
                val read = LinkedHashMap<String, DeviceLinkSnapshotFfi>(accounts.size)
                val reporters = HashMap<String, (Long) -> Unit>(accounts.size)
                for (account in accounts) {
                    if (synchronized(stateLock) { account in inFlight.retiredAccounts }) continue
                    val reporter = beginLinkRead(account)
                    read(account)?.let { snapshot ->
                        read[account] = snapshot
                        if (reporter != null) reporters[account] = reporter
                    }
                }
                val addedAwaiting =
                    synchronized(stateLock) {
                        activeReads -= inFlight
                        if (!owns()) return
                        val retained = accounts.filterNot { it in inFlight.retiredAccounts }
                        // A command result published meanwhile is newer than these reads, so it stays.
                        val fresh = read.filterKeys { it in retained && accepted[it] == before[it] }
                        successfulReads = successfulReads.counted(fresh.keys)
                        watchedAccounts = retained.toSet()
                        publish(snapshots.filterKeys { it in retained } + fresh)
                    }
                addedAwaiting.forEach { (account, linkedAtMs) -> reporters[account]?.invoke(linkedAtMs) }
            }
        } finally {
            synchronized(stateLock) { activeReads -= inFlight }
        }
    }

    /** Removes the wiped profile and retires reads started before the wipe without letting disk failures escape. */
    fun forgetAccount(accountRef: String) {
        synchronized(stateLock) {
            records?.attempts?.markPendingRemoval { it == accountRef }
            records?.refused?.markPendingRemoval { it == accountRef }
            retireInFlightReadsLocked { it == accountRef }
            refused = refused - accountRef
            accepted = accepted + (accountRef to (accepted[accountRef] ?: 0L) + 1L)
            watchedAccounts = watchedAccounts?.minus(accountRef)
            successfulReads = successfulReads - accountRef
            publish(snapshots - accountRef, persistRecords = false)
        }
        attempts?.forget(accountRef)
        records?.refused?.forgetAccount(accountRef)
    }

    /** Durably removes persisted and in-memory link-request records for every account [match] selects. */
    fun removeAccounts(match: AccountResidueMatch) {
        synchronized(stateLock) {
            records?.attempts?.markPendingRemoval(match::label)
            records?.refused?.markPendingRemoval(match::label)
            retireInFlightReadsLocked(match::label)
            val remainingRefused = refused.filterKeys { !match.label(it) }
            val remainingSnapshots = snapshots.filterKeys { !match.label(it) }
            val inMemoryChanged =
                remainingRefused.size != refused.size || remainingSnapshots.size != snapshots.size
            refused = remainingRefused
            watchedAccounts = watchedAccounts?.filterNotTo(mutableSetOf(), match::label)
            successfulReads = successfulReads.filterKeys { !match.label(it) }
            if (inMemoryChanged) publish(remainingSnapshots, persistRecords = false)
        }
        beforeDurableRemovalForTests?.invoke()
        records?.attempts?.removeAccounts(match::label)
        records?.refused?.removeAccounts(match::label)
    }

    /**
     * Re-reads [accountRef] alone. The host calls it after [accept], because the command's snapshot can be older
     * than a read MDK's change event already published, and no further event is due once a link has settled.
     */
    suspend fun reread(accountRef: String) {
        val inFlight = InFlightRead(setOf(accountRef))
        synchronized(stateLock) { activeReads += inFlight }
        try {
            reads.withLock {
                val before =
                    synchronized(stateLock) {
                        if (accountRef in inFlight.retiredAccounts) return
                        accepted[accountRef]
                    }
                val reporter = beginLinkRead(accountRef)
                val snapshot = read(accountRef)
                val addedAwaiting =
                    synchronized(stateLock) {
                        activeReads -= inFlight
                        val active = snapshot != null && owns() && accountRef !in inFlight.retiredAccounts
                        if (active && accepted[accountRef] == before) {
                            successfulReads = successfulReads.counted(setOf(accountRef))
                            publish(snapshots + (accountRef to snapshot))
                        } else {
                            emptyMap()
                        }
                    }
                addedAwaiting[accountRef]?.let { reporter?.invoke(it) }
            }
        } finally {
            synchronized(stateLock) { activeReads -= inFlight }
        }
    }

    /**
     * Applies a snapshot a command on [accountRef] returned, so the prompt updates without waiting for an event. A
     * read of that profile still in flight began before the command finished, so its result is dropped. Follow it
     * with [reread], which settles which of the two was newer.
     */
    fun accept(
        accountRef: String,
        snapshot: DeviceLinkSnapshotFfi,
        beforeCommand: DeviceLinkSnapshotFfi?,
    ) {
        val reporter = beginLinkRead(accountRef)
        val addedAwaiting =
            synchronized(stateLock) {
                if (!owns() || snapshots[accountRef] !== beforeCommand) return
                accepted = accepted + (accountRef to (accepted[accountRef] ?: 0L) + 1L)
                publish(snapshots + (accountRef to snapshot))
            }
        addedAwaiting[accountRef]?.let { reporter?.invoke(it) }
    }

    /**
     * Remembers that the user refused [request], before MDK is told. MDK then drops the request without saying why, and
     * its own event can remove it, and the screen that sent the command, before the command returns.
     */
    fun refuse(request: DeviceLinkRequest) {
        synchronized(stateLock) {
            if (!owns() || request.accountRef !in snapshots) return
            val seen = refused[request.accountRef].orEmpty()
            if (request.promptId in seen) return
            refused = refused + (request.accountRef to seen + (request.promptId to historyNowMs()))
            records?.refused?.write(refused)
            publish(snapshots)
        }
    }

    /** Re-evaluates settled outcomes after the active profile changes. */
    fun reoffer() = synchronized(stateLock) { publish(snapshots) }

    private fun retireInFlightReadsLocked(matches: (String) -> Boolean) {
        activeReads.forEach { read ->
            read.accounts.filter(matches).forEach { read.retiredAccounts += it }
        }
    }

    /** Presents [request] because the user tapped its notice. Nothing opens while the shell is blocked. */
    fun open(request: DeviceLinkRequest) {
        val opened =
            synchronized(stateLock) {
                val presented = queue.presented
                queue = queue.open(request, blocked)
                if (presented == null) queue.presented else null
            }
        opened?.let { attempts?.reviewed(it) }
    }

    /**
     * Puts the notice for [request] off until MDK drops it, without answering it. A blocked request's notice also stays
     * away for later requests of the same sign-in.
     */
    fun dismiss(request: DeviceLinkRequest) {
        val shouldMarkReviewed =
            synchronized(stateLock) {
                val open = queue.requests.any { it.id == request.id && it.open }
                queue = queue.dismiss(request)
                open
            }
        if (shouldMarkReviewed) attempts?.reviewed(request)
        request.blockedSlot?.takeIf(String::isNotEmpty)?.let { slot ->
            blockedNotices?.dismiss(request.accountRef, slot)
            reoffer()
        }
    }

    /** Closes the presented request without answering it; the chat list announces it again. */
    fun close() {
        synchronized(stateLock) { queue = queue.close() }
    }

    /** Closes [request] only if it is still the presented request, so a late failure never dismisses a newer one. */
    fun closeIfPresented(request: DeviceLinkRequest) {
        synchronized(stateLock) {
            if (queue.presented?.id == request.id) queue = queue.close()
        }
    }

    private fun publish(
        next: Map<String, DeviceLinkSnapshotFfi>,
        persistRecords: Boolean = true,
    ): Map<String, Long> {
        val now = nowMs()
        val previousAwaiting = linkedAwaitingCount
        val nextAwaiting = awaitingChatCount(snapshots, next, previousAwaiting, now)
        linkedAwaitingCount = nextAwaiting
        val historyTime = historyNowMs()
        val previous = refused
        val unreadAccounts = previous.filterKeys { it !in next && watchedAccounts?.contains(it) != false }
        refused = refusedLinkRequests(previous, next, historyTime) +
            unreadAccounts
                .mapValues { (_, prompts) ->
                    prompts.filterValues { historyTime - it in 0 until REPEATED_LINK_REQUEST_WINDOW_MS }
                }.filterValues { it.isNotEmpty() }
        if (persistRecords) {
            if (refused != previous) records?.refused?.write(refused)
            watchedAccounts?.let { accounts -> attempts?.observe(next, accounts) }
        }
        snapshots = next
        val repeated = repeatedLinkRequestAccounts(refused, next)
        val visible =
            deviceLinkRequests(next, repeated).map(::withoutDismissedBlock).filter { request ->
                val blocked = request.blockedSlot != null && request.id != queue.presented?.id
                request.open || blocked || canPresentOutcome(request.accountRef)
            }
        queue = queue.offer(visible)
        return nextAwaiting.filter { (account, linkedAt) -> previousAwaiting[account] != linkedAt }
    }

    /** [request], no longer announced as blocked once the user dismissed that notice for its sign-in. */
    private fun withoutDismissedBlock(request: DeviceLinkRequest): DeviceLinkRequest {
        val slot = request.blockedSlot ?: return request
        val dismissed = blockedNotices?.isDismissed(request.accountRef, slot) == true
        return if (dismissed) request.copy(blockedSlot = null) else request
    }

    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure keeps the prior snapshot.
    private suspend fun read(accountRef: String): DeviceLinkSnapshotFfi? =
        try {
            readSnapshot(accountRef)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
}

/** Returns the watched account label when [event] is a device-link change for one of [accounts]. */
internal fun deviceLinkRequestEventAccount(
    event: MarmotEventFfi,
    accounts: Collection<String>,
): String? = (event as? MarmotEventFfi.DeviceLinkChanged)?.accountLabel?.takeIf { it in accounts }

/** Re-reads the one profile [event] concerns, when it is a link change for a watched profile. */
internal suspend fun DeviceLinkRequestWatcher.onEvent(
    event: MarmotEventFfi,
    accounts: List<String>,
) {
    val account = deviceLinkRequestEventAccount(event, accounts) ?: return
    reread(account)
}

/** These read counts with one more successful read of each of [accounts]. */
private fun Map<String, Long>.counted(accounts: Set<String>): Map<String, Long> =
    this +
        accounts.associateWith { account ->
            (this[account] ?: 0L) + 1L
        }

/** Milliseconds from a monotonic clock, the one [DeviceLinkRequestWatcher.linkedAwaitingCount] is measured on. */
internal fun monotonicNowMs(): Long = System.nanoTime() / NANOS_PER_MILLI

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * Profiles whose own link just became Linked and that have no chat count from MDK yet, with when that was seen
 * ([nowMs]). MDK counts the chats a new device is still owed only once the approving device's chat inventory
 * arrives, which can follow its first Adds, so until then the chat list can only say chats are on their way. A
 * link already Linked when first read is not new, and the first count ends a profile's wait for good.
 */
internal fun awaitingChatCount(
    before: Map<String, DeviceLinkSnapshotFfi>,
    after: Map<String, DeviceLinkSnapshotFfi>,
    awaiting: Map<String, Long>,
    nowMs: Long,
): Map<String, Long> =
    after
        .mapNotNull { (account, snapshot) ->
            val wasLinking = before[account]?.newDevice.let { it != null && it !is NewDeviceLinkStateFfi.Linked }
            when {
                snapshot.newDevice !is NewDeviceLinkStateFfi.Linked -> null
                snapshot.chatProgress.any { it.onNewDevice } -> null
                wasLinking -> account to nowMs
                else -> awaiting[account]?.let { account to it }
            }
        }.toMap()

/** Share the foreground watcher with chat-list readers and discard its snapshots when the native runtime changes. */
internal fun WhiteNoiseAppState.runtimeLinkRequests() =
    derivedStateOf {
        val epoch = runtimeGeneration
        DeviceLinkRequestWatcher(
            readSnapshot = { account -> marmotIo { deviceLinkSnapshot(account) } },
            owns = { runtimeGeneration == epoch },
            canPresentOutcome = { account -> activeAccountRef == account },
            historyNowMs = System::currentTimeMillis,
            records = DeviceLinkRequestRecords(appContext),
            blockedNotices = AppBlockedLinkNotices(this),
            beginLinkRead = { account ->
                if (runtimeGeneration == epoch) maintenanceLifecycle.postLinkWatcherRead(account) else null
            },
        )
    }
