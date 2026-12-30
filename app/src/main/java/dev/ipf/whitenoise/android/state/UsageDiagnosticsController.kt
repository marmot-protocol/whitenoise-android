package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductAnalyticsActivityFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Observable projection of MDK's receipt; there is no Android-owned persistent consent flag. */
internal class UsageDiagnosticsController(
    private val flushTimeoutMs: Long = BACKGROUND_FLUSH_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var snapshot by mutableStateOf<UsageDiagnosticsSnapshot?>(null)
        private set
    private var writing by mutableStateOf(false)
    private var reading by mutableStateOf(false)
    var failed by mutableStateOf(false)
        private set
    val observations = ProductObservationGate()
    private val mutex = Mutex()

    @Volatile
    private var runtime: MarmotInterface? = null
    private var revision = 0L

    @Volatile
    private var foreground = false
    private var pendingChoice by mutableStateOf<Boolean?>(null)
    private val backgroundFlusher = BackgroundAnalyticsFlusher(flushTimeoutMs, ioDispatcher)
    private var auditSettingsEntry: Pair<Int, AuditDiagnosticsSettings>? = null

    /** Returns the audit settings controller for [generation], creating one via [create] when the runtime changes. */
    @Synchronized
    fun auditDiagnosticsSettings(
        generation: Int,
        create: () -> AuditDiagnosticsSettings,
    ): AuditDiagnosticsSettings {
        auditSettingsEntry?.takeIf { it.first == generation }?.let { return it.second }
        return create().also { auditSettingsEntry = generation to it }
    }

    /**
     * Whether the row must present work in place of a settled control.
     *
     * Writing always counts, because the reader is waiting on a choice they just made. A passive
     * re-read only counts while there is nothing to present yet — otherwise simply opening the
     * screen would swap every settled switch for an indicator and dim its text for as long as the
     * native read takes, which reads as the page assembling itself in front of the reader.
     */
    val busy: Boolean
        get() = writing || (reading && snapshot == null)

    val requiresChoice: Boolean
        get() = snapshot?.settings?.decision == UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED
    val granted: Boolean
        get() = !failed && pendingChoice == null && snapshot?.settings?.decision == UsageDiagnosticsDecisionFfi.GRANTED

    /** Optimistic switch presentation never grants collection before native persistence succeeds. */
    val selected: Boolean
        get() = !failed && (pendingChoice ?: granted)

    /** Records the immediate Activity edge before asynchronous MDK work or runtime construction. */
    fun setForeground(value: Boolean) {
        foreground = value
        observations.reset(value && granted && snapshot?.status?.productAnalytics == DiagnosticsExporterStatusFfi.READY)
        // Mutate state before invalidating so stale background requests cannot survive bg->fg->bg.
        if (value) backgroundFlusher.invalidate()
    }

    /** Resets stale UI/observation state before a replacement runtime can start. */
    fun bind(engine: MarmotInterface) {
        if (runtime === engine) return
        revision += 1
        runtime = engine
        snapshot = null
        pendingChoice = null
        failed = false
        observations.reset()
        // Mutate state before invalidating so any concurrent post-CAS recheck observes it.
        backgroundFlusher.invalidate()
    }

    /** Refreshes exporter status without allowing a stale read to overwrite a newer user decision. */
    suspend fun refresh(engine: MarmotInterface) {
        bind(engine)
        if (failed && pendingChoice != null) return
        update(engine, null)
    }

    /** Explicit grant/revocation is serialized with reads; failed persistence never leaves an active host sink. */
    suspend fun choose(
        engine: MarmotInterface,
        enabled: Boolean,
    ): Boolean {
        bind(engine)
        revision += 1
        pendingChoice = enabled
        observations.reset()
        backgroundFlusher.invalidate()
        return update(engine, enabled)
    }

    /** Keeps a failed toggle's intended value until its retry succeeds or the runtime is replaced. */
    suspend fun retry(engine: MarmotInterface) {
        val choice = pendingChoice
        if (choice == null) refresh(engine) else choose(engine, choice)
    }

    /** Records a native call as in flight, keeping a reader's own write distinct from a re-read. */
    private fun markInFlight(
        write: Boolean,
        inFlight: Boolean,
    ) {
        if (write) writing = inFlight else reading = inFlight
    }

    /** Serializes native receipt access and publishes only the current runtime's completed result. */
    private suspend fun update(
        engine: MarmotInterface,
        choice: Boolean?,
    ): Boolean {
        val capturedRevision = revision
        return mutex.withLock {
            if (runtime !== engine || revision != capturedRevision) return@withLock false
            val write = choice != null
            markInFlight(write, true)
            try {
                val result =
                    runCatchingCancellable {
                        withContext(ioDispatcher) {
                            if (choice == null) {
                                engine.usageDiagnosticsSnapshot()
                            } else {
                                engine.updateTelemetryConsent(choice)
                            }
                        }
                    }
                if (runtime !== engine || revision != capturedRevision) return@withLock false
                snapshot = result.getOrNull()
                failed = result.isFailure
                appStateDebug { usageDiagnosticsReceiptLog(write, snapshot) }
                if (result.isSuccess) pendingChoice = null
                val ready = granted && snapshot?.status?.productAnalytics == DiagnosticsExporterStatusFfi.READY
                if (choice != null || observations.ticket() == null || !ready) observations.reset(ready && foreground)
                if (!ready) backgroundFlusher.invalidate()
                if (ready) {
                    runCatchingCancellable {
                        withContext(ioDispatcher) {
                            engine.setProductAnalyticsActivity(
                                foregroundActivity(),
                            )
                        }
                    }
                }
                result.isSuccess
            } finally {
                markInFlight(write, false)
            }
        }
    }

    /**
     * Sends lifecycle edges off-main under [mutex], then runs MDK's explicit background flush outside
     * [mutex] with a bounded timeout so rapid foreground returns or consent updates are not stalled.
     */
    suspend fun activity(
        engine: MarmotInterface,
        activity: ProductAnalyticsActivityFfi,
    ) {
        val flushToken =
            mutex.withLock {
                if (runtime !== engine || !granted) return
                if (snapshot?.status?.productAnalytics != DiagnosticsExporterStatusFfi.READY) return
                val capturedGeneration = backgroundFlusher.currentGeneration()
                val currentActivity =
                    if (activity == ProductAnalyticsActivityFfi.ACCOUNT_CHANGED) {
                        activity
                    } else if (foreground) {
                        ProductAnalyticsActivityFfi.FOREGROUND
                    } else {
                        ProductAnalyticsActivityFfi.BACKGROUND
                    }
                val result =
                    runCatchingCancellable {
                        withContext(ioDispatcher) { engine.setProductAnalyticsActivity(currentActivity) }
                    }
                val backgroundSucceeded =
                    result.isSuccess && currentActivity == ProductAnalyticsActivityFfi.BACKGROUND
                if (backgroundSucceeded && canFlushBackground(engine, capturedGeneration)) {
                    capturedGeneration
                } else {
                    null
                }
            }
        if (flushToken != null) {
            backgroundFlusher.flush(engine, flushToken) { canFlushBackground(engine, flushToken) }
        }
    }

    /** Whether [engine] is still bound, backgrounded in [generation], consented, and ready to flush. */
    private fun canFlushBackground(
        engine: MarmotInterface,
        generation: Long,
    ): Boolean =
        runtime === engine &&
            backgroundFlusher.isCurrent(generation) &&
            !foreground &&
            granted &&
            snapshot?.status?.productAnalytics == DiagnosticsExporterStatusFfi.READY

    /** Resolves the latest Activity state, avoiding delayed foreground work after backgrounding. */
    private fun foregroundActivity(): ProductAnalyticsActivityFfi =
        if (foreground) ProductAnalyticsActivityFfi.FOREGROUND else ProductAnalyticsActivityFfi.BACKGROUND
}

/** Single-flight, bounded, cancellable runner for MDK's explicit background product-analytics flush. */
private class BackgroundAnalyticsFlusher(
    private val timeoutMs: Long,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val generation = AtomicLong(0L)
    private val activeFlush = AtomicReference<Job?>(null)

    /** Returns the current background-flush lifecycle generation. */
    fun currentGeneration(): Long = generation.get()

    /** Whether [capturedGeneration] has not been invalidated by a later lifecycle or consent edge. */
    fun isCurrent(capturedGeneration: Long): Boolean = generation.get() == capturedGeneration

    /** Invalidates pending and in-flight flushes; callers must publish invalidating state first. */
    fun invalidate() {
        generation.incrementAndGet()
        activeFlush.getAndSet(null)?.cancel()
    }

    /** Runs one bounded flush off-main without holding the controller mutex or cancelling callers. */
    suspend fun flush(
        engine: MarmotInterface,
        capturedGeneration: Long,
        canFlush: () -> Boolean,
    ) {
        coroutineScope {
            val job =
                launch(start = CoroutineStart.LAZY) {
                    withTimeoutOrNull(timeoutMs) {
                        runCatchingCancellable {
                            withContext(ioDispatcher) {
                                if (!isCurrent(capturedGeneration) || !canFlush()) return@withContext
                                engine.flushProductAnalytics()
                            }
                        }
                    }
                }
            if (!activeFlush.compareAndSet(null, job)) {
                job.cancel()
                return@coroutineScope
            }
            try {
                // Every invalidator writes state and advances generation before cancelling, closing the race.
                if (!isCurrent(capturedGeneration) || !canFlush()) return@coroutineScope
                job.start()
                job.join()
            } finally {
                job.cancel()
                activeFlush.compareAndSet(job, null)
            }
        }
    }
}

/** Upper bound on Android's explicit background flush, above MDK's 2-second internal flush timeout. */
private const val BACKGROUND_FLUSH_TIMEOUT_MS = 3_000L

/** Hex digits of a receipt revision a debug log may carry, enough to tell two revisions apart. */
private const val RECEIPT_REVISION_LOG_PREFIX = 12

/**
 * One debug line per completed receipt read or write, for reproducing an upgrade re-prompt (#2820).
 *
 * It carries only MDK's decision and revision hashes — no account, device or install identifier. The
 * registry revision is MDK's stored receipt value, so comparing the line before and after an update
 * shows whether a prompt followed a changed receipt or an unchanged receipt MDK no longer accepts.
 */
internal fun usageDiagnosticsReceiptLog(
    write: Boolean,
    snapshot: UsageDiagnosticsSnapshot?,
): String {
    val operation = if (write) "write" else "read"
    val settings = snapshot?.settings ?: return "usage_diagnostics_receipt op=$operation result=failed"
    return "usage_diagnostics_receipt op=$operation result=ok decision=${settings.decision} " +
        "policy=${settings.policyRevision.take(POLICY_REVISION_LOG_LIMIT)} " +
        "registry=${settings.registryRevision.take(RECEIPT_REVISION_LOG_PREFIX)} " +
        "exporter=${snapshot.status.productAnalytics}"
}

/** Longest policy label a debug log carries; MDK's labels are short constants such as `usage-diagnostics-v1`. */
private const val POLICY_REVISION_LOG_LIMIT = 40
