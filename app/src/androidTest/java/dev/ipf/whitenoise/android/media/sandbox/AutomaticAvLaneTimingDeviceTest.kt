package dev.ipf.whitenoise.android.media.sandbox

import android.os.Bundle
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Opt-in phase timing for the automatic A/V lane: twenty posters and twenty waveforms, each batch requested
 * together. A chat that has just opened asks for its posters that way. Voice review asks for one waveform at a
 * time, so the waveform batch shows what the lane can do, not a queue the app builds today. Pass
 * `-e automatic_av_domain none` to give every file its own worker, or leave the default `shared` for files of
 * one conversation and sender. Results go to logcat under `AutomaticAvTiming` and to the instrumentation status
 * stream. No account or network is involved.
 */
@RunWith(AndroidJUnit4::class)
@ManualDeviceFixture
class AutomaticAvLaneTimingDeviceTest {
    /** Times each batch three times, so a cold first round can be told apart from the rest. */
    @Test(timeout = 600_000)
    fun timeTwentyPostersAndTwentyWaveforms() {
        val arguments = InstrumentationRegistry.getArguments()
        val shared = arguments.getString("automatic_av_domain") != "none"
        val serial = arguments.getString("automatic_av_serial") == "true"
        val rounds = arguments.getString("automatic_av_rounds")?.toInt() ?: ROUNDS
        require(rounds in 1..ROUNDS && !(serial && shared))
        val scope = MediaTrustDomain.Conversation("timing-account", "timing-chat")
        val domain = if (shared) checkNotNull(AutomaticAvDomain.received(scope, "a".repeat(64))) else null
        repeat(rounds) { round ->
            val posters =
                batch("red-h264.mp4", serial) { decoder, file ->
                    decoder.probe(file, POSTER_EDGE, true, domain)?.poster?.also { it.recycle() } != null
                }
            report("poster", shared, serial, round, posters)
            val waveforms = batch("tone-aac.m4a", serial) { decoder, file -> decoder.waveform(file, domain) != null }
            report("waveform", shared, serial, round, waveforms)
        }
    }

    /** Requests twenty copies of one sample at once and returns what each request and each worker took. */
    private fun batch(
        asset: String,
        serial: Boolean,
        request: (IsolatedAutomaticAvTransport, File) -> Boolean,
    ): Batch {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val folder = File(instrumentation.targetContext.cacheDir, "av-timing-${SystemClock.elapsedRealtimeNanos()}")
        check(folder.mkdirs())
        val workers = CopyOnWriteArrayList<WorkerTimes>()
        val requestStart = ThreadLocal<Long>()
        val executor = Executors.newFixedThreadPool(if (serial) 1 else FILES)
        try {
            val bytes =
                instrumentation.context.assets
                    .open("native-av-corpus/$asset")
                    .use { it.readBytes() }
            val files = List(FILES) { index -> File(folder, "$index-$asset").also { it.writeBytes(bytes) } }
            return IsolatedAutomaticAvTransport(
                instrumentation.targetContext,
                processWitnessFactory = { WorkerTimes(requestStart.get()).also(workers::add).witness() },
            ).use { decoder ->
                val started = SystemClock.elapsedRealtimeNanos()
                val pending =
                    files.map { file ->
                        executor.submit<RequestTiming> {
                            val waits = mutableListOf<Long>()
                            val itemStart = SystemClock.elapsedRealtimeNanos()
                            requestStart.set(itemStart)
                            AutomaticAvLane.qualificationWaits.set(waits)
                            try {
                                val success = request(decoder, file)
                                val now = SystemClock.elapsedRealtimeNanos()
                                RequestTiming(
                                    if (success) now - started else null,
                                    if (success) now - itemStart else null,
                                    waits.toList(),
                                )
                            } finally {
                                AutomaticAvLane.qualificationWaits.remove()
                                requestStart.remove()
                            }
                        }
                    }
                val finished = pending.map { it.get(BATCH_TIMEOUT_S, TimeUnit.SECONDS) }
                Batch(
                    finished.mapNotNull { it.finish },
                    finished.mapNotNull { it.duration },
                    finished.map { it.queueWaits },
                    finished.count { it.finish == null },
                    workers.toList(),
                )
            }
        } finally {
            executor.shutdownNow()
            check(folder.deleteRecursively())
        }
    }

    /** Publishes one batch as a single line of medians, in milliseconds. */
    private fun report(
        kind: String,
        shared: Boolean,
        serial: Boolean,
        round: Int,
        batch: Batch,
    ) {
        val workers = batch.workers
        val turnaround = workers.zipWithNext { earlier, later -> later.created - earlier.gone }
        val line =
            listOf(
                "kind=$kind",
                "domain=${if (shared) "shared" else "none"}",
                "round=$round",
                "schedule=${if (serial) "serial" else "burst"}",
                "completed=${batch.finished.size}",
                "expired=${batch.expired}",
                "workers=${workers.size}",
                "wall_ms=${millis(batch.finished.maxOrNull() ?: 0L)}",
                "item_p50_ms=${median(batch.finished)}",
                "request_duration_p50_ms=${median(batch.durations)}",
                "queue_wait_p50_ms=${median(batch.queueWaits.filter { it.isNotEmpty() }.map { it.sum() })}",
                "queue_samples=${batch.queueWaits.count { it.isNotEmpty() }}",
                "complete_workers=${workers.count { it.admitted > it.created && it.retiring > it.admitted && it.gone > it.retiring }}",
                "request_to_reserve_p50_ms=${median(workers.mapNotNull { it.timeToReserve })}",
                "bind_identity_p50_ms=${median(workers.map { it.admitted - it.created })}",
                "decode_p50_ms=${median(workers.map { it.retiring - it.admitted })}",
                "retire_to_gone_p50_ms=${median(workers.map { it.gone - it.retiring })}",
                "turnaround_p50_ms=${median(turnaround)}",
            ).joinToString(" ")
        android.util.Log.i("AutomaticAvTiming", line)
        val status =
            Bundle().apply {
                putString("automatic_av_timing_${kind}_$round", line)
                putString(
                    "automatic_av_queue_samples_${kind}_$round",
                    batch.queueWaits.joinToString(",") { waits -> waits.joinToString("+") },
                )
                putString(
                    "automatic_av_worker_samples_${kind}_$round",
                    workers.joinToString(",") { worker ->
                        listOf(worker.created, worker.admitted, worker.retiring, worker.gone).joinToString(":")
                    },
                )
            }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
    }

    /** The middle value of the positive samples, in milliseconds with one decimal, or `-` when there are none. */
    private fun median(nanos: List<Long>): String {
        val sorted = nanos.filter { it > 0L }.sorted()
        return if (sorted.isEmpty()) "-" else millis(sorted[sorted.size / 2])
    }

    /** Formats nanoseconds as milliseconds with one decimal. */
    private fun millis(nanos: Long): String = "%.1f".format(nanos / NANOS_PER_MILLI)

    private class RequestTiming(
        val finish: Long?,
        val duration: Long?,
        val queueWaits: List<Long>,
    )

    private class Batch(
        val finished: List<Long>,
        val durations: List<Long>,
        val queueWaits: List<List<Long>>,
        val expired: Int,
        val workers: List<WorkerTimes>,
    )

    /**
     * One worker's phase boundaries, read from the host's own process observations. The host observes the worker
     * once when it accepts its identity, again when retirement begins, and then until the process is gone.
     */
    private class WorkerTimes(requestStarted: Long?) {
        val created = SystemClock.elapsedRealtimeNanos()
        val timeToReserve = requestStarted?.let { created - it }

        @Volatile var admitted = 0L

        @Volatile var retiring = 0L

        @Volatile var gone = 0L

        /** Wraps the real kernel observation, noting when each one happened and what it found. */
        fun witness(): KernelProcessWitness =
            KernelProcessWitness { pid, signal ->
                val now = SystemClock.elapsedRealtimeNanos()
                when {
                    admitted == 0L -> admitted = now
                    retiring == 0L -> retiring = now
                }
                try {
                    Os.kill(pid, signal)
                } catch (failure: ErrnoException) {
                    if (failure.errno == OsConstants.ESRCH && gone == 0L) gone = now
                    throw failure
                }
            }
    }

    private companion object {
        const val ROUNDS = 3
        const val FILES = 20
        const val POSTER_EDGE = 320
        const val BATCH_TIMEOUT_S = 120L
        const val NANOS_PER_MILLI = 1_000_000.0
    }
}
