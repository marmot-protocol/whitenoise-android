package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor

/**
 * The one owner of the engine a resolution starts. Unless the resolution's handle adopts the engine, [close] shuts it
 * down exactly once, on [shutdownOn] rather than the caller's thread: Android makes a shutdown wait for a call in
 * flight on the same connection, so a shutdown on the main thread could freeze it (#6386). Once an abandoned
 * resolution closed the connection, [open] creates no engine, and one it was already creating is shut down too.
 */
internal class TtsEngineConnection(
    private val shutdownOn: Executor,
) {
    private val lock = Any()
    private val started = CompletableDeferred<Int>()

    /** Guarded by [lock]. */
    private var engine: TextToSpeech? = null

    /** Guarded by [lock]. */
    private var state = State.Open

    /**
     * Creates the engine with [create], handing it a listener that only records the start status: Android calls it on
     * the main thread. Returns null when [create] fails, and without calling it when the connection is already closed:
     * a connect that stalled before creating its engine must not bind one that nobody waits for.
     */
    fun open(create: (TextToSpeech.OnInitListener) -> TextToSpeech): TextToSpeech? {
        if (synchronized(lock) { state == State.Closed }) return null
        val created = runCatching { create { status -> started.complete(status) } }.getOrNull() ?: return null
        val closedMeanwhile =
            synchronized(lock) {
                engine = created
                state == State.Closed
            }
        if (closedMeanwhile) shutdownOn.execute(created::shutdown)
        return created
    }

    /** Waits for the start status Android reports, from whichever thread reports it. */
    suspend fun awaitStart(): Int = started.await()

    /** Hands the engine to the resolution's handle, which shuts it down on release. */
    fun adopt() {
        synchronized(lock) { if (state == State.Open) state = State.Adopted }
    }

    /** Shuts the engine down on [shutdownOn], unless it was adopted or this already ran. */
    fun close() {
        val toShutDown =
            synchronized(lock) {
                if (state != State.Open) return
                state = State.Closed
                engine
            }
        toShutDown?.let { shutdownOn.execute(it::shutdown) }
    }

    private enum class State { Open, Adopted, Closed }
}

/**
 * Runs [block] on [executor] and waits for its result. A cancelled or timed-out wait returns at once and abandons the
 * block. One already running keeps running: a coroutine cannot interrupt a blocked engine call, and waiting for one
 * would keep the resolver's lock held for every later attempt. One still queued is skipped, so it never starts a call
 * on an engine that is being shut down, a call that the shutdown would then have to wait for.
 */
internal suspend fun <T> runAbandonably(
    executor: Executor,
    block: () -> T,
): T =
    suspendCancellableCoroutine { continuation ->
        executor.execute {
            // A result arriving after the wait was abandoned is dropped.
            if (continuation.isActive) continuation.resumeWith(runCatching(block))
        }
    }
