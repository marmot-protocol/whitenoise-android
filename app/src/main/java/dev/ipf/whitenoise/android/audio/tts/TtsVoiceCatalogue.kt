package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Reads a speech engine's current voices for the per-sentence offline-voice check. */
fun interface TtsVoiceCatalogue {
    /** The engine's voices now, or null when they cannot be read. May block, so call it off the main thread. */
    fun voices(): Collection<Voice>?
}

/**
 * A second connection to the playback engine, used only to read its voice catalogue; it never receives text. Android
 * runs one call at a time per [TextToSpeech] instance and a catalogue read is a long binder call, so reading over its
 * own connection keeps it from holding up the playback connection's stop and language change. A connection that fails
 * to start is replaced at the next check, so a transient failure does not refuse every later sentence.
 */
class ConnectedTtsVoiceCatalogue(
    private val context: Context,
    private val factory: TtsFactory,
    private val enginePackage: String,
    private val readyTimeoutMs: Long = CATALOGUE_READY_TIMEOUT_MS,
    private val closeOn: Executor = Dispatchers.IO.asExecutor(),
) : TtsVoiceCatalogue {
    private val lock = Any()

    /** Written under [lock]. */
    @Volatile
    private var released = false

    /** Guarded by [lock]. Null after a failed start, until the next check reconnects. */
    private var connection: CatalogueConnection? = connect()

    /**
     * Waits a bounded time for the connection, then reads its catalogue; null when it is not usable. A connection that
     * failed to start yields null and is closed, and the next check opens a fresh one.
     */
    override fun voices(): Collection<Voice>? {
        val current =
            synchronized(lock) {
                if (released) return null
                connection ?: connect().also { connection = it }
            }
        val voices = current.read(readyTimeoutMs)
        if (current.failed) {
            synchronized(lock) { if (connection === current) connection = null }
            current.close()
        }
        // A read that was in flight when its engine was replaced answers for a connection that is gone.
        return voices.takeUnless { released }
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

    /** Opens one catalogue connection to [enginePackage]. */
    private fun connect() = CatalogueConnection(context, factory, enginePackage)

    private companion object {
        const val CATALOGUE_READY_TIMEOUT_MS = 5_000L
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

    /** Whether this connection can never be read: it could not be created, or Android reported a failed start. */
    val failed: Boolean
        get() = tts == null || startStatus.let { it != null && it != TextToSpeech.SUCCESS }

    /** Waits up to [timeoutMs] for a successful start, then reads the catalogue; null when it is not usable. */
    fun read(timeoutMs: Long): Collection<Voice>? {
        val usable =
            tts?.takeIf {
                ready.await(timeoutMs, TimeUnit.MILLISECONDS) && startStatus == TextToSpeech.SUCCESS && !closed
            }
        return usable?.let { runCatching { it.voices }.getOrNull() }
    }

    /** Shuts the framework connection down. */
    fun close() {
        closed = true
        tts?.shutdown()
    }
}
