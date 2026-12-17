package dev.ipf.whitenoise.android.media

import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.state.AttachmentDownloadWorker
import dev.ipf.whitenoise.android.state.NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS
import dev.ipf.whitenoise.android.state.NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** The automatic worker asks MDK this many times per run before it retries a transfer that stays paused. */
private const val ADMISSIONS_PER_RUN = 2

/** The interrupted run in the first process is attempt 1; the second process allows two more runs. */
private const val LAST_RESUMED_RUN_ATTEMPT = 3

/** Scheduling slack on top of the runs and backoffs WorkManager itself imposes. */
private const val RESUME_SCHEDULING_MARGIN_MILLIS = 60_000L

/** One resumed run that MDK keeps paused: each admission waits out the permission settle and the pause grace. */
private const val PAUSED_RUN_MILLIS =
    ADMISSIONS_PER_RUN * (NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS + NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS)

/**
 * The stopped work's interruption backoff, a first resumed run that ends in a retry, that retry's doubled backoff and a
 * second resumed run. A shorter bound expires while WorkManager is still waiting out the first retry's backoff.
 */
internal const val RESUMED_WORK_BOUND_MILLIS =
    AttachmentDownloadWorker.BACKOFF_SECONDS * 1_000L + PAUSED_RUN_MILLIS +
        AttachmentDownloadWorker.BACKOFF_SECONDS * 2_000L + PAUSED_RUN_MILLIS + RESUME_SCHEDULING_MARGIN_MILLIS

/** Closed names for the fixture's bounded waits. The host runner reports only these when a wait fails. */
internal enum class BackgroundReceiptWait(
    val label: String,
) {
    ImageReady("image-ready"),
    NetworkWorkQueued("network-work-queued"),
    NetworkWorkSucceeded("network-work-succeeded"),
    StoppedWorkEnqueued("stopped-work-enqueued"),
    ResumedWork("resumed-work"),
    HostPolicy("host-policy"),
    NativeApproval("native-approval"),
    ActivitiesStopped("activities-stopped"),
    AlbumReady("album-ready"),
    Ledger("ledger"),
    WifiSnapshot("wifi-snapshot"),
    DurableOwner("durable-owner"),
}

/** Why a wait ended without its condition. */
private enum class WaitFailure(
    val label: String,
) {
    Expired("expired"),
    WorkFinished("work-finished-unsuccessfully"),
    RunsExhausted("resumed-runs-exhausted"),
}

/** Emits the closed row the host runner copies into its redacted report: wait name, reason and bound. */
private fun reportWaitFailure(
    wait: BackgroundReceiptWait,
    failure: WaitFailure,
    boundMillis: Long,
) {
    ControlledAttachmentProbe.report(
        JSONObject()
            .put("phase", "background-receipt-wait-failed")
            .put("wait", wait.label)
            .put("reason", failure.label)
            .put("bound_ms", boundMillis),
    )
}

/**
 * Runs [block] under [boundMillis]. When this wait's own bound has run out, it first reports which closed wait expired;
 * a timeout from inside [block] or an enclosing one that fires earlier propagates unreported. Either way it propagates
 * unchanged.
 */
internal suspend fun <T> awaitWithin(
    wait: BackgroundReceiptWait,
    boundMillis: Long,
    block: suspend CoroutineScope.() -> T,
): T {
    val started = TimeSource.Monotonic.markNow()
    return try {
        withTimeout(boundMillis, block)
    } catch (expired: TimeoutCancellationException) {
        if (started.elapsedNow() >= boundMillis.milliseconds) reportWaitFailure(wait, WaitFailure.Expired, boundMillis)
        throw expired
    }
}

/**
 * Waits for the stopped owner to succeed in this process, following its own runs rather than a fixed wall time. A run
 * that MDK keeps paused ends in a retry with exponential backoff, so one more run is allowed. The wait fails as soon as
 * the work finishes unsuccessfully or retries after that last run. The closed failure row is reported first, so a
 * diagnostic read in [onStall] that throws or hangs cannot lose it.
 */
internal suspend fun awaitResumedWork(
    manager: WorkManager,
    name: String,
    onStall: suspend () -> Unit,
) {
    val end =
        withTimeoutOrNull(RESUMED_WORK_BOUND_MILLIS) {
            var current = resumedWorkEnd(manager.getWorkInfosForUniqueWork(name).get())
            while (current == null) {
                delay(50L)
                current = resumedWorkEnd(manager.getWorkInfosForUniqueWork(name).get())
            }
            current
        }
    val failure = if (end == null) WaitFailure.Expired else end.failure ?: return
    reportWaitFailure(BackgroundReceiptWait.ResumedWork, failure, RESUMED_WORK_BOUND_MILLIS)
    onStall()
    throw AssertionError("resumed work did not succeed: ${failure.label}")
}

/** How the stopped owner's runs in this process ended; only [Succeeded] carries no failure. */
private enum class ResumedWorkEnd(
    val failure: WaitFailure?,
) {
    Succeeded(null),
    Finished(WaitFailure.WorkFinished),
    RunsExhausted(WaitFailure.RunsExhausted),
}

/** Null while the work may still succeed within its allowed runs. */
private fun resumedWorkEnd(infos: List<WorkInfo>): ResumedWorkEnd? =
    when {
        infos.any { it.state == WorkInfo.State.SUCCEEDED } -> ResumedWorkEnd.Succeeded
        infos.isNotEmpty() && infos.all { it.state.isFinished } -> ResumedWorkEnd.Finished
        infos.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount >= LAST_RESUMED_RUN_ATTEMPT } ->
            ResumedWorkEnd.RunsExhausted
        else -> null
    }
