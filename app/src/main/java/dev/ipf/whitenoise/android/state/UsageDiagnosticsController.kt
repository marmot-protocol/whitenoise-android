package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductAnalyticsActivityFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Observable projection of MDK's receipt; there is no Android-owned persistent consent flag. */
internal class UsageDiagnosticsController {
    var snapshot by mutableStateOf<UsageDiagnosticsSnapshot?>(null)
        private set
    private var writing by mutableStateOf(false)
    private var reading by mutableStateOf(false)
    var failed by mutableStateOf(false)
        private set
    val observations = ProductObservationGate()
    private val mutex = Mutex()
    private var runtime: MarmotInterface? = null
    private var revision = 0L
    private var foreground = false
    private var pendingChoice by mutableStateOf<Boolean?>(null)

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
                        withContext(Dispatchers.IO) {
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
                if (ready) {
                    runCatchingCancellable {
                        withContext(Dispatchers.IO) {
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

    /** Sends lifecycle edges off-main; MDK bounds its background flush and no Android queue is created. */
    suspend fun activity(
        engine: MarmotInterface,
        activity: ProductAnalyticsActivityFfi,
    ) {
        mutex.withLock {
            if (runtime !== engine || !granted) return
            if (snapshot?.status?.productAnalytics != DiagnosticsExporterStatusFfi.READY) return
            val currentActivity =
                if (activity == ProductAnalyticsActivityFfi.ACCOUNT_CHANGED) {
                    activity
                } else if (foreground) {
                    ProductAnalyticsActivityFfi.FOREGROUND
                } else {
                    ProductAnalyticsActivityFfi.BACKGROUND
                }
            runCatchingCancellable {
                withContext(Dispatchers.IO) { engine.setProductAnalyticsActivity(currentActivity) }
            }
        }
    }

    /** Resolves the latest Activity state, avoiding delayed foreground work after backgrounding. */
    private fun foregroundActivity(): ProductAnalyticsActivityFfi =
        if (foreground) ProductAnalyticsActivityFfi.FOREGROUND else ProductAnalyticsActivityFfi.BACKGROUND
}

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

/** How long a new install keeps diagnostic logs on the device while the person has not been asked yet. */
internal const val DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS = 24L * 60 * 60 * 1000

/** How long a ready account uses the app before the chat list asks, unless a conversation exists sooner. */
internal const val DIAGNOSTICS_INVITATION_ASK_DELAY_MS = 5L * 60 * 1000

/** How often a running process rechecks the recording window; a coroutine delay pauses while the device sleeps. */
internal const val DIAGNOSTICS_INVITATION_EXPIRY_CHECK_MS = 60L * 1000

/**
 * The deferred diagnostics question for a new install.
 *
 * A new install records diagnostic logs on this device only, with upload off, and asks later from the chat list
 * instead of interrupting sign up. Sharing then uploads what is still on the device. Declining, dismissing, or
 * 24 hours without an answer stop recording and delete those logs. Usage analytics is never collected before an
 * explicit grant; MDK keeps that receipt. These are host presentation flags and never authorize an upload.
 */
internal class DiagnosticsInvitation(
    private val preferences: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Whether the install still owes the person the deferred question. */
    var pending by mutableStateOf(preferences.contains(STARTED_KEY))
        private set

    /** When this install first reached a ready account while the question was pending. */
    var readyAtMs by mutableStateOf(preferences.getLong(READY_KEY, 0L).takeIf { it > 0L })
        private set

    /** The chat-list card asked the startup owner to open the diagnostics sheet. Not persisted. */
    var openRequested by mutableStateOf(false)

    /** Logs recorded before an answer still need deleting, retried after a failed deletion. */
    val purgePending: Boolean get() = preferences.getBoolean(PURGE_KEY, false)

    /** Whether logs are being kept on the device, unshared, while the question is pending. */
    val recording: Boolean get() = pending && !preferences.getBoolean(EXPIRED_KEY, false)

    /** When unanswered local recording ends, or null when it is not running. */
    val recordingDeadlineMs: Long?
        get() =
            if (recording) preferences.getLong(STARTED_KEY, 0L) + DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS else null

    /** Wall-clock time left in unanswered recording, or null when it is not running. */
    fun recordingRemainingMs(): Long? = recordingDeadlineMs?.let { it - now() }

    /** The in-process watch that ends unanswered recording on time. Not persisted. */
    var expiryWatch: Job? = null

    /** Unanswered recording has run its window. A clock moved backwards also ends it rather than extending it. */
    fun recordingDue(): Boolean {
        if (!recording) return false
        val elapsed = now() - preferences.getLong(STARTED_KEY, 0L)
        return elapsed !in 0 until DIAGNOSTICS_INVITATION_RECORDING_WINDOW_MS
    }

    /** Starts unshared local recording for a new install that has never answered. */
    fun start() {
        check(
            preferences
                .edit()
                .putLong(STARTED_KEY, now())
                .remove(EXPIRED_KEY)
                .remove(READY_KEY)
                .commit(),
        ) { "Could not save diagnostics invitation" }
        pending = true
        readyAtMs = null
    }

    /** Ends unanswered recording; the question stays pending, but sharing now starts fresh. */
    fun expire() {
        check(
            preferences
                .edit()
                .putBoolean(EXPIRED_KEY, true)
                .putBoolean(PURGE_KEY, true)
                .commit(),
        ) {
            "Could not save diagnostics invitation expiry"
        }
    }

    /** Adds the answer to [editor]; a decline marks the unshared logs for deletion. Call [settled] after commit. */
    fun settleInto(
        editor: SharedPreferences.Editor,
        shared: Boolean,
    ): SharedPreferences.Editor {
        if (!pending) return editor
        return editor
            .remove(STARTED_KEY)
            .remove(EXPIRED_KEY)
            .remove(READY_KEY)
            .putBoolean(PURGE_KEY, !shared)
    }

    /** Publishes a committed [settleInto]. */
    fun settled() {
        pending = preferences.contains(STARTED_KEY)
        readyAtMs = null
    }

    /** The unshared logs were deleted. */
    fun purged() {
        preferences.edit().remove(PURGE_KEY).commit()
    }

    /** Remembers the first ready account so the chat list can wait a few minutes before asking. */
    fun noteReady() {
        if (!pending || readyAtMs != null) return
        val at = now()
        if (preferences.edit().putLong(READY_KEY, at).commit()) readyAtMs = at
    }

    /** Whether the chat list may ask now: after a conversation exists, or after a few minutes of use. */
    fun askable(
        hasConversations: Boolean,
        nowMs: Long = now(),
    ): Boolean {
        val ready = readyAtMs ?: return false
        return pending && (hasConversations || nowMs - ready >= DIAGNOSTICS_INVITATION_ASK_DELAY_MS)
    }

    /** Milliseconds until [askable] turns true by time alone, or null when it never will. */
    fun askDelayRemainingMs(nowMs: Long = now()): Long? {
        val ready = readyAtMs?.takeIf { pending } ?: return null
        return (ready + DIAGNOSTICS_INVITATION_ASK_DELAY_MS - nowMs).coerceAtLeast(0L)
    }

    companion object {
        const val STARTED_KEY = "diagnostics_invitation_started_ms"
        const val EXPIRED_KEY = "diagnostics_invitation_recording_expired"
        const val READY_KEY = "diagnostics_invitation_ready_ms"
        const val PURGE_KEY = "diagnostics_invitation_purge_pending"
    }
}
