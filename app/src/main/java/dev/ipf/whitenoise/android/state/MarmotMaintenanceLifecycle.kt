package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Pairs Marmot's per-account maintenance pause/resume calls with Android foreground, background,
 * and push/notification-wake lifecycle transitions (#3580).
 *
 * Each signed-in account reconciles independently on [ioDispatcher], so one stalled worker cannot
 * head-of-line block sibling accounts, and rapid foreground/background or wake edges converge
 * monotonically to the latest desired state without reordering.
 */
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
    }

    private val stateLock = Any()
    private var appInForeground: Boolean = false
    private val activeWakeLeases = LinkedHashSet<Any>()
    private var currentRuntime: MarmotInterface? = initialRuntime
    private var currentRuntimeGeneration: Int = initialRuntimeGeneration
    private var currentRuntimeStarted: Boolean = initialRuntimeStarted
    private var targetAccounts = LinkedHashSet(initialAccounts)
    private val slots = LinkedHashMap<String, AccountSlot>()

    private val desiredPausedLocked: Boolean
        get() = !appInForeground && activeWakeLeases.isEmpty()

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
                    slots.values.forEach { it.job?.cancel() }
                    slots.clear()
                }
                currentRuntime = runtime
                currentRuntimeGeneration = generation
                currentRuntimeStarted = true
                val next = LinkedHashSet(accounts)
                targetAccounts = next
                val removed = slots.keys.filterNot { it in next }
                removed.forEach { slots.remove(it)?.job?.cancel() }
                scheduleLocked()
            }
        jobsToStart.forEach(Job::start)
    }

    /** Clears tracking for [runtime] when it is torn down or replaced. */
    fun onRuntimeCleared(runtime: MarmotInterface?) {
        synchronized(stateLock) {
            if (runtime == null || currentRuntime === runtime) {
                slots.values.forEach { it.job?.cancel() }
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
                    slots.values.forEach { it.job?.cancel() }
                    slots.clear()
                } else {
                    slots.values.forEach { it.applied = AppliedState.UNCERTAIN }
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
                removed.forEach { slots.remove(it)?.job?.cancel() }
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

    /** Launches lazy per-account reconcile jobs for any account whose applied state differs from desired. */
    private fun scheduleLocked(): List<Job> {
        if (currentRuntime == null || !currentRuntimeStarted || targetAccounts.isEmpty()) return emptyList()
        val targetState = if (desiredPausedLocked) AppliedState.PAUSED else AppliedState.RESUMED
        val toStart = ArrayList<Job>()
        targetAccounts.forEach { accountRef ->
            val slot = slots.getOrPut(accountRef) { AccountSlot() }
            if (slot.applied != targetState && slot.job?.isActive != true) {
                val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { drainAccount(accountRef) }
                slot.job = job
                toStart.add(job)
            }
        }
        return toStart
    }

    /** Serializes pause/resume transitions for one [accountRef] until it converges to the latest desired state. */
    private suspend fun drainAccount(accountRef: String) {
        val currentJob = coroutineContext[Job]
        try {
            var keepDraining = true
            while (keepDraining) {
                val step = nextStepLocked(accountRef, currentJob)
                if (step == null) {
                    keepDraining = false
                } else {
                    val outcome =
                        runCatchingCancellable {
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
        } catch (cancelled: CancellationException) {
            synchronized(stateLock) {
                val slot = slots[accountRef]
                if (slot != null && slot.job === currentJob) slot.job = null
                if (accountRef !in targetAccounts && slot?.job == null) slots.remove(accountRef)
            }
            throw cancelled
        }
    }

    /** Captures the next native transition for [accountRef] or releases its slot when converged. */
    private fun nextStepLocked(
        accountRef: String,
        currentJob: Job?,
    ): Step? =
        synchronized(stateLock) {
            val runtime = currentRuntime
            val slot = slots[accountRef]
            val eligible = runtime != null && currentRuntimeStarted && accountRef in targetAccounts && slot != null
            val pause = desiredPausedLocked
            val targetState = if (pause) AppliedState.PAUSED else AppliedState.RESUMED
            if (eligible && slot!!.applied != targetState) {
                slot.applied = AppliedState.UNCERTAIN
                Step(runtime!!, currentRuntimeGeneration, pause)
            } else {
                if (slot != null && slot.job === currentJob) slot.job = null
                if (accountRef !in targetAccounts && slot?.job == null) slots.remove(accountRef)
                null
            }
        }

    /** Records a successful step or stops retrying on failure unless desired state changed mid-call. */
    private fun settleStep(
        accountRef: String,
        step: Step,
        currentJob: Job?,
        succeeded: Boolean,
    ): Boolean =
        synchronized(stateLock) {
            val activeAccount = currentRuntime === step.runtime && currentRuntimeStarted && accountRef in targetAccounts
            val sameGeneration = currentRuntimeGeneration == step.generation
            if (succeeded) {
                if (activeAccount && sameGeneration) {
                    slots[accountRef]?.applied = if (step.pause) AppliedState.PAUSED else AppliedState.RESUMED
                }
                true
            } else {
                val retry = activeAccount && (desiredPausedLocked != step.pause || !sameGeneration)
                if (!retry) {
                    slots[accountRef]?.takeIf { it.job === currentJob }?.job = null
                }
                retry
            }
        }
}
