package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reads a speech engine's current voices for the per-sentence offline-voice check. */
fun interface TtsVoiceCatalogue {
    /** What the playback engine's voice catalogue holds now. May block, so call it off the main thread. */
    fun read(): TtsVoiceRead
}

/** The outcome of one catalogue read. */
sealed interface TtsVoiceRead {
    /** The voices the playback engine lists now. */
    class Listed(
        val voices: Collection<Voice>,
    ) : TtsVoiceRead

    /**
     * Android could have bound another engine for the catalogue connection, so it cannot vouch for the playback
     * engine's voices. Only the playback connection can.
     */
    data object EngineUnverified : TtsVoiceRead

    /** The voices could not be read, so no sentence may leave the app on them. */
    data object Unreadable : TtsVoiceRead
}

/**
 * A second connection to the playback engine, used only to read its voice catalogue; it never receives text. Android
 * runs one call at a time per [TextToSpeech] instance and a catalogue read is a long binder call, so reading over its
 * own connection keeps it from holding up the playback connection's stop and language change. A connection that fails
 * to start, or does not start or answer a read within its bound, is replaced at the next check, so neither a transient
 * failure nor a stuck engine refuses or holds up every later sentence.
 *
 * Android does not report which engine a connection reached: when the requested engine cannot be bound, it silently
 * binds its default or first-ranked engine instead. So the connection is trusted only while [fallbackEngines], every
 * engine Android could bind in its place, names no engine but [enginePackage]. That holds before it opens and after
 * each read, or the connection is closed and the read reports [TtsVoiceRead.EngineUnverified].
 */
class ConnectedTtsVoiceCatalogue(
    private val context: Context,
    private val factory: TtsFactory,
    private val enginePackage: String,
    private val fallbackEngines: () -> Set<String>,
    private val readyTimeoutMs: Long = CATALOGUE_READY_TIMEOUT_MS,
    private val readTimeoutMs: Long = CATALOGUE_READ_TIMEOUT_MS,
    private val closeOn: Executor = Dispatchers.IO.asExecutor(),
) : TtsVoiceCatalogue {
    private val lock = Any()

    /** Written under [lock]. */
    @Volatile
    private var released = false

    /** Guarded by [lock]. Null after a failed or unverified start, until the next check reconnects. */
    private var connection: CatalogueConnection? = if (reachesOnlyEnginePackage()) connect() else null

    /**
     * Waits a bounded time for the connection, then reads its catalogue. A connection that failed to start, or that
     * Android could have bound to another engine, is closed, and the next check opens a fresh one.
     */
    override fun read(): TtsVoiceRead {
        val current =
            if (reachesOnlyEnginePackage()) {
                synchronized(lock) { if (released) null else connection ?: connect().also { connection = it } }
            } else {
                discard(synchronized(lock) { connection })
                null
            }
        val voices = current?.read(readyTimeoutMs, readTimeoutMs)
        // Rechecked after the read, so a connection survives only while no other engine could have been bound.
        val verified = current != null && reachesOnlyEnginePackage()
        if (current != null && (current.failed || !verified)) discard(current)
        return when {
            // A read that was in flight when its engine was replaced answers for a connection that is gone.
            released -> TtsVoiceRead.Unreadable
            !verified -> TtsVoiceRead.EngineUnverified
            voices == null -> TtsVoiceRead.Unreadable
            else -> TtsVoiceRead.Listed(voices)
        }
    }

    /**
     * Closes the connection with the playback engine it belongs to, voiding any read in flight. It returns at once,
     * even on the main thread: Android makes the shutdown wait for that read, so the shutdown runs on [closeOn].
     */
    fun release() {
        val last =
            synchronized(lock) {
                released = true
                connection.also { connection = null }
            }
        last?.let { closeOn.execute(it::close) }
    }

    /** Whether Android can bind no engine but [enginePackage] for this connection. A failed lookup proves nothing. */
    private fun reachesOnlyEnginePackage(): Boolean {
        val bindable = runCatching(fallbackEngines).getOrNull()
        return reachesOnly(bindable, enginePackage, requested = enginePackage)
    }

    /** Stops using [stale], if it is still the current connection, and closes it off the caller's thread. */
    private fun discard(stale: CatalogueConnection?) {
        if (stale == null) return
        synchronized(lock) { if (connection === stale) connection = null }
        closeOn.execute(stale::close)
    }

    /** Opens one catalogue connection to [enginePackage]. */
    private fun connect() = CatalogueConnection(context, factory, enginePackage)

    private companion object {
        const val CATALOGUE_READY_TIMEOUT_MS = 5_000L
        const val CATALOGUE_READ_TIMEOUT_MS = 5_000L
    }
}

/** One framework connection that only reads voices, from the start Android reports until it is closed. */
private class CatalogueConnection(
    context: Context,
    factory: TtsFactory,
    enginePackage: String,
) {
    private val ready = CountDownLatch(1)

    /** The start status Android reported, or null while it is still starting. */
    @Volatile
    private var startStatus: Int? = null

    @Volatile
    private var closed = false

    /** Set when the start or a read overran its bound; such a connection is never read again. */
    @Volatile
    private var stuck = false

    /**
     * Runs each read, so a read that never returns holds this connection's thread rather than the caller's. Its thread
     * ends once idle.
     */
    private val reader =
        ThreadPoolExecutor(0, 1, READER_IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "tts-voice-catalogue").apply { isDaemon = true }
        }

    private val tts: TextToSpeech? =
        runCatching {
            factory.create(
                context,
                { status ->
                    startStatus = status
                    ready.countDown()
                },
                enginePackage,
            )
        }.getOrNull()

    /**
     * Whether this connection can never be read: it could not be created, Android reported a failed start, or its
     * start or a read overran its bound.
     */
    val failed: Boolean
        get() = tts == null || stuck || startStatus.let { it != null && it != TextToSpeech.SUCCESS }

    /**
     * Waits up to [readyTimeoutMs] for a successful start, then up to [readTimeoutMs] for the catalogue; null when it
     * is not usable. An overrun marks the connection [failed], and a read that answers after it is discarded.
     */
    fun read(
        readyTimeoutMs: Long,
        readTimeoutMs: Long,
    ): Collection<Voice>? {
        val started = tts != null && ready.await(readyTimeoutMs, TimeUnit.MILLISECONDS)
        if (tts != null && !started) stuck = true
        val usable = tts?.takeIf { started && startStatus == TextToSpeech.SUCCESS && !closed && !stuck }
        return usable?.let(::readVoices)?.let { pending -> awaitVoices(pending, readTimeoutMs) }
    }

    /** Starts reading [tts]'s voices on this connection's own thread. */
    private fun readVoices(tts: TextToSpeech): FutureTask<Collection<Voice>?> =
        FutureTask<Collection<Voice>?> { runCatching { tts.voices }.getOrNull() }.also(reader::execute)

    /** The voices [pending] read within [timeoutMs], or null when it failed or overran, which marks this stuck. */
    private fun awaitVoices(
        pending: FutureTask<Collection<Voice>?>,
        timeoutMs: Long,
    ): Collection<Voice>? =
        runCatching { pending.get(timeoutMs, TimeUnit.MILLISECONDS) }
            .onFailure { failure ->
                if (failure is TimeoutException) stuck = true
                if (failure is InterruptedException) Thread.currentThread().interrupt()
            }.getOrNull()

    /** Shuts the framework connection down. */
    fun close() {
        closed = true
        reader.shutdown()
        tts?.shutdown()
    }
}

/** How long an idle catalogue reader keeps its thread. */
private const val READER_IDLE_SECONDS = 30L
