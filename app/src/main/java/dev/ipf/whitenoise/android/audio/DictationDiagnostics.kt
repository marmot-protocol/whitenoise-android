package dev.ipf.whitenoise.android.audio

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.util.Log
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.deleteDirectorySafely
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

private const val DIAGNOSTIC_BARRIER_TIMEOUT_SECONDS = 5L
private const val DICTATION_DIAGNOSTICS_DIRECTORY = "dictation-diagnostics"

/** Unwraps Activity or Service contexts (including self-returning wrappers) while keeping test wrappers. */
internal fun nonLeakingStorageContext(context: Context): Context {
    var current: Context? = context
    while (current != null) {
        if (current is Activity || current is Service) return current.applicationContext ?: current
        current = (current as? ContextWrapper)?.baseContext
    }
    return context
}

/** A process-wide diagnostic sink; capture and speech callbacks never perform disk IO. */
internal object DictationDiagnostics {
    @Volatile private var storageContext: Context? = null

    @Volatile private var recorder: DictationDiagnosticRecorder? = null

    @Volatile var activeSession: Long = 0

    @Volatile private var enabled = false

    /** Retains the storage context without touching disk; the recorder and directory initialize lazily off-main. */
    @Synchronized
    fun attach(context: Context) {
        recorder?.close()
        recorder = null
        storageContext = nonLeakingStorageContext(context)
        activeSession = 0
        enabled = false
    }

    /** Updates recording consent and initializes the background recorder lazily only when enabled. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DictationDiagnostics.
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            ensureRecorder()?.setEnabled(true)
            this.enabled = true
        } else {
            this.enabled = false
            recorder?.setEnabled(false)
        }
    }

    /** Appends one correlated dictation diagnostic event to Logcat and, when enabled, the private recorder. */
    fun record(event: String) {
        val correlated = "$event active_session=$activeSession uptime_ms=${SystemClock.elapsedRealtime()}"
        // Release builds reach Logcat only while the person has local diagnostics turned on.
        if (enabled || BuildConfig.DEBUG) Log.i("WNDictation", correlated)
        if (enabled) recorder?.record(correlated)
    }

    /** Called on the export IO dispatcher; a barrier includes accepted events before the snapshot. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DictationDiagnostics.
    fun snapshot(): Map<String, ByteArray> = ensureRecorder()?.snapshot().orEmpty()

    /** Clears retained dictation diagnostic files on disk, resolving storage lazily if not yet initialized. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DictationDiagnostics.
    fun clear(): Boolean = ensureRecorder()?.clear() ?: false

    /** Returns the attached recorder, constructing it lazily with an off-main directory provider. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DictationDiagnostics.
    @Synchronized
    private fun ensureRecorder(): DictationDiagnosticRecorder? =
        recorder ?: storageContext?.let { context ->
            DictationDiagnosticRecorder(
                DictationDiagnosticStore(
                    directoryProvider = { File(context.noBackupFilesDir, DICTATION_DIAGNOSTICS_DIRECTORY) },
                    buildRevision = AppRevision.SHORT_SHA,
                ),
            ).also { recorder = it }
        }

    /**
     * Drains queued dictation diagnostic writes and deletes `noBackupFilesDir/dictation-diagnostics` from disk,
     * falling back to direct symlink-safe removal if unattached or if the writer barrier fails (#5398).
     */
    fun wipe(noBackupFilesDir: File): Boolean {
        val activeRecorder = recorder
        val recorderResult = runCatching { activeRecorder?.wipe() ?: false }
        val directory = File(noBackupFilesDir, DICTATION_DIAGNOSTICS_DIRECTORY)
        val directResult =
            runCatching {
                if (activeRecorder == null || recorderResult.isFailure || directory.exists()) {
                    deleteDirectorySafely(directory)
                } else {
                    false
                }
            }
        val failure = recorderResult.exceptionOrNull() ?: directResult.exceptionOrNull()
        if (failure != null) {
            directResult.exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
            throw failure
        }
        return recorderResult.getOrThrow() || directResult.getOrThrow()
    }
}

internal class DictationDiagnosticRecorder(
    private val store: DictationDiagnosticStore,
    queueCapacity: Int = 256,
    private val barrierTimeoutSeconds: Long = DIAGNOSTIC_BARRIER_TIMEOUT_SECONDS,
) : AutoCloseable {
    private val executor =
        ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(queueCapacity),
            { runnable -> Thread(runnable, "dictation-diagnostics").apply { isDaemon = true } },
        )
    private val dropped = AtomicLong()
    private val filtered = AtomicLong()
    private val epoch = AtomicLong()

    @Volatile private var enabled = false

    /** Revocation invalidates queued work immediately and preserves previously stored files. */
    @Synchronized
    fun setEnabled(value: Boolean) {
        if (enabled != value) {
            enabled = value
            epoch.incrementAndGet()
        }
    }

    @Synchronized
    fun record(event: String) {
        if (!enabled) return
        val parsed =
            DictationDiagnosticSchema.parse(event) ?: run {
                dropped.incrementAndGet()
                return
            }
        filtered.addAndGet(parsed.filteredFields)
        recordFields(parsed.fields)
    }

    /** Queues an already allowlisted host diagnostic record without performing IO on its caller. */
    @Synchronized
    internal fun recordFields(fields: Map<String, Any>) {
        if (!enabled) return
        val capturedEpoch = epoch.get()
        runCatching {
            executor.execute {
                if (enabled && epoch.get() == capturedEpoch) {
                    runCatching { store.append(fields) }.onFailure { dropped.incrementAndGet() }
                }
            }
        }.onFailure { dropped.incrementAndGet() }
    }

    @Suppress("SwallowedException") // Export a closed failure code rather than private exception detail.
    fun snapshot(): Map<String, ByteArray> =
        try {
            executor
                .submit<Map<String, ByteArray>> { store.snapshot(enabled, dropped.get(), filtered.get()) }
                .get(barrierTimeoutSeconds, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            store.unavailableSnapshot(enabled, dropped.get(), "queue_full", filtered.get())
        } catch (_: TimeoutException) {
            store.unavailableSnapshot(enabled, dropped.get(), "barrier_timeout", filtered.get())
        } catch (failure: ExecutionException) {
            if (failure.cause is CancellationException) throw requireNotNull(failure.cause)
            store.unavailableSnapshot(enabled, dropped.get(), "store_failed", filtered.get())
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        }

    fun clear(): Boolean {
        val clearing =
            synchronized(this) {
                epoch.incrementAndGet()
                executor.submit<Boolean> {
                    val removed = store.clear()
                    dropped.set(0)
                    filtered.set(0)
                    removed
                }
            }
        return clearing.get(barrierTimeoutSeconds, TimeUnit.SECONDS)
    }

    /**
     * Invalidates queued writes, waits for the writer barrier, and removes the diagnostic directory on disk (#5398).
     */
    fun wipe(): Boolean {
        val wiping =
            synchronized(this) {
                epoch.incrementAndGet()
                executor.submit<Boolean> {
                    val removed = store.wipeDirectory()
                    dropped.set(0)
                    filtered.set(0)
                    removed
                }
            }
        return wiping.get(barrierTimeoutSeconds, TimeUnit.SECONDS)
    }

    override fun close() {
        setEnabled(false)
        executor.shutdownNow()
    }
}
