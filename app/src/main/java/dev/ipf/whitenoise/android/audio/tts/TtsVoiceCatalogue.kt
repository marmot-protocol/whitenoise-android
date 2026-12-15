package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Reads a speech engine's current voices for the per-sentence offline-voice check. */
fun interface TtsVoiceCatalogue {
    /** What the playback engine's voice catalogue holds now. May block, so call it off the main thread. */
    fun read(): TtsVoiceRead

    /** Pre-opens the catalogue connection off the main thread when playback begins, without reading voices. */
    fun warmUp() = Unit
}

/** The outcome of one catalogue read. */
sealed interface TtsVoiceRead {
    /** The voices the playback engine lists now, plus any fresh post-read services snapshot. */
    class Listed internal constructor(
        val voices: Collection<Voice>,
        internal val postReadServices: TtsServicesSnapshot?,
    ) : TtsVoiceRead {
        constructor(voices: Collection<Voice>) : this(voices, null)
    }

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
 * to start, does not report its start in time, or answers a read with nothing, as a disconnected one does, is replaced
 * at the next check, so a transient failure does not refuse every later sentence.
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
    private val closeOn: Executor = Dispatchers.IO.asExecutor(),
) : TtsVoiceCatalogue {
    /** Optional single-pass snapshot supplier used when [fallbackEngines] reads platform PM/Settings. */
    @Volatile
    internal var captureServices: (() -> TtsServicesSnapshot)? = null

    /** Executor used to open new framework catalogue connections under [readyTimeoutMs]. */
    @Volatile
    internal var openOn: Executor = Dispatchers.IO.asExecutor()

    private val lock = Any()

    /** Written under [lock]. */
    @Volatile
    private var released = false

    /**
     * Guarded by [lock], though it is opened outside it. Null until the first check opens it, on that check's
     * thread rather than where the engine is attached, and after a failed or unverified start, until the next check
     * reconnects.
     */
    private var connection: CatalogueConnection? = null
    private var pendingOpen: PendingCatalogueOpen? = null

    /** True while an abandoned framework constructor is wedged and blocking new catalogue opens on this handle. */
    internal val hasAbandonedOpen: Boolean
        get() = synchronized(lock) { pendingOpen?.abandoned == true }

    /**
     * Pre-opens the catalogue connection off the caller's thread when playback is about to begin, only while
     * [enginePackage] is the sole bindable engine. Never reads voices and never opens after [release].
     */
    override fun warmUp() {
        synchronized(lock) { if (released || connection != null) return }
        if (reachesOnlyEnginePackage().first) {
            currentOrConnect()
        } else {
            discard(synchronized(lock) { connection })
        }
    }

    /**
     * Waits a bounded time for the connection, then reads its catalogue. A connection that failed to start, or that
     * Android could have bound to another engine, is closed, and the next check opens a fresh one.
     */
    override fun read(): TtsVoiceRead {
        val engineOnly = reachesOnlyEnginePackage().first
        val current =
            if (engineOnly) {
                currentOrConnect()
            } else {
                discard(synchronized(lock) { connection })
                null
            }
        val voices = current?.read(readyTimeoutMs)
        // Rechecked after the read, so a connection survives only while no other engine could have been bound.
        val postRead = if (current != null) reachesOnlyEnginePackage() else engineOnly to null
        val verified = postRead.first
        if (current != null && (current.failed || !verified)) discard(current)
        return when {
            // A read that was in flight when its engine was replaced answers for a connection that is gone.
            released -> TtsVoiceRead.Unreadable
            !verified -> TtsVoiceRead.EngineUnverified
            voices == null -> TtsVoiceRead.Unreadable
            else -> TtsVoiceRead.Listed(voices, postRead.second)
        }
    }

    /**
     * Closes the connection with the playback engine it belongs to, voiding any read in flight. It returns at once,
     * even on the main thread: Android makes the shutdown wait for that read, so the shutdown runs on [closeOn].
     */
    fun release() {
        val (last, pending) =
            synchronized(lock) {
                released = true
                connection.also { connection = null } to pendingOpen.also { pendingOpen = null }
            }
        last?.let { closeOn.execute(it::close) }
        pending?.let(::abandonPendingOpen)
    }

    /**
     * Opens a new connection off [lock] with a bounded timeout so a wedged framework bind during warm-up or read
     * cannot strand the caller indefinitely. One in-flight open is shared across concurrent callers; an abandoned open
     * blocks duplicate binds until it finishes and closes its late connection exactly once.
     */
    private fun currentOrConnect(): CatalogueConnection? {
        val pending = acquireOrStartPendingOpen() ?: return synchronized(lock) { if (released) null else connection }
        return awaitCatalogueOpen(pending)?.let { fresh ->
            var shouldCloseFresh = false
            val installed =
                synchronized(lock) {
                    if (pendingOpen === pending) pendingOpen = null
                    if (released || pending.abandoned) {
                        if (!pending.closed) {
                            pending.closed = true
                            shouldCloseFresh = true
                        }
                        null
                    } else {
                        connection ?: fresh.also {
                            connection = it
                            pending.adopted = true
                        }
                    }
                }
            if (shouldCloseFresh) closeOn.execute(fresh::close)
            installed
        }
    }

    private fun acquireOrStartPendingOpen(): PendingCatalogueOpen? =
        synchronized(lock) {
            val active = pendingOpen
            when {
                released || connection != null -> null
                active != null -> active.takeUnless { it.abandoned }
                else -> {
                    val created =
                        PendingCatalogueOpen(
                            CompletableFuture.supplyAsync(
                                { CatalogueConnection(context, factory, enginePackage) },
                                openOn,
                            ),
                        )
                    pendingOpen = created
                    created
                }
            }
        }

    private fun awaitCatalogueOpen(pending: PendingCatalogueOpen): CatalogueConnection? =
        try {
            pending.future.get(readyTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            abandonPendingOpen(pending)
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            abandonPendingOpen(pending)
            null
        } catch (_: ExecutionException) {
            synchronized(lock) { if (pendingOpen === pending) pendingOpen = null }
            null
        }

    private fun abandonPendingOpen(pending: PendingCatalogueOpen) {
        val shouldAbandon =
            synchronized(lock) {
                if (pending.adopted || pending.abandoned) {
                    false
                } else {
                    pending.abandoned = true
                    true
                }
            }
        if (!shouldAbandon) return
        pending.future.whenComplete { late, error ->
            val shouldClose =
                synchronized(lock) {
                    if (pendingOpen === pending) pendingOpen = null
                    if (pending.adopted || pending.closed) {
                        false
                    } else {
                        pending.closed = true
                        true
                    }
                }
            if (shouldClose && error == null && late != null) {
                closeOn.execute(late::close)
            }
        }
    }

    /** Whether Android can bind no engine but [enginePackage], plus any single-pass services snapshot captured. */
    private fun reachesOnlyEnginePackage(): Pair<Boolean, TtsServicesSnapshot?> {
        val provider = captureServices
        val snapshot = provider?.let { runCatching(it).getOrNull() }
        val bindable = if (provider != null) snapshot?.bindable else runCatching(fallbackEngines).getOrNull()
        return reachesOnly(bindable, enginePackage, requested = enginePackage) to snapshot
    }

    /** Stops using [stale], if it is still the current connection, and closes it off the caller's thread. */
    private fun discard(stale: CatalogueConnection?) {
        if (stale == null) return
        synchronized(lock) { if (connection === stale) connection = null }
        closeOn.execute(stale::close)
    }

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

    private val closed = AtomicBoolean(false)

    /** Set when the start was not reported in time or a read answered nothing; the next check reconnects. */
    @Volatile
    private var unusable = false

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
     * Whether this connection should not be read again: it could not be created, Android reported a failed start, its
     * start was not reported in time, or a read answered nothing.
     */
    val failed: Boolean
        get() = tts == null || unusable || startStatus.let { it != null && it != TextToSpeech.SUCCESS }

    /** Waits up to [timeoutMs] for a successful start, then reads the catalogue; null when it is not usable. */
    fun read(timeoutMs: Long): Collection<Voice>? {
        val started = tts != null && ready.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (tts != null && !started) unusable = true
        val usable = tts?.takeIf { started && startStatus == TextToSpeech.SUCCESS && !closed.get() }
        return usable?.let { connection ->
            runCatching { connection.voices }.getOrNull().also { voices -> if (voices == null) unusable = true }
        }
    }

    /** Shuts the framework connection down at most once. */
    fun close() {
        if (closed.compareAndSet(false, true)) tts?.shutdown()
    }
}

private class PendingCatalogueOpen(
    val future: CompletableFuture<CatalogueConnection>,
    var abandoned: Boolean = false,
    var adopted: Boolean = false,
    var closed: Boolean = false,
)

/** Tracks calls and stalls that can strand a connection while leaving it safe to stop or replace. */
internal class TtsConnectionHealth(
    clock: () -> Long = SystemClock::elapsedRealtime,
) {
    val voiceRead = TtsTrackedCall(clock)
    val languageChange = TtsTrackedCall(clock)

    @Volatile
    private var playbackStalled = false

    @Volatile
    private var catalogueOpenAbandoned: () -> Boolean = { false }

    val stalled: Boolean
        get() {
            val callOverdue = voiceRead.overdue || languageChange.overdue
            return playbackStalled || callOverdue || catalogueOpenAbandoned()
        }

    /** Marks this connection unhealthy after a confirmed silent playback stall so refresh replaces it. */
    fun markPlaybackStalled() {
        playbackStalled = true
    }

    /** Reports a permanently abandoned catalogue open into connection health so refresh/retry replaces the handle. */
    fun observeCatalogueAbandoned(isAbandoned: () -> Boolean) {
        catalogueOpenAbandoned = isAbandoned
    }
}

/** One call lane, with a single writer at a time and a lock-free health check for Refresh. */
internal class TtsTrackedCall(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile
    private var startedAtMs: Long? = null

    val overdue: Boolean
        get() = startedAtMs?.let { clock() - it >= STALLED_CALL_MS } ?: false

    /** Keeps waiting for audio to end outside the measured call. */
    fun <T> measure(block: () -> T): T {
        startedAtMs = clock()
        return try {
            block()
        } finally {
            startedAtMs = null
        }
    }

    private companion object {
        /** Allows the catalogue's five-second startup window and time for the voice read that follows. */
        const val STALLED_CALL_MS = 10_000L
    }
}
