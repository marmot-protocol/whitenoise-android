package dev.ipf.whitenoise.android.diagnostics

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.deleteDirectorySafely
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Restricts compile-time source revisions to a short non-user-controlled token. */
private fun sanitizePerformanceRevision(value: String): String =
    value
        .take(PerformanceDiagnosticEmitter.REVISION_LENGTH_LIMIT)
        .takeIf { it.isNotEmpty() && it.all { character -> character.isLetterOrDigit() || character in "._-" } }
        ?: PerformanceDiagnosticEmitter.UNKNOWN_REVISION

/** Serializes the trace's operation labels: op, then interaction, recovery id and trigger when present. */
private fun StringBuilder.appendPerformanceOperation(trace: PerformanceTrace) {
    append(" op=")
    append(trace.operation.wireName)
    trace.interaction?.let {
        append(" interaction=")
        append(it.wireName)
    }
    if (trace.operation == PerformanceOperation.PUSH_RECOVERY) {
        append(" recovery=r#")
        append(trace.operationId)
    }
    trace.trigger?.let {
        append(" trigger=")
        append(it.wireName)
    }
}

/** Operations accepted by the privacy-reviewed WNPerf schema. */
internal enum class PerformanceOperation(
    val wireName: String,
) {
    PUSH_RECOVERY("push_recovery"),
    NOTIFICATION_POST("notification_post"),
    APP_START("app_start"),
    CHAT_OPEN("chat_open"),
    CHAT_LIST_REFRESH("chat_list_refresh"),
    TEXT_SEND("text_send"),
    MEDIA_SEND("media_send"),
    ATTACHMENT_FETCH("attachment_fetch"),
    SYNC_CATCH_UP("sync_catch_up"),
    CHAT_HISTORY_PAGE("chat_history_page"),
    GROUP_MEMBERSHIP_PENDING("group_membership_pending"),
    GROUP_MEMBERSHIP_PROJECTION("group_membership_projection"),
    MESSAGE_FORWARD("message_forward"),
    ACCOUNT_SWITCH("account_switch"),
    UNREAD_FILTER("unread_filter"),
    UNREAD_PREPARE("unread_prepare"),
    INTERACTION("interaction"),
}

/** Source-confirmed triggers accepted by recovery diagnostics. */
internal enum class PerformanceTrigger(
    val wireName: String,
) {
    FOREGROUND("foreground"),
    NETWORK_RECONNECT("network_reconnect"),
    PUSH_WAKE("push_wake"),
    CHAT_LIST_READINESS("chat_list_readiness"),
    EXPLICIT("explicit"),
}

internal enum class PerformanceResult(
    val wireName: String,
) {
    PENDING("pending"),
    SUCCESS("success"),
    FAILURE("failure"),
    DROPPED("dropped"),
}

internal enum class PerformanceLayer(
    val wireName: String,
) {
    ANDROID("android"),
    FFI("ffi"),
    MDK("mdk"),
    STORAGE("storage"),
    TRANSPORT("transport"),
}

/** Closed Android-visible send stage sampled by delayed-pending checkpoints. */
internal enum class PerformanceSendStage(
    val wireName: String,
) {
    OPTIMISTIC("optimistic"),
    WAITING_COMMIT_LOCK("waiting_commit_lock"),
    FFI_ADMISSION("ffi_admission"),
    ACCEPTED_PENDING("accepted_pending"),
    CONVERGENCE("convergence"),
    WAITING_PROJECTION("waiting_projection"),
    DELIVERY_UNCERTAIN("delivery_uncertain"),
}

/** Coarse connectivity snapshot; it deliberately exposes no relay identity or URL. */
internal enum class PerformanceConnectivity(
    val wireName: String,
) {
    OFFLINE("offline"),
    ONLINE_NO_RELAY("online_no_relay"),
    ONLINE_WITH_RELAY("online_with_relay"),
}

internal class PerformanceTrace internal constructor(
    val operation: PerformanceOperation,
    val trigger: PerformanceTrigger? = null,
    internal val sessionGeneration: Long,
    internal val operationId: Long,
    internal val startedAtMs: Long,
    val interaction: PerformanceInteraction? = null,
)

internal data class PerformanceDiagnosticStatus(
    val available: Boolean,
    val active: Boolean,
    val remainingMillis: Long,
    val emittedCount: Int,
    val droppedCount: Int,
) {
    companion object {
        val Unavailable = PerformanceDiagnosticStatus(false, false, 0L, 0, 0)
    }
}

/** Retains only the current session's already-sanitized lines beside the developer log sink. */
internal class PerformanceDiagnosticOutput(
    private val sink: (String) -> Unit,
) {
    private val retainedLines = ArrayDeque<String>()

    /** Publishes one line while enforcing the same hard cap as the diagnostic session. */
    @Synchronized
    fun emit(line: String) {
        sink(line)
        if (retainedLines.size == PerformanceDiagnosticEmitter.SESSION_EVENT_LIMIT) retainedLines.removeFirst()
        retainedLines.addLast(line)
    }

    /** Drops the previous session before a new explicit opt-in begins. */
    @Synchronized
    fun clear() = retainedLines.clear()

    /** Returns a stable copy for an explicit in-app support action. */
    @Synchronized
    fun snapshot(): List<String> = retainedLines.toList()
}

/**
 * Pure bounded emitter used by [PerformanceDiagnostics]. Event inputs are
 * limited to enums and bounded numbers; source revisions are compile-time
 * values restricted to a short safe character set. Identifiers and
 * user-controlled text therefore cannot enter serialized lines.
 */
internal class PerformanceDiagnosticEmitter(
    private val available: Boolean,
    appRevisionProvider: () -> String,
    mdkRevision: String,
    private val nowMs: () -> Long,
    sink: (String) -> Unit,
    private val onSessionStart: () -> Unit = {},
) {
    constructor(
        available: Boolean,
        appRevision: String,
        mdkRevision: String,
        nowMs: () -> Long,
        sink: (String) -> Unit,
        onSessionStart: () -> Unit = {},
    ) : this(
        available = available,
        appRevisionProvider = { appRevision },
        mdkRevision = mdkRevision,
        nowMs = nowMs,
        sink = sink,
        onSessionStart = onSessionStart,
    )

    private val appRevision: String by lazy { sanitizePerformanceRevision(appRevisionProvider()) }
    private val mdkRevision = sanitizePerformanceRevision(mdkRevision)
    internal val output = PerformanceDiagnosticOutput(sink)

    @Volatile
    private var activeUntilMs = 0L
    private var sessionStartedAtMs = 0L
    private var emittedCount = 0
    private var droppedCount = 0
    private var lastTrace: PerformanceTrace? = null
    private var droppedSummaryEmitted = false
    private var sessionGeneration = 0L
    private val operationCounter = AtomicLong(0L)

    /** Opens a fresh bounded session, or returns the remaining state of the active session. */
    @Synchronized
    fun start(): PerformanceDiagnosticStatus {
        if (!available) return PerformanceDiagnosticStatus.Unavailable
        val now = nowMs()
        if (!isActiveAt(now)) {
            sessionGeneration = nextCounter(sessionGeneration)
            activeUntilMs = now.coerceAtMost(Long.MAX_VALUE - SESSION_DURATION_MS) + SESSION_DURATION_MS
            sessionStartedAtMs = now
            emittedCount = 0
            droppedCount = 0
            lastTrace = null
            droppedSummaryEmitted = false
            output.clear()
            onSessionStart()
        }
        return statusAt(now)
    }

    /** Ends the active session immediately and emits its single bounded drop summary when needed. */
    @Synchronized
    fun stop(): PerformanceDiagnosticStatus {
        if (!available) return PerformanceDiagnosticStatus.Unavailable
        finishSession()
        return statusAt(nowMs())
    }

    /** Returns the current session state after applying the process-local expiry deadline. */
    @Synchronized
    fun status(): PerformanceDiagnosticStatus {
        val now = nowMs()
        expireIfNeeded(now)
        return if (available) statusAt(now) else PerformanceDiagnosticStatus.Unavailable
    }

    /** Volatile-only check for per-event input and frame hooks; [begin] still applies the deadline. */
    val sessionOpen: Boolean
        get() = available && activeUntilMs != 0L

    /** Starts an active diagnostic operation with an optional closed semantic trigger. */
    @Synchronized
    fun begin(
        operation: PerformanceOperation,
        trigger: PerformanceTrigger? = null,
        interaction: PerformanceInteraction? = null,
    ): PerformanceTrace? {
        val now = nowMs()
        expireIfNeeded(now)
        if (!isActiveAt(now)) return null
        return PerformanceTrace(
            operation = operation,
            trigger = trigger,
            sessionGeneration = sessionGeneration,
            operationId = operationCounter.updateAndGet(::nextCounter),
            startedAtMs = now,
            interaction = interaction,
        )
    }

    /** Records one schema-constrained phase when its trace belongs to the current active session. */
    @Synchronized
    fun record(
        trace: PerformanceTrace?,
        phase: PerformancePhase,
        elapsedMs: Long,
        durationMs: Long = 0L,
        result: PerformanceResult = PerformanceResult.SUCCESS,
        layer: PerformanceLayer = PerformanceLayer.ANDROID,
        attempt: Int? = null,
        connectedRelays: Int? = null,
        totalRelays: Int? = null,
        count: Int? = null,
        sendStage: PerformanceSendStage? = null,
        connectivity: PerformanceConnectivity? = null,
        attachmentState: PerformanceAttachmentState? = null,
        perceivedLoading: PerformancePerceivedLoading? = null,
    ) {
        val currentTrace = trace ?: return
        val now = nowMs()
        expireIfNeeded(now)
        val belongsToActiveSession =
            currentTrace.sessionGeneration == sessionGeneration && currentTrace.operationId > 0L
        if (
            !isActiveAt(now) ||
            !belongsToActiveSession ||
            durationMs.coerceAtLeast(0L) < phase.minimumDurationMs
        ) {
            return
        }
        lastTrace = currentTrace
        if (emittedCount >= DATA_EVENT_LIMIT) {
            droppedCount = (droppedCount + 1).coerceAtMost(NUMERIC_COUNT_LIMIT)
        } else {
            output.emit(
                formatLine(
                    trace = currentTrace,
                    phase = phase,
                    elapsedMs = elapsedMs,
                    durationMs = durationMs,
                    result = result,
                    layer = layer,
                    attempt = attempt,
                    connectedRelays = connectedRelays,
                    totalRelays = totalRelays,
                    count = count,
                    sendStage = sendStage,
                    connectivity = connectivity,
                    attachmentState = attachmentState,
                    perceivedLoading = perceivedLoading,
                ),
            )
            emittedCount += 1
        }
    }

    /** Serializes only closed enum labels and clamped numeric values into the local log schema. */
    private fun formatLine(
        trace: PerformanceTrace,
        phase: PerformancePhase,
        elapsedMs: Long,
        durationMs: Long,
        result: PerformanceResult,
        layer: PerformanceLayer,
        attempt: Int?,
        connectedRelays: Int?,
        totalRelays: Int?,
        count: Int?,
        sendStage: PerformanceSendStage?,
        connectivity: PerformanceConnectivity?,
        attachmentState: PerformanceAttachmentState?,
        perceivedLoading: PerformancePerceivedLoading? = null,
    ): String =
        buildString {
            append("schema=2 app_rev=")
            append(appRevision)
            append(" mdk_rev=")
            append(mdkRevision)
            append(" session=p#")
            append(trace.sessionGeneration)
            appendPerformanceOperation(trace)
            append(" phase=")
            append(phase.wireName)
            append(" elapsed_ms=")
            append(elapsedMs.coerceIn(0L, SESSION_DURATION_MS))
            append(" duration_ms=")
            append(durationMs.coerceIn(0L, SESSION_DURATION_MS))
            append(" result=")
            append(result.wireName)
            append(" layer=")
            append(layer.wireName)
            attempt?.let {
                append(" attempt=")
                append(it.coerceIn(0, ATTEMPT_LIMIT))
            }
            connectedRelays?.let {
                append(" relay_connected=")
                append(it.coerceIn(0, NUMERIC_COUNT_LIMIT))
            }
            totalRelays?.let {
                append(" relay_total=")
                append(it.coerceIn(0, NUMERIC_COUNT_LIMIT))
            }
            count?.let {
                append(" count=")
                append(it.coerceIn(0, NUMERIC_COUNT_LIMIT))
            }
            sendStage?.let {
                append(" send_stage=")
                append(it.wireName)
            }
            connectivity?.let {
                append(" connectivity=")
                append(it.wireName)
            }
            attachmentState?.let {
                append(" attachment_state=")
                append(it.wireName)
            }
            perceivedLoading?.let {
                append(" loading=")
                append(it.wireName)
            }
        }

    /** Closes an active session once its monotonic deadline has elapsed. */
    private fun expireIfNeeded(now: Long) {
        if (activeUntilMs != 0L && now >= activeUntilMs) finishSession()
    }

    /** Finalizes session counters without retaining operation data for a later session. */
    private fun finishSession() {
        if (activeUntilMs == 0L) return
        val trace = lastTrace
        if (droppedCount > 0 && !droppedSummaryEmitted) {
            if (trace != null && emittedCount < SESSION_EVENT_LIMIT) {
                output.emit(
                    formatLine(
                        trace = trace,
                        phase = PerformancePhase.EVENTS_DROPPED,
                        elapsedMs = (nowMs() - sessionStartedAtMs).coerceAtLeast(0L),
                        durationMs = 0L,
                        result = PerformanceResult.DROPPED,
                        layer = PerformanceLayer.ANDROID,
                        attempt = null,
                        connectedRelays = null,
                        totalRelays = null,
                        count = droppedCount,
                        sendStage = null,
                        connectivity = null,
                        attachmentState = null,
                    ),
                )
                emittedCount += 1
                droppedSummaryEmitted = true
            }
        }
        activeUntilMs = 0L
        sessionStartedAtMs = 0L
    }

    /** Reports whether collection is both build-enabled and inside the current session deadline. */
    private fun isActiveAt(now: Long): Boolean = available && activeUntilMs != 0L && now < activeUntilMs

    /** Builds a snapshot containing bounded counters and monotonic time remaining. */
    private fun statusAt(now: Long): PerformanceDiagnosticStatus =
        PerformanceDiagnosticStatus(
            available = available,
            active = isActiveAt(now),
            remainingMillis = if (isActiveAt(now)) (activeUntilMs - now).coerceAtLeast(0L) else 0L,
            emittedCount = emittedCount,
            droppedCount = droppedCount,
        )

    /** Advances a process-local identifier while preserving zero as the invalid sentinel. */
    private fun nextCounter(value: Long): Long = if (value == Long.MAX_VALUE) 1L else value + 1L

    internal companion object {
        const val SESSION_DURATION_MS = 30L * 60L * 1_000L
        const val SESSION_EVENT_LIMIT = 4_096
        const val DATA_EVENT_LIMIT = SESSION_EVENT_LIMIT - 1
        const val ATTEMPT_LIMIT = 100
        const val NUMERIC_COUNT_LIMIT = 1_000_000
        const val REVISION_LENGTH_LIMIT = 40
        const val UNKNOWN_REVISION = "unknown"
    }
}

/** Process-local session control with a private bounded file sink beside logcat. */
internal object PerformanceDiagnostics {
    internal val lazyFileStore = LazyPerformanceDiagnosticFileStore()
    private val fileStore: PerformanceDiagnosticFileStore?
        @Suppress("MissingUseCall") // Owned by lazyFileStore and closed in resetForTest().
        get() = lazyFileStore.getOrCreate()
    internal val emitter =
        PerformanceDiagnosticEmitter(
            available = BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS,
            appRevisionProvider = { AppRevision.SHORT_SHA },
            mdkRevision = BuildConfig.MDK_SHORT_SHA,
            nowMs = SystemClock::elapsedRealtime,
            sink = { line ->
                Log.i(LOG_TAG, line)
                fileStore?.append(line)
            },
            onSessionStart = { fileStore?.reset() },
        )

    init {
        // Building a benchmark-selector variant is the explicit local opt-in
        // used by the state-preserving performance runner. Ordinary debug,
        // preview, and staging builds remain inactive until the UI toggle.
        if (BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) emitter.start()
    }

    /** Retains the storage context lazily during startup; filesDir resolves off-main on first use (#5663). */
    fun bind(context: Context) {
        synchronized(emitter) {
            if (!lazyFileStore.bind(context)) return
            if (emitter.status().active) {
                val store = fileStore ?: return
                store.reset()
                emitter.output.snapshot().forEach(store::append)
            }
        }
    }

    /** Enables one time-bounded, process-local diagnostic session when supported by the build. */
    fun start(): PerformanceDiagnosticStatus = emitter.start()

    /** Stops local collection and prevents new events until the next explicit start. */
    fun stop(): PerformanceDiagnosticStatus = emitter.stop()

    /** Returns availability, activity, remaining duration, and bounded event counters. */
    fun status(): PerformanceDiagnosticStatus = emitter.status()

    /** Supplies bounded sanitized evidence to the explicit in-app support copy action. */
    fun exportLines(): List<String> = emitter.output.snapshot()

    /** Returns a flushed file snapshot, including an active session, for the manual ZIP export. */
    fun storedLogForExport(): ByteArray? = fileStore?.readForExport()

    /**
     * Removes the stored performance session; when [wipeFilesDir] is set, stops any active session first so later
     * events cannot recreate `filesDir/diagnostics` and falls back to direct symlink-safe removal (#5398).
     */
    @Suppress("MissingUseCall") // Owned by lazyFileStore and closed in resetForTest().
    fun clearStoredLog(wipeFilesDir: File? = null): Boolean =
        synchronized(emitter) {
            if (wipeFilesDir != null) emitter.stop()
            val store = if (wipeFilesDir != null) lazyFileStore.existingOrNull() else fileStore
            val storeResult =
                runCatching {
                    if (wipeFilesDir != null) {
                        store?.wipeDirectory() ?: false
                    } else {
                        store?.delete() ?: false
                    }
                }
            emitter.output.clear()
            val dirResult =
                runCatching {
                    val dir = wipeFilesDir?.let { File(it, PERFORMANCE_DIAGNOSTICS_DIRECTORY) }
                    if (dir == null) {
                        false
                    } else if (store == null || storeResult.isFailure || dir.exists()) {
                        deleteDirectorySafely(dir)
                    } else {
                        false
                    }
                }
            val failure = storeResult.exceptionOrNull() ?: dirResult.exceptionOrNull()
            if (failure != null) {
                dirResult.exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
                throw failure
            }
            storeResult.getOrThrow() || dirResult.getOrThrow()
        }

    /** Indicates whether a local diagnostic session currently accepts events. */
    fun isActive(): Boolean = status().active

    /** Volatile-only session check for per-event input and frame hooks. */
    fun isSessionOpen(): Boolean = emitter.sessionOpen

    /** Starts a trace only while the local, time-bounded diagnostics session is active. */
    fun begin(
        operation: PerformanceOperation,
        trigger: PerformanceTrigger? = null,
        interaction: PerformanceInteraction? = null,
    ): PerformanceTrace? = emitter.begin(operation, trigger, interaction)

    /** Emits a typed, bounded phase for a trace created in the current diagnostic session. */
    fun record(
        trace: PerformanceTrace?,
        phase: PerformancePhase,
        elapsedMs: Long,
        durationMs: Long = 0L,
        result: PerformanceResult = PerformanceResult.SUCCESS,
        layer: PerformanceLayer = PerformanceLayer.ANDROID,
        attempt: Int? = null,
        connectedRelays: Int? = null,
        totalRelays: Int? = null,
        count: Int? = null,
        sendStage: PerformanceSendStage? = null,
        connectivity: PerformanceConnectivity? = null,
        attachmentState: PerformanceAttachmentState? = null,
        perceivedLoading: PerformancePerceivedLoading? = null,
    ) {
        emitter.record(
            trace,
            phase,
            elapsedMs,
            durationMs,
            result,
            layer,
            attempt,
            connectedRelays,
            totalRelays,
            count,
            sendStage,
            connectivity,
            attachmentState,
            perceivedLoading,
        )
    }

    private const val LOG_TAG = "WNPerf"
}

/** Clears bound storage state so unit tests can verify lazy binding without cross-test pollution. */
@VisibleForTesting
internal fun resetPerformanceDiagnosticsForTest() {
    synchronized(PerformanceDiagnostics.emitter) {
        PerformanceDiagnostics.emitter.stop()
        PerformanceDiagnostics.emitter.output.clear()
        PerformanceDiagnostics.lazyFileStore.resetForTest()
    }
}
