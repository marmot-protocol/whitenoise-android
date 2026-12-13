package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs hand-offs in submission order on [executor]. [stop] drops every hand-off not yet handed over, and a refused
 * hand-off drops the rest of its queue, reporting only the refused sentence to [onRefused]. [gate] is held for a
 * hand-off's final queue check and speak call, for a stop and for a voice change, never for a voice lookup.
 */
internal class TtsSerialHandOff(
    private val executor: Executor,
) {
    private val gate = ReentrantLock()

    /** Signalled when a language change is published or a stop drops waiting hand-offs. */
    private val voiceSettled = gate.newCondition()

    /** Guarded by [gate]. Whether a language change is between its start and its publication. */
    private var voiceChanging = false
    private val queue = AtomicLong()

    /** Tasks carry no sentence text after stop clears this map, even if a running check never returns. */
    private val waiting = mutableMapOf<Runnable, () -> Unit>()

    /** Written only on [executor]'s thread. */
    @Volatile
    private var refusedQueue = -1L

    @Volatile
    var onRefused: ((String?, Int) -> Unit)? = null

    /**
     * Queues [handOff] behind earlier submissions; it is skipped if its queue was stopped or refused first. [handOff]
     * gets a check that its queue is still current, to repeat just before it speaks, and returns null to drop quietly.
     */
    fun submit(
        utteranceId: String,
        handOff: (current: () -> Boolean) -> Int?,
    ) {
        val task =
            object : Runnable {
                /** Claims the sentence if the queue still owns it. */
                override fun run() {
                    synchronized(waiting) { waiting.remove(this) }?.invoke()
                }
            }
        val submittedIn =
            synchronized(waiting) {
                val generation = queue.get()
                waiting[task] = { handOffSentence(generation, utteranceId, handOff) }
                generation
            }
        executor.execute(task)
        if (executor is ThreadPoolExecutor && submittedIn != queue.get()) {
            executor.remove(task)
        }
    }

    /** Runs a live submission and reports a refusal outside the gate, since the callback takes the controller lock. */
    private fun handOffSentence(
        submittedIn: Long,
        utteranceId: String,
        handOff: (current: () -> Boolean) -> Int?,
    ) {
        val current = { submittedIn == queue.get() }
        if (!current() || submittedIn == refusedQueue) return
        val status = handOff(current)
        if (status != null && status != TextToSpeech.SUCCESS && current()) {
            refusedQueue = submittedIn
            onRefused?.invoke(utteranceId, status)
        }
    }

    /**
     * Drops every hand-off not yet handed over, including one waiting for a language change, then runs [halt] once no
     * speak call is in flight. It never waits for a language change itself.
     */
    fun stop(halt: () -> Unit) {
        dropQueuedHandOffs()
        gate.withLock {
            halt()
            voiceSettled.signalAll()
        }
    }

    /**
     * Drops every hand-off not yet handed over, then tries to acquire [gate] within [timeoutMs] to run [halt].
     * Returns false without blocking further when a wedged framework call permanently holds [gate].
     */
    fun tryStop(
        timeoutMs: Long,
        halt: () -> Unit,
    ): Boolean {
        dropQueuedHandOffs()
        val acquired =
            try {
                gate.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        if (!acquired) return false
        try {
            halt()
            voiceSettled.signalAll()
        } finally {
            gate.unlock()
        }
        return true
    }

    /** Invalidates pending hand-offs without blocking on a wedged in-flight gate holder. */
    fun quarantine() {
        dropQueuedHandOffs()
    }

    private fun dropQueuedHandOffs() {
        synchronized(waiting) {
            queue.incrementAndGet()
            if (executor is ThreadPoolExecutor) waiting.keys.forEach(executor::remove)
            waiting.clear()
        }
    }

    /** Runs [block] while no hand-off is between its final queue check and its speak call. */
    fun <T> exclusive(block: () -> T): T = gate.withLock(block)

    /** Marks a language change as started, running [mark] under the gate, so hand-offs hold their final step. */
    fun beginVoiceChange(mark: () -> Unit) =
        gate.withLock {
            voiceChanging = true
            mark()
        }

    /** Publishes a language change with [publish] under the gate and lets waiting hand-offs continue. */
    fun endVoiceChange(publish: () -> Unit) =
        gate.withLock {
            publish()
            voiceChanging = false
            voiceSettled.signalAll()
        }

    /** Runs [read] under the gate once no language change is under way; null if [current] reports a stop first. */
    fun <T> whenVoiceSettled(
        current: () -> Boolean,
        read: () -> T,
    ): T? =
        gate.withLock {
            while (voiceChanging && current()) voiceSettled.await()
            if (current()) read() else null
        }
}
