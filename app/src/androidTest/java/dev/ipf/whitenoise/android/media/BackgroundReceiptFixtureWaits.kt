package dev.ipf.whitenoise.android.media

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutomaticAttachmentRequestFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RuntimeNetworkClassFfi
import dev.ipf.whitenoise.android.state.AttachmentDownloadWorker
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS
import dev.ipf.whitenoise.android.state.NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.nativeTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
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
internal enum class WaitFailure(
    val label: String,
) {
    Expired("expired"),
    WorkFinished("work-finished-unsuccessfully"),
    RunsExhausted("resumed-runs-exhausted"),
    PauseDemandCount("pause-demand-count"),
    PauseTooShort("pause-too-short"),
    PauseRetryMissing("pause-retry-missing"),
    PauseRecoveryAttempt("pause-recovery-attempt"),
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

/** Pin both resumed runs to the original WorkManager request, even if another receipt replaces its unique work. */
internal fun stoppedWorkId(
    manager: WorkManager,
    manifest: JSONObject,
): UUID {
    val id = UUID.fromString(manifest.getString("work_id"))
    val beforeBind = manager.getWorkInfoById(id).get()
    check(beforeBind?.state == WorkInfo.State.ENQUEUED) { "the stopped work was not waiting before bind" }
    return id
}

/**
 * Waits for the stopped owner to succeed in this process, following its own runs rather than a fixed wall time. A run
 * that MDK keeps paused ends in a retry with exponential backoff, so one more run is allowed. The wait fails as soon as
 * the work finishes unsuccessfully or retries after that last run. The closed failure row is reported first, so a
 * diagnostic read in [onStall] that throws or hangs cannot lose it.
 */
internal suspend fun awaitResumedWork(
    manager: WorkManager,
    workId: UUID,
    pause: BackgroundReceiptResumePause?,
    state: WhiteNoiseAppState,
    onStall: suspend () -> Unit,
) {
    val end =
        withTimeoutOrNull(RESUMED_WORK_BOUND_MILLIS) {
            var current: ResumedWorkEnd?
            do {
                val work = manager.getWorkInfoById(workId).get()
                current = pause?.observe(work, state)?.let(::ResumedWorkEnd) ?: resumedWorkEnd(work)
                if (current == null) delay(50L)
            } while (current == null)
            current
        }
    val failure = if (end == null) WaitFailure.Expired else end.failure ?: return
    reportWaitFailure(BackgroundReceiptWait.ResumedWork, failure, RESUMED_WORK_BOUND_MILLIS)
    onStall()
    throw AssertionError("resumed work did not succeed: ${failure.label}")
}

/** Once the stopped work ends, a null failure means it succeeded. */
private class ResumedWorkEnd(
    val failure: WaitFailure?,
)

/** Null while the work may still succeed within its allowed runs. */
private fun resumedWorkEnd(work: WorkInfo?): ResumedWorkEnd? =
    when {
        work?.state == WorkInfo.State.SUCCEEDED -> ResumedWorkEnd(null)
        work == null || work.state.isFinished -> ResumedWorkEnd(WaitFailure.WorkFinished)
        work.state == WorkInfo.State.ENQUEUED && work.runAttemptCount >= LAST_RESUMED_RUN_ATTEMPT ->
            ResumedWorkEnd(WaitFailure.RunsExhausted)
        else -> null
    }

/** Leave normal runs on the real network, with no extra waits. */
internal fun resumePauseIfRequested(
    runtime: MarmotInterface,
    request: AttachmentTransferRequest,
    blobPort: Int,
): BackgroundReceiptResumePause? =
    if (InstrumentationRegistry.getArguments().getString("fixturePauseFirstResume") == "true") {
        BackgroundReceiptResumePause(runtime, request, blobPort)
    } else {
        null
    }

/**
 * Give MDK an offline network for this receiver while Android still admits the stopped file on validated Wi-Fi.
 * MDK owns every demand and transfer state. Hold through backoff so native work cannot finish ahead of attempt 3.
 */
internal class BackgroundReceiptResumePause(
    private val runtime: MarmotInterface,
    private val request: AttachmentTransferRequest,
    private val blobPort: Int,
) : MarmotInterface by runtime {
    private val pausedAt = CopyOnWriteArrayList<Long>()
    private var shortestDemandIntervalMillis: Long? = null

    @Volatile
    private var released = false

    /** Keep every receiver refresh offline until the worker has retried. */
    override suspend fun setRuntimeNetworkClass(
        accountRef: String,
        generation: String,
        networkClass: RuntimeNetworkClassFfi,
    ): Boolean {
        val network = if (released || accountRef != request.accountRef) networkClass else RuntimeNetworkClassFfi.OFFLINE
        return runtime.setRuntimeNetworkClass(accountRef, generation, network)
    }

    /** Time the real PAUSED responses for the exact slot preserved across the restart. */
    override suspend fun requestAutomaticAttachment(
        accountRef: String,
        groupIdHex: String,
        target: AttachmentLocalTargetFfi,
    ): AutomaticAttachmentRequestFfi {
        val result = runtime.requestAutomaticAttachment(accountRef, groupIdHex, target)
        val sameGroup = accountRef == request.accountRef && groupIdHex == request.groupIdHex
        if (sameGroup &&
            target == request.nativeTarget()?.toFfi() &&
            result.status.state == AttachmentTransferStateFfi.PAUSED
        ) {
            pausedAt += SystemClock.elapsedRealtime()
        }
        return result
    }

    /** Return a missed pause condition to the shared wait reporter before it collects stall diagnostics. */
    suspend fun observe(
        work: WorkInfo?,
        state: WhiteNoiseAppState,
    ): WaitFailure? {
        val attempt = work?.runAttemptCount ?: return null
        return when {
            work.state == WorkInfo.State.SUCCEEDED -> reportRecovery(attempt)
            attempt == 2 && work.state == WorkInfo.State.ENQUEUED && shortestDemandIntervalMillis == null ->
                measurePause()
            attempt == LAST_RESUMED_RUN_ATTEMPT && work.state == WorkInfo.State.RUNNING && !released ->
                releaseNetwork(state)
            else -> null
        }
    }

    /** Each interval includes admission and scheduling up to the next demand or retry. */
    private fun measurePause(): WaitFailure? {
        if (pausedAt.size != ADMISSIONS_PER_RUN) return WaitFailure.PauseDemandCount
        val shortest = (pausedAt + SystemClock.elapsedRealtime()).zipWithNext { start, end -> end - start }.min()
        shortestDemandIntervalMillis = shortest
        return if (shortest < NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS) WaitFailure.PauseTooShort else null
    }

    /** Restore the receiver's actual network only after observing the retry. */
    private suspend fun releaseNetwork(state: WhiteNoiseAppState): WaitFailure? {
        if (shortestDemandIntervalMillis == null) return WaitFailure.PauseRetryMissing
        HeldAttachmentCancellationProbe.control(blobPort, "/__marker/30")
        released = true
        withContext(Dispatchers.Main.immediate) { state.refreshNativeAttachmentPermissions() }
        return null
    }

    /** Count success only on the run that restored the network. */
    private fun reportRecovery(attempt: Int): WaitFailure? {
        if (!released || attempt != LAST_RESUMED_RUN_ATTEMPT) return WaitFailure.PauseRecoveryAttempt
        ControlledAttachmentProbe.report(
            JSONObject()
                .put("phase", "background-receipt-pause")
                .put("shortest_demand_interval_ms", shortestDemandIntervalMillis)
                .put("success_attempt", attempt),
        )
        return null
    }
}
