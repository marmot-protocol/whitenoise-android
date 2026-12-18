package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Idle still-image workers on a real isolated service (#4906). The clean spare a dispatch warms and an idle domain
 * worker retire on their own, a UI-hidden trim retires them at once and stops spare warming, and a later request
 * starts a fresh worker. Each phase reports the workers' PSS and the cold request latency.
 */
@RunWith(AndroidJUnit4::class)
class MediaWorkerResidencyDeviceTest {
    @Test
    fun idleWorkersRetireAndALaterRequestStartsAFreshWorker() {
        MediaWorkerResidency.showUiForTest()
        val context = MediaWorkerBaselineBinding(InstrumentationRegistry.getInstrumentation().targetContext)
        val transport =
            IsolatedMediaTransport(
                context,
                "residency",
                MediaWorkerPool.DOMAIN_SPARES,
                liveLimit = MediaWorkerPool.MAX_LIVE_GENERATIONS,
            )
        try {
            val first = timed("cold_first") { canary(transport, CONVERSATION_A, Color.RED) }
            awaitLive(transport, DOMAIN_AND_SPARE, CONNECT_DEADLINE_MS)
            report("domain_and_spare_idle", transport)
            awaitLive(transport, 0, IDLE_DEADLINE_MS)
            report("idle_retired", transport)
            assertFalse("The idle domain worker exited", WorkerCanary.processAlive(first.pid))

            val restarted = timed("cold_restart") { canary(transport, CONVERSATION_A, Color.BLUE) }
            assertNotEquals("A request after retirement starts a fresh worker", first.pid, restarted.pid)
            assertEquals("The fresh worker holds nothing of the retired one", "-", restarted.previousState)
            timed("warm_same_domain") { canary(transport, CONVERSATION_A, Color.GREEN) }
            awaitLive(transport, DOMAIN_AND_SPARE, CONNECT_DEADLINE_MS)
            report("before_trim", transport)

            MediaWorkerResidency.trim(hidden = true)
            awaitLive(transport, 0, TRIM_DEADLINE_MS)
            report("after_hidden_trim", transport)

            timed("hidden_request") { canary(transport, CONVERSATION_B, Color.YELLOW) }
            SystemClock.sleep(SPARE_SETTLE_MS)
            assertEquals("A hidden app warms no spare", 1, transport.liveGenerationsForTest())
            report("hidden_request_settled", transport)
        } finally {
            MediaWorkerResidency.showUiForTest()
            transport.close()
            context.closeObservers()
        }
    }

    /** One debug canary request for a [color] PNG in [domain]. */
    private fun canary(
        transport: IsolatedMediaTransport,
        domain: MediaTrustDomain,
        color: Int,
    ): WorkerCanary =
        WorkerCanary.parse(
            MediaTrustScope.within(domain) { transport.debugProbeForTest(png(color), MediaDecodePolicy.DEBUG_CANARY) },
        )

    /** Runs [request] and reports its wall time under [phase]. */
    private fun timed(
        phase: String,
        request: () -> WorkerCanary,
    ): WorkerCanary {
        val start = SystemClock.elapsedRealtime()
        val result = request()
        val latency = SystemClock.elapsedRealtime() - start
        emit(JSONObject().put("phase", phase).put("latency_ms", latency).put("pid", result.pid))
        return result
    }

    /** Waits until the pool holds exactly [expected] worker generations. */
    private fun awaitLive(
        transport: IsolatedMediaTransport,
        expected: Int,
        deadlineMs: Long,
    ) {
        val start = SystemClock.elapsedRealtime()
        while (transport.liveGenerationsForTest() != expected) {
            check(SystemClock.elapsedRealtime() - start < deadlineMs) {
                "Pool kept ${transport.liveGenerationsForTest()} workers, expected $expected within $deadlineMs ms"
            }
            SystemClock.sleep(POLL_MS)
        }
        emit(JSONObject().put("phase", "live_$expected").put("waited_ms", SystemClock.elapsedRealtime() - start))
    }

    /** Reports the pool size, each live still-image worker's PSS and the caller's own PSS. */
    private fun report(
        phase: String,
        transport: IsolatedMediaTransport,
    ) {
        val workers = JSONArray()
        decoderPids().forEach { pid -> workers.put(JSONObject().put("pid", pid).put("pss_kb", pssKb(pid))) }
        emit(
            JSONObject()
                .put("phase", phase)
                .put("live_generations", transport.liveGenerationsForTest())
                .put("workers", workers)
                .put("caller_pss_kb", Debug.getPss()),
        )
    }

    /** PIDs of this package's live still-image workers, read through the shell UID. */
    private fun decoderPids(): List<Int> =
        MediaWorkerThroughputSampler
            .shell("ps -A -o PID,NAME")
            .lineSequence()
            .filter { it.contains("${MediaWorkerThroughputSampler.measuredPackage()}:media_decoder") }
            .mapNotNull { it.trim().substringBefore(' ').toIntOrNull() }
            .toList()

    /** Total PSS (kB) of [pid] from `dumpsys meminfo`, or null if the process exited meanwhile. */
    private fun pssKb(pid: Int): Long? {
        val dump = MediaWorkerThroughputSampler.shell("dumpsys meminfo $pid")
        val match = TOTAL_PSS.find(dump) ?: TOTAL_ROW.find(dump)
        return match?.groupValues?.get(1)?.toLongOrNull()
    }

    private fun emit(row: JSONObject) {
        val line = "WORKER_RESIDENCY " + row
        println(line)
        Log.i(TAG, line)
    }

    /** A 2×2 PNG of one [color]. */
    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val TAG = "WorkerResidency"
        val CONVERSATION_A = MediaTrustDomain.Conversation("residency-test", "a")
        val CONVERSATION_B = MediaTrustDomain.Conversation("residency-test", "b")
        const val DOMAIN_AND_SPARE = 2
        const val CONNECT_DEADLINE_MS = 10_000L
        const val TRIM_DEADLINE_MS = 5_000L
        const val SPARE_SETTLE_MS = 2_000L
        const val POLL_MS = 100L

        /** Both idle timers, plus margin for a spare that connected after the domain's last request. */
        val IDLE_DEADLINE_MS = maxOf(MediaWorkerPool.DOMAIN_IDLE_MS, MediaWorkerPool.SPARE_IDLE_MS) + 15_000L
        val TOTAL_PSS = Regex("""TOTAL PSS:\s*(\d+)""")
        val TOTAL_ROW = Regex("""(?m)^\s*TOTAL\s+(\d+)""")
    }
}
