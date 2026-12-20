package dev.ipf.whitenoise.android.diagnostics

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.audio.DictationDiagnosticRecorder
import dev.ipf.whitenoise.android.audio.DictationDiagnosticStore
import dev.ipf.whitenoise.android.audio.nonLeakingStorageContext
import dev.ipf.whitenoise.android.core.deleteDirectorySafely
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Closed native/host failure vocabulary: no message, identity, route or raw exception ever enters a trace. */
internal enum class DmCreationFailure {
    NONE,
    MISSING_KEY_PACKAGE,
    MISSING_INBOX,
    INVALID_KEY_PACKAGE,
    INVALID_IDENTITY,
    HYDRATION_PENDING,
    INDEX_NOT_READY,
    LOOKUP_TIMEOUT,
    LOOKUP_UNAVAILABLE,
    OTHER_BINDING_ERROR,
    CREATED_PROJECTION_UNAVAILABLE,
    PUBLISH,
    CANCELLED,
    OWNER_REPLACED,
    UNKNOWN,
}

/** Maps only published binding types; discovery completeness and Welcome outcomes remain unavailable. */
internal fun dmCreationFailure(error: Throwable): DmCreationFailure =
    when (error) {
        is CancellationException -> DmCreationFailure.CANCELLED
        // Obsolete-only KeyPackages arrived as InvalidKeyPackageEvent before MDK typed them (mdk#1975).
        is MarmotKitException.MissingKeyPackage ->
            if (error.reason == MissingKeyPackageReasonFfi.OBSOLETE_ONLY) {
                DmCreationFailure.INVALID_KEY_PACKAGE
            } else {
                DmCreationFailure.MISSING_KEY_PACKAGE
            }
        is MarmotKitException.DirectoryLookupIncomplete -> DmCreationFailure.LOOKUP_UNAVAILABLE
        is MarmotKitException.MissingMemberInboxRoute -> DmCreationFailure.MISSING_INBOX
        is MarmotKitException.InvalidKeyPackageEvent -> DmCreationFailure.INVALID_KEY_PACKAGE
        is MarmotKitException.InvalidIdentity -> DmCreationFailure.INVALID_IDENTITY
        is MarmotKitException.GroupHydrationPending -> DmCreationFailure.HYDRATION_PENDING
        is MarmotKitException.DirectConversationIndexNotReady -> DmCreationFailure.INDEX_NOT_READY
        is MarmotKitException.CreatedGroupProjectionUnavailable,
        is MarmotKitException.CreatedGroupMemberReportUnavailable,
        -> DmCreationFailure.CREATED_PROJECTION_UNAVAILABLE
        is MarmotKitException.Publish, is MarmotKitException.NoUsableRelay -> DmCreationFailure.PUBLISH
        is MarmotKitException -> DmCreationFailure.OTHER_BINDING_ERROR
        else -> DmCreationFailure.UNKNOWN
    }

/** Closed Android-visible operation boundaries; native subphase distinctions remain unavailable. */
internal enum class DmCreationPhase {
    PREWARM,
    EXISTING_LOOKUP,
    CREATE,
    PROJECTION,
    FIRST_FRAME,
    OWNER,
    RECIPIENTS,
    ROSTER,
    RECONCILIATION,
}

internal enum class CreationOperation { DM_CREATE_OPEN, GROUP_CREATE, GROUP_INVITE }

internal enum class DmCreationOutcome { START, SUCCESS, FAILURE, CANCELLED, REPLACED }

/** One transient screen/recipient interaction, with no identity-bearing or persisted correlation key. */
internal class DmCreationInteraction(
    private val emit: (Map<String, Any>) -> Unit = defaultDmCreationEmit(),
    private val nowNanos: () -> Long = System::nanoTime,
    private val operation: CreationOperation = CreationOperation.DM_CREATE_OPEN,
) {
    private val token = UUID.randomUUID().toString()
    private val start = nowNanos()
    private val attempts = AtomicLong(-1L)

    /** Retries stay related without retaining any recipient/account/group identifier. */
    fun nextAttempt(): DmCreationAttempt = attempt(attempts.updateAndGet { (it + 1L).coerceAtLeast(1L) })

    /** Every re-preparation gets a distinct ordinal; the initial preparation can precede tap ordinal one. */
    fun preparation(): DmCreationAttempt = attempt(attempts.incrementAndGet())

    /** Separates overlapping preparation phases while keeping one interaction clock and attempt owner. */
    private fun attempt(ordinal: Long): DmCreationAttempt {
        val starts = ConcurrentHashMap<DmCreationPhase, Long>()
        return DmCreationAttempt { phase, outcome, failure ->
            val now = nowNanos()
            if (outcome == DmCreationOutcome.START) starts[phase] = now
            val duration = starts[phase]?.let { ((now - it) / NANOS_PER_MS).coerceIn(0, MAX_ELAPSED_MS) } ?: -1L
            emit(
                mapOf(
                    "operation" to operation.name.lowercase(java.util.Locale.ROOT),
                    "interaction" to token,
                    "attempt" to ordinal,
                    "phase" to phase.name.lowercase(java.util.Locale.ROOT),
                    "outcome" to outcome.name.lowercase(java.util.Locale.ROOT),
                    "failure" to failure.name.lowercase(java.util.Locale.ROOT),
                    "elapsed_ms" to ((now - start) / NANOS_PER_MS).coerceIn(0, MAX_ELAPSED_MS),
                    "phase_duration_ms" to duration,
                    "native_phase_detail" to "unavailable",
                ),
            )
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val MAX_ELAPSED_MS = 86_400_000L

        fun defaultDmCreationEmit(): (Map<String, Any>) -> Unit {
            val startedGeneration = DmCreationDiagnostics.generation
            return { fields -> DmCreationDiagnostics.record(fields, expectedGeneration = startedGeneration) }
        }
    }
}

/** Carries only a diagnostic callback, never recipient data or a native command. */
internal class DmCreationAttempt(
    private val emit: (DmCreationPhase, DmCreationOutcome, DmCreationFailure) -> Unit,
) {
    private val phaseFailures = ConcurrentHashMap<DmCreationPhase, DmCreationFailure>()

    /** Emits one typed boundary result without consulting private exception messages or stack contents. */
    fun record(
        phase: DmCreationPhase,
        outcome: DmCreationOutcome,
        failure: DmCreationFailure = DmCreationFailure.NONE,
    ) {
        if (outcome == DmCreationOutcome.START) phaseFailures.remove(phase)
        if (outcome == DmCreationOutcome.FAILURE || outcome == DmCreationOutcome.CANCELLED) {
            phaseFailures[phase] = failure
        }
        emit(phase, outcome, failure)
    }

    /** Both preparation and taps classify an uncertain resolution identically, preserving any typed native cause. */
    fun lookupFinished(definitive: Boolean) =
        record(
            DmCreationPhase.EXISTING_LOOKUP,
            if (definitive) DmCreationOutcome.SUCCESS else DmCreationOutcome.FAILURE,
            if (definitive) {
                DmCreationFailure.NONE
            } else {
                phaseFailures[DmCreationPhase.EXISTING_LOOKUP] ?: DmCreationFailure.LOOKUP_UNAVAILABLE
            },
        )

    /** Lifecycle replacement is distinct from a caller cancellation and carries no owner identifiers. */
    fun ownerReplaced() = record(DmCreationPhase.OWNER, DmCreationOutcome.REPLACED, DmCreationFailure.OWNER_REPLACED)

    /** Failure attribution remains bound to this captured attempt even after its UI owner is replaced. */
    fun failed(
        phase: DmCreationPhase,
        error: Throwable,
    ) = record(
        phase,
        if (error is CancellationException) DmCreationOutcome.CANCELLED else DmCreationOutcome.FAILURE,
        dmCreationFailure(error),
    )
}

/** Bounded, opt-in local diagnostics share the existing private writer/retention/export controls. */
internal object DmCreationDiagnostics {
    @Volatile private var storageContext: Context? = null

    @Volatile private var recorder: DictationDiagnosticRecorder? = null

    @Volatile private var enabled = false
    private val wipeGeneration = AtomicLong(0L)
    private val pendingFrames = mutableStateMapOf<Destination, PendingFrame>()

    /** Generation fenced by clears and wipes so pre-wipe interactions cannot recreate deleted logs (#5398). */
    val generation: Long get() = wipeGeneration.get()

    /** Installs an independent no-backup stream lazily; no disk access runs during startup attach (#5663). */
    @Synchronized
    fun attach(context: Context) {
        enabled = false
        recorder?.close()
        recorder = null
        storageContext = nonLeakingStorageContext(context)
        synchronized(pendingFrames) { pendingFrames.clear() }
    }

    /** Uses the same audit recording/disclosure grant and immediate revoke fence as other local diagnostics. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DmCreationDiagnostics.
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (!enabled) this.enabled = false
        synchronized(pendingFrames) {
            if (!enabled) {
                pendingFrames.clear()
                recorder?.setEnabled(false)
            } else {
                val active = ensureRecorder()
                active?.setEnabled(true)
                this.enabled = active != null
            }
        }
    }

    /** Adds only compile-time/public platform context; drops emissions from retired generations (#5398). */
    fun record(
        fields: Map<String, Any>,
        expectedGeneration: Long? = null,
    ) {
        if (expectedGeneration != null && wipeGeneration.get() != expectedGeneration) return
        val safe = creationDiagnosticFields(fields) ?: return
        val context = safe + buildContext
        // Logging never throws into an invitation, and never carries raw exceptions or identities.
        // Release builds reach Logcat only while the person has local diagnostics turned on.
        if (enabled || BuildConfig.DEBUG) {
            runCatching { Log.i("GroupCreation", context.entries.joinToString(" ") { "${it.key}=${it.value}" }) }
        }
        if (enabled) runCatching { recorder?.recordFields(context) }
    }

    private val buildContext by lazy {
        mapOf(
            "app_version" to safeBuildToken(BuildConfig.VERSION_NAME),
            "app_version_code" to BuildConfig.VERSION_CODE,
            "distribution" to safeBuildToken(BuildConfig.FLAVOR_distribution),
            "android_api" to Build.VERSION.SDK_INT,
            "mdk_revision" to safeBuildToken(BuildConfig.MDK_SHORT_SHA),
        )
    }

    /** Called by the existing user-approved archive exporter on its IO dispatcher. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DmCreationDiagnostics.
    fun snapshot(): Map<String, ByteArray> = ensureRecorder()?.snapshot().orEmpty()

    /** Clear retires pending frame tickets, fences prior interactions, and removes the bounded history. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DmCreationDiagnostics.
    fun clear(): Boolean {
        wipeGeneration.incrementAndGet()
        synchronized(pendingFrames) { pendingFrames.clear() }
        return ensureRecorder()?.clear() ?: false
    }

    /** Returns the attached recorder, constructing it lazily with an off-main directory provider. */
    @Suppress("MissingUseCall") // Long-lived singleton recorder owned by DmCreationDiagnostics.
    @Synchronized
    private fun ensureRecorder(): DictationDiagnosticRecorder? =
        recorder ?: storageContext?.let { context ->
            DictationDiagnosticRecorder(
                DictationDiagnosticStore(
                    directoryProvider = { File(context.noBackupFilesDir, DM_CREATION_DIAGNOSTICS_DIRECTORY) },
                    buildRevision = AppRevision.SHORT_SHA,
                    filePrefix = "dm-create",
                ),
            ).also { recorder = it }
        }

    /**
     * Retires pending frame tickets, fences in-flight interactions, drains queued writes, and deletes
     * `noBackupFilesDir/dm-create-diagnostics` from disk, falling back to direct symlink-safe removal if unattached
     * or if the writer barrier fails (#5398).
     */
    fun wipe(noBackupFilesDir: File): Boolean {
        wipeGeneration.incrementAndGet()
        synchronized(pendingFrames) { pendingFrames.clear() }
        val activeRecorder = recorder
        val recorderResult = runCatching { activeRecorder?.wipe() ?: false }
        val directory = File(noBackupFilesDir, DM_CREATION_DIAGNOSTICS_DIRECTORY)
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

    /** A bounded navigation ticket correlates only the matching first frame, without serializing identities. */
    fun awaitFrame(
        account: String,
        group: String,
        generation: Int,
        attempt: DmCreationAttempt,
    ) {
        synchronized(pendingFrames) {
            if (!enabled) return
            attempt.record(DmCreationPhase.FIRST_FRAME, DmCreationOutcome.START)
            pruneFrames()
            val destination = Destination(account, group, generation)
            while (destination !in pendingFrames && pendingFrames.size >= MAX_PENDING_FRAMES) {
                pendingFrames.entries
                    .minByOrNull { it.value.createdAt }
                    ?.key
                    ?.let(pendingFrames::remove)
            }
            pendingFrames[destination] = PendingFrame(attempt, SystemClock.elapsedRealtime())
        }
    }

    /** Observable ticket identity also admits a new attempt into an already-mounted destination. */
    fun pendingFrame(
        account: String,
        group: String,
        generation: Int,
    ): DmCreationAttempt? =
        synchronized(pendingFrames) {
            pendingFrames[Destination(account, group, generation)]
                ?.takeIf { SystemClock.elapsedRealtime() - it.createdAt <= FRAME_TTL_MS }
                ?.attempt
        }

    /** Consumes the exact ticket once and rejects stale effects after a same-destination retry. */
    fun firstFrame(
        account: String,
        group: String,
        generation: Int,
        attempt: DmCreationAttempt,
    ) {
        synchronized(pendingFrames) {
            pruneFrames()
            val destination = Destination(account, group, generation)
            if (pendingFrames[destination]?.attempt === attempt) {
                pendingFrames.remove(destination)
                attempt.record(DmCreationPhase.FIRST_FRAME, DmCreationOutcome.SUCCESS)
            }
        }
    }

    /** Expires only in-memory first-frame tickets; trace retention is enforced by the disk store. */
    private fun pruneFrames() {
        val now = SystemClock.elapsedRealtime()
        pendingFrames.entries.removeAll { now - it.value.createdAt > FRAME_TTL_MS }
    }

    private data class Destination(
        val account: String,
        val group: String,
        val generation: Int,
    )

    private data class PendingFrame(
        val attempt: DmCreationAttempt,
        val createdAt: Long,
    )

    private const val DM_CREATION_DIAGNOSTICS_DIRECTORY = "dm-create-diagnostics"
    private const val MAX_PENDING_FRAMES = 8
    private const val FRAME_TTL_MS = 30_000L
}

private val DM_BUILD_TOKEN = Regex("[A-Za-z0-9._-]{1,80}")

/** Compile metadata is a small token rather than an arbitrary string from a provider or exception. */
private fun safeBuildToken(value: String): String = if (value.matches(DM_BUILD_TOKEN)) value else "unknown"

private const val CREATION_FIELD_COUNT = 9
private const val MAX_CREATION_ELAPSED_MS = 86_400_000L
private val CREATION_INTERACTION_TOKEN = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val CREATION_CODES =
    mapOf(
        "operation" to CreationOperation.entries.map { it.name.lowercase(java.util.Locale.ROOT) }.toSet(),
        "phase" to DmCreationPhase.entries.map { it.name.lowercase(java.util.Locale.ROOT) }.toSet(),
        "outcome" to DmCreationOutcome.entries.map { it.name.lowercase(java.util.Locale.ROOT) }.toSet(),
        "failure" to DmCreationFailure.entries.map { it.name.lowercase(java.util.Locale.ROOT) }.toSet(),
    )

/** Validate values as well as names before either diagnostic sink sees a record. */
internal fun creationDiagnosticFields(fields: Map<String, Any>): Map<String, Any>? {
    val safe = linkedMapOf<String, Any>()
    for ((key, allowed) in CREATION_CODES) {
        val value = fields[key] as? String
        if (value != null && value in allowed) safe[key] = value
    }
    val token = (fields["interaction"] as? String)?.takeIf { CREATION_INTERACTION_TOKEN.matches(it) }
    if (token != null) safe["interaction"] = token
    for (key in listOf("attempt", "elapsed_ms", "phase_duration_ms")) {
        val value = (fields[key] as? Number)?.toLong()?.takeIf { it in -1L..MAX_CREATION_ELAPSED_MS }
        if (value != null) safe[key] = value
    }
    safe["native_phase_detail"] = "unavailable"
    if (safe.size != CREATION_FIELD_COUNT) return null
    return listOf(
        "operation",
        "interaction",
        "attempt",
        "phase",
        "outcome",
        "failure",
        "elapsed_ms",
        "phase_duration_ms",
        "native_phase_detail",
    ).associateWithTo(linkedMapOf()) { safe.getValue(it) }
}

/** Keep operation terminal records independent of early returns from mutation admission. */
@Suppress("TooGenericExceptionCaught") // Trace unexpected admission failures without changing their propagation.
internal suspend fun DmCreationAttempt.traceInvitation(block: suspend () -> Boolean): Boolean {
    record(DmCreationPhase.OWNER, DmCreationOutcome.START)
    return try {
        block().also { finished(DmCreationPhase.OWNER, it) }
    } catch (cancelled: CancellationException) {
        failed(DmCreationPhase.OWNER, cancelled)
        throw cancelled
    } catch (failure: Exception) {
        failed(DmCreationPhase.OWNER, failure)
        throw failure
    }
}

internal fun DmCreationAttempt.finished(
    phase: DmCreationPhase,
    accepted: Boolean,
) = record(
    phase,
    if (accepted) DmCreationOutcome.SUCCESS else DmCreationOutcome.FAILURE,
    if (accepted) DmCreationFailure.NONE else DmCreationFailure.UNKNOWN,
)

internal fun DmCreationAttempt.projectionFinished(current: Boolean) {
    if (current) {
        record(DmCreationPhase.PROJECTION, DmCreationOutcome.SUCCESS)
    } else {
        record(DmCreationPhase.PROJECTION, DmCreationOutcome.REPLACED, DmCreationFailure.OWNER_REPLACED)
    }
}

internal fun DmCreationAttempt.invitationFailed(
    error: Throwable,
    invoked: Boolean,
    accepted: Boolean,
) = failed(
    when {
        accepted -> DmCreationPhase.PROJECTION
        invoked -> DmCreationPhase.CREATE
        else -> DmCreationPhase.RECIPIENTS
    },
    error,
)
