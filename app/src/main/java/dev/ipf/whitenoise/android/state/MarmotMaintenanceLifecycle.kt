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
        var operationWakes = 0
        var postLink = PostLinkWake()
    }

    private class PostLinkWake {
        var readSequence = 0L
        var appliedSequence = 0L
        var active = false
        var expiry: Job? = null
    }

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
        !appInForeground && activeWakeLeases.isEmpty() && slot.operationWakes == 0 && slot.postLink.expiry == null

    /** Updates foreground visibility and reconciles all eligible running accounts off-main. */
    fun setAppInForeground(foreground: Boolean) {
        val jobsToStart =
            synchronized(stateLock) {
                appInForeground = foreground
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
                        // Admitted work on a surviving account still owns its wake on this engine.
                        slot.postLink.expiry?.cancel()
                        slot.postLink = PostLinkWake()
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
        val (owner, sequence) =
            synchronized(stateLock) {
                val owner = slots[accountRef]?.postLink ?: return null
                owner to ++owner.readSequence
            }
        return { joining, receiving -> recordPostLinkActivity(accountRef, owner, sequence, joining, receiving) }
    }

    /**
     * Keeps a scheduled native operation awake for this account and waits for resume to reach MDK before admission.
     * Returns null if the account/runtime retired or the resume failed. The caller owns the operation timeout.
     */
    @Suppress("ReturnCount") // Both admission failures must leave the account wake count untouched.
    suspend fun <T : Any> withResumedAccount(
        runtime: MarmotInterface,
        accountRef: String,
        block: suspend () -> T,
    ): T? {
        val (slot, generation, jobs) =
            synchronized(stateLock) {
                if (currentRuntime !== runtime || !currentRuntimeStarted) return null
                val slot = slots[accountRef] ?: return null
                slot.operationWakes++
                Triple(slot, currentRuntimeGeneration, scheduleLocked())
            }
        return try {
            jobs.forEach(Job::start)
            synchronized(stateLock) { slot.job }?.join()
            withContext(ioDispatcher) {
                val resumed =
                    synchronized(stateLock) {
                        slots[accountRef] === slot &&
                            currentRuntimeGeneration == generation &&
                            currentRuntimeStarted &&
                            slot.applied == AppliedState.RESUMED
                    }
                if (resumed) block() else null
            }
        } finally {
            val jobsToStart =
                synchronized(stateLock) {
                    if (slots[accountRef] !== slot) {
                        emptyList()
                    } else {
                        slot.operationWakes--
                        scheduleLocked()
                    }
                }
            jobsToStart.forEach(Job::start)
        }
    }

    /** Applies the two reads together. An inconclusive pair leaves the last definitive report in effect. */
    private fun recordPostLinkActivity(
        accountRef: String,
        owner: PostLinkWake,
        sequence: Long,
        joining: Boolean?,
        receiving: Boolean?,
    ) {
        val active = joining == true || receiving == true
        val settled = joining == false && receiving == false
        val definitive = active || settled
        val jobsToStart =
            synchronized(stateLock) {
                if (!definitive || slots[accountRef]?.postLink !== owner || sequence <= owner.appliedSequence) return
                owner.appliedSequence = sequence
                if (active == owner.active) return
                owner.active = active
                owner.expiry?.cancel()
                owner.expiry = if (active) startPostLinkExpiry(accountRef, owner) else null
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Expires this activity without allowing later reads of the same active work to renew it. */
    private fun startPostLinkExpiry(
        accountRef: String,
        owner: PostLinkWake,
    ): Job =
        scope.launch(ioDispatcher) {
            delay(POST_LINK_WAKE_MILLIS)
            val jobsToStart =
                synchronized(stateLock) {
                    if (slots[accountRef]?.postLink !== owner || owner.expiry !== coroutineContext[Job]) return@launch
                    owner.expiry = null
                    scheduleLocked()
                }
            jobsToStart.forEach(Job::start)
        }

    /** Discards queued transitions and the timeout when the account or runtime retires. */
    private fun retireSlot(slot: AccountSlot) {
        slot.job?.cancel()
        slot.postLink.expiry?.cancel()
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
