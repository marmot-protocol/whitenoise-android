package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor

/**
 * The one owner of the engine a resolution starts. Unless the resolution's handle adopts the engine, [close] shuts it
 * down exactly once, on [shutdownOn] rather than the caller's thread: Android makes a shutdown wait for a call in
 * flight on the same connection, so a shutdown on the main thread could freeze it (#6386). The resolving coroutine
 * makes every call, one after another.
 */
internal class TtsEngineConnection(
    private val shutdownOn: Executor,
) {
    private val started = CompletableDeferred<Int>()
    private var engine: TextToSpeech? = null
    private var owned = true

    /**
     * Creates the engine with [create], handing it a listener that only records the start status: Android calls it on
     * the main thread. Returns null when [create] fails.
     */
    fun open(create: (TextToSpeech.OnInitListener) -> TextToSpeech): TextToSpeech? =
        runCatching { create { status -> started.complete(status) } }.getOrNull().also { engine = it }

    /** Waits for the start status Android reports, from whichever thread reports it. */
    suspend fun awaitStart(): Int = started.await()

    /** Hands the engine to the resolution's handle, which shuts it down on release. */
    fun adopt() {
        owned = false
    }

    /** Shuts the engine down on [shutdownOn], unless it was adopted or this already ran. */
    fun close() {
        val toShutDown = engine?.takeIf { owned } ?: return
        owned = false
        shutdownOn.execute(toShutDown::shutdown)
    }
}

/**
 * Runs [block] on [executor] and waits for its result. A cancelled or timed-out wait returns at once and abandons the
 * block, which keeps running: a coroutine cannot interrupt a blocked engine call, and waiting for one would keep the
 * resolver's lock held for every later attempt.
 */
internal suspend fun <T> runAbandonably(
    executor: Executor,
    block: () -> T,
): T =
    suspendCancellableCoroutine { continuation ->
        // A result arriving after the wait was abandoned is dropped.
        executor.execute { continuation.resumeWith(runCatching(block)) }
    }
