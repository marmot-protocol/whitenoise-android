package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private const val POST_LINK_WAKE_MILLIS = 10 * 60 * 1_000L
internal const val POST_LINK_PRE_INVENTORY_WAIT_MILLIS = 3 * 60 * 1_000L

/** Classified device-link snapshot state for process-owned post-link maintenance wakes. */
internal data class PostLinkLinkSignal(
    val active: Boolean,
    val inProgressLink: Boolean = false,
    val linkedAwaitingInventory: Boolean = false,
    val linkedAtMs: Long? = null,
)

/**
 * Pairs Marmot's per-account maintenance pause/resume calls with Android foreground, background,
 * and push/notification-wake lifecycle transitions (#3580).
 *
 * Each signed-in account reconciles independently on [ioDispatcher], so one stalled worker cannot
 * head-of-line block sibling accounts, and rapid foreground/background or wake edges converge
 * monotonically to the latest desired state without reordering.
 */
@Suppress("TooManyFunctions") // Lifecycle entry points and native transition ownership share one state lock.
internal class MarmotMaintenanceLifecycle(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    initialRuntime: MarmotInterface? = null,
    initialRuntimeGeneration: Int = 0,
    initialRuntimeStarted: Boolean = false,
    initialAccounts: Collection<String> = emptyList(),
    private val clockMs: () -> Long = ::monotonicNowMs,
) {
    private enum class AppliedState {
        RESUMED,
        PAUSED,
        UNCERTAIN,
    }

    private data class Step(
        val runtime: MarmotInterface,
        val generation: Int,
        val pause: Boolean,
    )

    private class AccountSlot {
        var applied: AppliedState = AppliedState.RESUMED
        var job: Job? = null
        val postLink = PostLinkWake()
    }

    private class PostLinkWake {
        var linkReadSequence = 0L
        var historyReadSequence = 0L
        var linkSequence = 0L
        var receivingSequence = 0L
        var active = false
        var exhausted = false
        var remainingWakeMs = POST_LINK_WAKE_MILLIS
        var backgroundSinceMs = 0L
        var expiry: Job? = null
        var sawInProgressLink = false
        var lastDirectActive = false
        var lastLinkedAwaitingInventory = false
        var lastReceiving = false
        var preInventoryConsumed = false
        var preInventoryExpiry: Job? = null
    }

    private data class PostLinkReadTicket(
        val owner: PostLinkWake,
        val linkSequence: Long,
        val historySequence: Long,
    )

    private val stateLock = Any()
    private var appInForeground: Boolean = false
    private val activeWakeLeases = LinkedHashSet<Any>()
    private var currentRuntime: MarmotInterface? = initialRuntime
    private var currentRuntimeGeneration: Int = initialRuntimeGeneration
    private var currentRuntimeStarted: Boolean = initialRuntimeStarted
    private var targetAccounts = LinkedHashSet(initialAccounts)
    private val slots =
        LinkedHashMap<String, AccountSlot>().apply {
            if (initialRuntime != null && initialRuntimeStarted) {
                targetAccounts.forEach { account -> put(account, AccountSlot()) }
            }
        }

    /** Account-specific work can keep this account awake without changing idle siblings. */
    private fun shouldPause(slot: AccountSlot): Boolean =
        !appInForeground &&
            activeWakeLeases.isEmpty() &&
            slot.postLink.expiry == null

    /** Updates foreground visibility and reconciles all eligible running accounts off-main. */
    fun setAppInForeground(foreground: Boolean) {
        val jobsToStart =
            synchronized(stateLock) {
                if (appInForeground != foreground) {
                    appInForeground = foreground
                    val now = clockMs()
                    slots.forEach { (accountRef, slot) -> syncPostLinkBudgetLocked(accountRef, slot.postLink, now) }
                }
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Records that [runtime] finished native `start()`, resetting per-account tracking for a new engine. */
    fun onRuntimeStarted(
        runtime: MarmotInterface,
        generation: Int,
        accounts: Collection<String>,
    ) {
        val jobsToStart =
            synchronized(stateLock) {
                if (currentRuntime !== runtime) {
                    slots.values.forEach(::retireSlot)
                    slots.clear()
                }
                currentRuntime = runtime
                currentRuntimeGeneration = generation
                currentRuntimeStarted = true
                val next = LinkedHashSet(accounts)
                targetAccounts = next
                val removed = slots.keys.filterNot { it in next }
                removed.forEach { account -> slots.remove(account)?.let(::retireSlot) }
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Clears tracking for [runtime] when it is torn down or replaced. */
    fun onRuntimeCleared(runtime: MarmotInterface?) {
        synchronized(stateLock) {
            if (runtime == null || currentRuntime === runtime) {
                slots.values.forEach(::retireSlot)
                slots.clear()
                currentRuntime = null
                currentRuntimeStarted = false
            }
        }
    }

    /**
     * Reconciles a generation bump (e.g. destructive account teardown) without assuming surviving
     * workers on the same [MarmotInterface] reset to resumed.
     */
    fun onRuntimeGenerationChanged(
        generation: Int,
        runtime: MarmotInterface?,
        started: Boolean,
    ) {
        val jobsToStart =
            synchronized(stateLock) {
                if (runtime !== currentRuntime) {
                    slots.values.forEach(::retireSlot)
                    slots.clear()
                } else {
                    slots.values.forEach { slot ->
                        slot.applied = AppliedState.UNCERTAIN
                        // Keep the original deadline for surviving work and discard outstanding activity reads.
                        slot.postLink.linkSequence = slot.postLink.linkReadSequence
                        slot.postLink.receivingSequence = slot.postLink.historyReadSequence
                    }
                }
                currentRuntime = runtime
                currentRuntimeGeneration = generation
                currentRuntimeStarted = started
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Updates the eligible signed-in account refs and reconciles additions/removals off-main. */
    fun onAccountsChanged(accounts: Collection<String>) {
        val jobsToStart =
            synchronized(stateLock) {
                val next = LinkedHashSet(accounts)
                targetAccounts = next
                val removed = slots.keys.filterNot { it in next }
                removed.forEach { account -> slots.remove(account)?.let(::retireSlot) }
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Acquires a ref-counted wake lease that resumes maintenance until [releaseWakeLease] is called. */
    fun acquireWakeLease(): Any {
        val lease = Any()
        val jobsToStart =
            synchronized(stateLock) {
                activeWakeLeases.add(lease)
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
        return lease
    }

    /** Releases [lease] and re-pauses maintenance if the app is backgrounded with no remaining wake leases. */
    fun releaseWakeLease(lease: Any) {
        val jobsToStart =
            synchronized(stateLock) {
                if (activeWakeLeases.remove(lease)) scheduleLocked() else emptyList()
            }
        jobsToStart.forEach(Job::start)
    }

    /**
     * Binds a paired join/import read to the current account and runtime. A retired owner or older result cannot change
     * the lease. Repeated progress cannot extend the cap until MDK reports that both signals have settled.
     */
    fun postLinkRead(accountRef: String): ((Boolean?, Boolean?) -> Unit)? {
        val report = postLinkSignalRead(accountRef) ?: return null
        return { joining, receiving -> report(joining?.let { PostLinkLinkSignal(active = it) }, receiving) }
    }

    /**
     * Binds a classified device-link snapshot and history-import read to the current account and runtime. Active
     * receiver handshake, move, chat-join, and bounded post-Linked pre-inventory states keep maintenance resumed under
     * the non-renewable background wake cap.
     */
    fun postLinkSignalRead(accountRef: String): ((PostLinkLinkSignal?, Boolean?) -> Unit)? {
        val ticket =
            synchronized(stateLock) {
                val owner = slots[accountRef]?.postLink ?: return null
                PostLinkReadTicket(owner, ++owner.linkReadSequence, ++owner.historyReadSequence)
            }
        return { signal, receiving -> recordPostLinkSignal(accountRef, ticket, signal, receiving) }
    }

    /**
     * Binds a foreground watcher snapshot read to the current account and link sequence before
     * reading MDK, so a later multi-account publish cannot overwrite a newer process observation.
     */
    fun postLinkWatcherRead(accountRef: String): ((Long) -> Unit)? {
        val (owner, linkSequence) =
            synchronized(stateLock) {
                val owner = slots[accountRef]?.postLink ?: return null
                owner to ++owner.linkReadSequence
            }
        return { linkedAtMs -> recordLinkedAwaitingInventory(accountRef, owner, linkSequence, linkedAtMs) }
    }

    /** Arms the bounded pre-inventory wake when the foreground watcher observes a fresh Linked transition. */
    private fun recordLinkedAwaitingInventory(
        accountRef: String,
        owner: PostLinkWake,
        linkSequence: Long,
        linkedAtMs: Long,
    ) {
        val jobsToStart =
            synchronized(stateLock) {
                if (slots[accountRef]?.postLink !== owner) return
                val fresher = linkSequence > owner.linkSequence
                val stillAwaiting = owner.lastLinkedAwaitingInventory && !owner.lastDirectActive
                if (!fresher && !stillAwaiting) return
                if (owner.preInventoryExpiry != null || owner.preInventoryConsumed) return
                val waitMs = (linkedAtMs + POST_LINK_PRE_INVENTORY_WAIT_MILLIS - clockMs()).coerceAtLeast(0L)
                if (waitMs <= 0L) return
                if (fresher) owner.linkSequence = linkSequence
                owner.sawInProgressLink = false
                owner.lastDirectActive = false
                owner.lastLinkedAwaitingInventory = true
                owner.preInventoryConsumed = true
                owner.preInventoryExpiry = startPreInventoryExpiry(accountRef, owner, waitMs)
                if (!setPostLinkActiveLocked(accountRef, owner, active = true, resetBudget = false)) return
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Applies the classified snapshot and import reads together, fencing each signal independently. */
    private fun recordPostLinkSignal(
        accountRef: String,
        ticket: PostLinkReadTicket,
        signal: PostLinkLinkSignal?,
        receiving: Boolean?,
    ) {
        val owner = ticket.owner
        val jobsToStart =
            synchronized(stateLock) {
                if (slots[accountRef]?.postLink !== owner) return
                if (!applyObservationsLocked(accountRef, ticket, signal, receiving)) return
                val effectiveJoining =
                    if (signal != null) owner.lastDirectActive || owner.preInventoryExpiry != null else null
                val effectiveReceiving = if (receiving != null) owner.lastReceiving else null
                val active = effectiveJoining == true || effectiveReceiving == true
                val settled = effectiveJoining == false && effectiveReceiving == false
                if (!active && !settled) return
                val definitiveSettlement = settled && !owner.lastLinkedAwaitingInventory
                if (!setPostLinkActiveLocked(accountRef, owner, active, resetBudget = definitiveSettlement)) return
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Records newer link or history observations in independent sequence order; returns false if both were stale. */
    private fun applyObservationsLocked(
        accountRef: String,
        ticket: PostLinkReadTicket,
        signal: PostLinkLinkSignal?,
        receiving: Boolean?,
    ): Boolean {
        val owner = ticket.owner
        val applyLink = signal != null && ticket.linkSequence > owner.linkSequence
        val applyReceiving = receiving != null && ticket.historySequence > owner.receivingSequence
        if (applyLink) {
            owner.linkSequence = ticket.linkSequence
            applyPostLinkSignalLocked(accountRef, owner, checkNotNull(signal), canSettle = receiving != null)
        }
        if (applyReceiving) {
            owner.receivingSequence = ticket.historySequence
            owner.lastReceiving = checkNotNull(receiving)
        }
        return applyLink || applyReceiving
    }

    /** Computes the pre-inventory wait duration [signal] would arm without mutating [owner]. */
    private fun pendingPreInventoryWaitMsLocked(
        owner: PostLinkWake,
        signal: PostLinkLinkSignal,
    ): Long {
        if (!signal.linkedAwaitingInventory || owner.preInventoryExpiry != null || owner.preInventoryConsumed) return 0L
        return when {
            owner.sawInProgressLink -> POST_LINK_PRE_INVENTORY_WAIT_MILLIS
            signal.linkedAtMs != null ->
                (signal.linkedAtMs + POST_LINK_PRE_INVENTORY_WAIT_MILLIS - clockMs()).coerceAtLeast(0L)
            else -> 0L
        }
    }

    /** Commits snapshot-derived transition state in link-sequence order. */
    private fun applyPostLinkSignalLocked(
        accountRef: String,
        owner: PostLinkWake,
        signal: PostLinkLinkSignal,
        canSettle: Boolean,
    ) {
        val pendingWaitMs = pendingPreInventoryWaitMsLocked(owner, signal)
        owner.lastDirectActive = signal.active
        owner.lastLinkedAwaitingInventory = signal.linkedAwaitingInventory
        when {
            signal.inProgressLink -> {
                if (!owner.active) {
                    owner.exhausted = false
                    owner.remainingWakeMs = POST_LINK_WAKE_MILLIS
                }
                owner.sawInProgressLink = true
                owner.preInventoryConsumed = false
                owner.preInventoryExpiry?.cancel()
                owner.preInventoryExpiry = null
            }
            signal.linkedAwaitingInventory -> {
                if (owner.preInventoryExpiry == null && pendingWaitMs > 0L) {
                    owner.sawInProgressLink = false
                    owner.preInventoryConsumed = true
                    owner.preInventoryExpiry = startPreInventoryExpiry(accountRef, owner, pendingWaitMs)
                }
            }
            else -> {
                owner.sawInProgressLink = false
                if (signal.active || canSettle) {
                    owner.preInventoryExpiry?.cancel()
                    owner.preInventoryExpiry = null
                }
            }
        }
    }

    /** Transitions [owner] active state, deferring the 10-minute wake countdown until backgrounded. */
    private fun setPostLinkActiveLocked(
        accountRef: String,
        owner: PostLinkWake,
        active: Boolean,
        resetBudget: Boolean,
    ): Boolean {
        if (resetBudget && !active) {
            owner.exhausted = false
            owner.remainingWakeMs = POST_LINK_WAKE_MILLIS
        }
        if (active == owner.active) return false
        owner.active = active
        if (active) {
            if (!appInForeground && !owner.exhausted && owner.expiry == null) {
                if (owner.remainingWakeMs <= 0L) {
                    owner.exhausted = true
                } else {
                    owner.backgroundSinceMs = clockMs()
                    owner.expiry = startPostLinkExpiry(accountRef, owner, owner.remainingWakeMs)
                }
            }
        } else {
            val running = owner.expiry
            if (running != null) {
                running.cancel()
                owner.expiry = null
                if (!resetBudget) {
                    val elapsed = (clockMs() - owner.backgroundSinceMs).coerceAtLeast(0L)
                    owner.remainingWakeMs = (owner.remainingWakeMs - elapsed).coerceAtLeast(0L)
                    if (owner.remainingWakeMs <= 0L) owner.exhausted = true
                }
            }
        }
        return true
    }

    /** Pauses the background wake countdown in foreground and resumes remaining budget upon backgrounding. */
    private fun syncPostLinkBudgetLocked(
        accountRef: String,
        owner: PostLinkWake,
        now: Long,
    ) {
        if (!owner.active) return
        if (appInForeground) {
            val running = owner.expiry ?: return
            running.cancel()
            owner.expiry = null
            val elapsed = (now - owner.backgroundSinceMs).coerceAtLeast(0L)
            owner.remainingWakeMs = (owner.remainingWakeMs - elapsed).coerceAtLeast(0L)
            if (owner.remainingWakeMs <= 0L) owner.exhausted = true
        } else if (!owner.exhausted && owner.expiry == null) {
            if (owner.remainingWakeMs <= 0L) {
                owner.exhausted = true
            } else {
                owner.backgroundSinceMs = now
                owner.expiry = startPostLinkExpiry(accountRef, owner, owner.remainingWakeMs)
            }
        }
    }

    /** Expires this activity without allowing later reads of the same active work to renew it. */
    private fun startPostLinkExpiry(
        accountRef: String,
        owner: PostLinkWake,
        durationMs: Long,
    ): Job =
        scope.launch(ioDispatcher) {
            delay(durationMs)
            val jobsToStart =
                synchronized(stateLock) {
                    if (slots[accountRef]?.postLink !== owner || owner.expiry !== coroutineContext[Job]) return@launch
                    owner.expiry = null
                    owner.remainingWakeMs = 0L
                    owner.exhausted = true
                    scheduleLocked()
                }
            jobsToStart.forEach(Job::start)
        }

    /** Ends the bounded post-Linked pre-inventory wait and settles the wake if no other work is active. */
    private fun startPreInventoryExpiry(
        accountRef: String,
        owner: PostLinkWake,
        durationMs: Long,
    ): Job =
        scope.launch(ioDispatcher) {
            delay(durationMs)
            val jobsToStart =
                synchronized(stateLock) {
                    if (
                        slots[accountRef]?.postLink !== owner ||
                        owner.preInventoryExpiry !== coroutineContext[Job]
                    ) {
                        return@launch
                    }
                    owner.preInventoryExpiry = null
                    if (owner.lastDirectActive || owner.lastReceiving) return@launch
                    if (!setPostLinkActiveLocked(accountRef, owner, active = false, resetBudget = false)) return@launch
                    scheduleLocked()
                }
            jobsToStart.forEach(Job::start)
        }

    /** Discards queued transitions and the timeout when the account or runtime retires. */
    private fun retireSlot(slot: AccountSlot) {
        slot.job?.cancel()
        slot.postLink.expiry?.cancel()
        slot.postLink.preInventoryExpiry?.cancel()
    }

    /** Launches lazy per-account reconcile jobs for any account whose applied state differs from desired. */
    private fun scheduleLocked(): List<Job> {
        if (currentRuntime == null || !currentRuntimeStarted || targetAccounts.isEmpty()) return emptyList()
        val toStart = ArrayList<Job>()
        targetAccounts.forEach { accountRef ->
            val slot = slots.getOrPut(accountRef) { AccountSlot() }
            val targetState = if (shouldPause(slot)) AppliedState.PAUSED else AppliedState.RESUMED
            if (slot.applied != targetState && slot.job == null) {
                val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { drainAccount(accountRef) }
                slot.job = job
                toStart.add(job)
            }
        }
        return toStart
    }

    /** Serializes pause/resume transitions for one [accountRef] until it converges to the latest desired state. */
    private suspend fun drainAccount(accountRef: String) {
        val currentJob = checkNotNull(coroutineContext[Job])
        var keepDraining = true
        while (keepDraining) {
            val step = nextStepLocked(accountRef, currentJob)
            if (step == null) {
                keepDraining = false
            } else {
                val outcome =
                    runCatchingCancellable(
                        onCancellation = {
                            synchronized(stateLock) {
                                val slot = slots[accountRef]
                                if (slot != null && slot.job === currentJob) slot.job = null
                            }
                        },
                    ) {
                        withContext(ioDispatcher) {
                            if (step.pause) {
                                step.runtime.pauseMaintenance(accountRef)
                            } else {
                                step.runtime.resumeMaintenance(accountRef)
                            }
                        }
                    }.onFailure { failure ->
                        val verb = if (step.pause) "pause" else "resume"
                        val accountPrefix = accountRef.take(8)
                        appStateDebug(failure) {
                            "maintenance $verb failed account=$accountPrefix: ${failure.readableMessage()}"
                        }
                    }
                keepDraining = settleStep(accountRef, step, currentJob, outcome.isSuccess)
            }
        }
    }

    /** Captures the next native transition for [accountRef] or releases its slot when converged. */
    private fun nextStepLocked(
        accountRef: String,
        currentJob: Job,
    ): Step? =
        synchronized(stateLock) {
            val runtime = currentRuntime
            val slot = slots[accountRef]
            if (slot == null || slot.job !== currentJob) return@synchronized null
            if (runtime == null || !currentRuntimeStarted) {
                slot.job = null
                return@synchronized null
            }
            val pause = shouldPause(slot)
            val targetState = if (pause) AppliedState.PAUSED else AppliedState.RESUMED
            if (slot.applied != targetState) {
                slot.applied = AppliedState.UNCERTAIN
                Step(runtime, currentRuntimeGeneration, pause)
            } else {
                slot.job = null
                null
            }
        }

    /** Records a successful step or stops retrying on failure unless desired state changed mid-call. */
    private fun settleStep(
        accountRef: String,
        step: Step,
        currentJob: Job,
        succeeded: Boolean,
    ): Boolean =
        synchronized(stateLock) {
            val slot = slots[accountRef]
            if (slot == null || slot.job !== currentJob) return@synchronized false
            val activeAccount = currentRuntime === step.runtime && currentRuntimeStarted
            val sameGeneration = currentRuntimeGeneration == step.generation
            if (succeeded) {
                if (activeAccount && sameGeneration) {
                    slot.applied = if (step.pause) AppliedState.PAUSED else AppliedState.RESUMED
                }
                true
            } else {
                val retry = activeAccount && (shouldPause(slot) != step.pause || !sameGeneration)
                if (!retry) slot.job = null
                retry
            }
        }
}
