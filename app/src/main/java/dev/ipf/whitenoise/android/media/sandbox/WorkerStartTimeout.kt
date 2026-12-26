package dev.ipf.whitenoise.android.media.sandbox

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.SystemClock
import java.util.UUID

/**
 * Finds Android's own record that it stopped exactly this worker because the worker took too long to start.
 *
 * Such a worker never told the app its PID, so nothing else can show that its process is gone. After this kill Android
 * starts no other process for the same binding: it gave up the service first, or, if the process had just attached, it
 * leaves the service with that dead process until the app unbinds. Other failed starts have the same reason but another
 * text, and Android may start the service again after them, so they prove nothing here.
 *
 * This works only when Android shows the app the record, which it does not promise. From Android 13 on it forgets which
 * app the killed process belonged to right after the kill, while another thread files the record. A record filed too
 * late belongs to the worker's isolated UID, so the app never sees it. Without a record the lane stays blocked until
 * the app restarts.
 *
 * All calls belong on the callback thread of the lane that owns the worker.
 */
internal class WorkerStartTimeout(
    private val context: Context,
    lane: String,
    generation: Int,
) {
    /**
     * The name Android gives the worker's process. Records outlive the app process while generations start again at
     * one, so the name also carries a tag of this app process.
     */
    val instance = workerInstanceName("${lane}_$APP_PROCESS_TAG", generation)
    private var nextLookupMs = SystemClock.elapsedRealtime() + FIRST_LOOKUP_MS
    private var lookups = 0
    private var recorded = false

    /**
     * True once Android showed the app the record. From then on [witness] observes every process that Android started
     * for this worker, so the lane still waits until the kernel no longer knows any of them. A missing, different or
     * unreadable record leaves the lane blocked, and a worker that identified itself needs none.
     */
    fun recorded(witness: KernelProcessWitness): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!recorded && now >= nextLookupMs && !witness.identified()) {
            nextLookupMs = now + if (++lookups < FREQUENT_LOOKUPS) FREQUENT_LOOKUP_MS else RARE_LOOKUP_MS
            val exits = exitRecords()
            recorded = exits.any(::stoppedWhileStarting) && witness.watchStopped(exits.map { it.pid })
        }
        return recorded
    }

    /** Every exit Android shows this app for this worker's process name, or none when it cannot be asked. */
    private fun exitRecords(): List<ApplicationExitInfo> =
        try {
            context
                .getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .filter { it.processName.endsWith(":$instance") }
        } catch (_: RuntimeException) {
            emptyList()
        }

    /** Recognizes only the one failed start after which Android has already given up the service. */
    private fun stoppedWhileStarting(exit: ApplicationExitInfo) =
        exit.reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE && exit.description == START_TIMEOUT

    private companion object {
        /** Android's text for this kill, the same from Android 11 on. It is not translated. */
        const val START_TIMEOUT = "start timeout"

        /** Android gives a new process this long to attach, so there is no record to find before that. */
        const val FIRST_LOOKUP_MS = 10_000L
        const val FREQUENT_LOOKUP_MS = 1_000L
        const val FREQUENT_LOOKUPS = 60
        const val RARE_LOOKUP_MS = 30_000L
        const val TAG_LENGTH = 8
        val APP_PROCESS_TAG = UUID.randomUUID().toString().take(TAG_LENGTH)
    }
}
