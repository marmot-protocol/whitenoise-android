package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

private const val FORWARD_TERMINAL_STATUS_DURATION_MS = 2_000L

/** Owns the app-wide forwarding session and the context displayed with its progress. */
internal class AppForwarding(
    private val scope: CoroutineScope,
    private val isOwnerSignedIn: (String) -> Boolean,
    private val buildTransport: (String, String, ForwardDiagnostics?) -> ForwardTransport,
) {
    private val forwardTerminalDismiss =
        ForwardTerminalDismissPolicy(
            scope = scope,
            displayDurationMillis = FORWARD_TERMINAL_STATUS_DURATION_MS,
            currentSnapshot = { state.value },
            dismiss = { dismiss() },
        )
    private val operation =
        ForwardOperationOwner(
            scope = scope,
            onTerminal = { snapshot ->
                activeDiagnostics?.terminal(snapshot)
                forwardTerminalDismiss.onTerminal(snapshot)
            },
        )
    val state: StateFlow<ForwardOperationSnapshot?> = operation.state
    val visible = state.map { it != null }.distinctUntilChanged()

    /** Phase timings of the visible forward operation, present only while local diagnostics are active. */
    private var activeDiagnostics: ForwardDiagnostics? = null

    /** Destination owner of the visible forward operation, for account-scoped progress UI. */
    var destinationAccountRef by mutableStateOf<String?>(null)
        private set

    /** Destination chat titles captured at forward acceptance, keyed by lowercase group id. */
    var targetTitles by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** Cancels the visible forward operation while it is still cancellable. */
    fun cancel(): Boolean = operation.cancel()

    /** Retries the visible forward operation's incomplete destinations. */
    fun retry(): Boolean = operation.retry()

    /** Dismisses the terminal forward operation and clears its presentation state. */
    fun dismiss(): Boolean =
        operation.dismiss().also { dismissed ->
            if (dismissed) {
                destinationAccountRef = null
                targetTitles = emptyMap()
            }
        }

    /**
     * Starts one ordered text/media forward operation with explicit account
     * ownership. Source attachments are materialized through their original
     * group only under [sourceAccountRef]; destination upload, commit
     * locking, publish, convergence recovery, and retries run only under
     * [destinationAccountRef]. Switching the globally active account cannot
     * redirect either side: neither boundary ever re-reads the live active
     * account. Each boundary instead revalidates that its own bound account
     * is still a signed-in signing account, so removal or sign-out of either
     * owner stops the operation without falling back to another account.
     */
    fun start(
        targetGroupIds: List<String>,
        messages: List<ForwardMessagePayload>,
        sourceAccountRef: String?,
        destinationAccountRef: String?,
        targetTitles: Map<String, String> = emptyMap(),
    ): Boolean {
        val sourceGroupIds =
            messages
                .map(ForwardMessagePayload::sourceGroupIdHex)
                .filter(String::isNotBlank)
        val targets =
            MessageProjector
                .normalizeForwardTargets(targetGroupIds)
                .filterNot { target -> sourceGroupIds.any { it.equals(target, ignoreCase = true) } }
        val sourceAccount = sourceAccountRef?.takeIf(String::isNotBlank)?.takeIf(isOwnerSignedIn)
        val account = destinationAccountRef?.takeIf(String::isNotBlank)?.takeIf(isOwnerSignedIn)
        val hasMessagesAndTargets = messages.isNotEmpty() && targets.isNotEmpty()
        if (sourceAccount == null || account == null || !hasMessagesAndTargets) return false
        val diagnostics = ForwardDiagnostics.begin()
        val transport = buildTransport(sourceAccount, account, diagnostics)
        val session =
            ForwardSession(
                scope = scope,
                messages = messages,
                targetGroupIds = targets,
                transport = transport,
                onFailure = { _, stage, throwable ->
                    if (BuildConfig.DEBUG) Log.w("DMMessageForward", "forward failed stage=$stage", throwable)
                },
            )
        // The app-scoped owner mirrors live per-target state into the global
        // non-modal activity strip and retains terminal failures for explicit
        // retry/dismiss. Its bounded retries preserve the same safe recovery
        // boundary as the session: uncertain publishes converge, never resend.
        // Main.immediate may deliver terminal completion inside start, so install its trace first.
        // A rejected start still belongs to the previous operation and must retain that trace.
        val previousDiagnostics = activeDiagnostics
        activeDiagnostics = diagnostics
        val started = operation.start(session)
        if (!started) {
            activeDiagnostics = previousDiagnostics
            session.release()
        } else {
            this.destinationAccountRef = account
            this.targetTitles = targetTitles
        }
        return started
    }
}

/** Host-started state and monotonic resume generation so quick stop/start transitions never skip resume sweeps. */
internal data class ConversationHostStartState(
    val started: Boolean = true,
    val startGeneration: Long = 0L,
) {
    /** True when the host stopped or started a newer resume generation since [observedGeneration]. */
    fun interruptsSweepWait(observedGeneration: Long): Boolean = !started || startGeneration != observedGeneration
}

/**
 * The final validated reconnect that owns one offline-recovery cycle (#3723).
 * [generationBaseline] is the newest recovery generation before that reconnect, so earlier
 * flaps cannot supply the cycle's markers. [atMillis] is the monotonic time the test process received
 * its default network's VALIDATED callback, or the end of the poll that saw validation if that came first.
 * Without that callback it falls back to the last poll that found the device offline, which can only
 * overstate latency.
 */
internal data class OfflineReconnectEdge(
    val generationBaseline: Long,
    val atMillis: Long,
)

/**
 * One monotonic observation of how many visible rows show the cycle's controlled message. An [offline]
 * observation was taken while the device was still offline, so it precedes the edge whatever its timestamp.
 */
internal data class ControlledMessageObservation(
    val atMillis: Long,
    val visibleCount: Int,
    val offline: Boolean = false,
)

/** Whether the controlled message became visible, exactly once, within the cycle's ceiling. */
internal sealed interface ControlledMessageOutcome {
    /** The message appeared once, [latencyMillis] after the final reconnect edge. */
    data class Completed(
        val latencyMillis: Long,
    ) : ControlledMessageOutcome

    /** The cycle failed for [reason], which names no message text or identifiers. */
    data class Failed(
        val reason: String,
    ) : ControlledMessageOutcome
}

/**
 * Measures the cycle from [edge] to the first observation of exactly one controlled row.
 * A row seen before the edge, a duplicate, a missing row or a completion later than
 * [ceilingMillis] fails, whatever recovery frame markers were recorded meanwhile.
 */
internal fun controlledMessageOutcome(
    edge: OfflineReconnectEdge,
    observations: List<ControlledMessageObservation>,
    ceilingMillis: Long,
): ControlledMessageOutcome {
    val beforeEdge = { observation: ControlledMessageObservation ->
        observation.offline || observation.atMillis < edge.atMillis
    }
    val completion = observations.firstOrNull { !beforeEdge(it) && it.visibleCount == 1 }
    val latency = completion?.let { it.atMillis - edge.atMillis }
    return when {
        observations.any { beforeEdge(it) && it.visibleCount > 0 } ->
            ControlledMessageOutcome.Failed("Controlled message was visible before the final reconnect")
        observations.any { it.visibleCount > 1 } ->
            ControlledMessageOutcome.Failed("Controlled message was visible more than once")
        latency == null -> ControlledMessageOutcome.Failed("Controlled message never became visible")
        latency > ceilingMillis ->
            ControlledMessageOutcome.Failed("Controlled message took $latency ms, over $ceilingMillis ms")
        else -> ControlledMessageOutcome.Completed(latency)
    }
}

/** Returns the first visible-frame generation started by [edge], ignoring older reconnects. */
internal fun recoveryGenerationAfter(
    samples: List<NotificationNetworkRecoverySample>,
    edge: OfflineReconnectEdge,
): Long? =
    samples
        .firstOrNull {
            it.generation > edge.generationBaseline && it.phase == PerformancePhase.RECOVERY_FIRST_VISIBLE_FRAME
        }?.generation

/** Keeps one process-owned bootstrap attempt alive across UI timeout/retry cycles. */
internal class BootstrapAttemptCoordinator {
    private val lock = Mutex()
    private var attempt: Deferred<Unit>? = null

    suspend fun currentOrStart(start: () -> Deferred<Unit>): Deferred<Unit> =
        lock.withLock {
            attempt?.takeIf { it.isActive } ?: start().also { attempt = it }
        }
}

/**
 * Owns one live Marmot runtime and terminally closes failed instances before replacement.
 *
 * Construction and configuration run back to back in one hop to [nativeContext], and only start and failure cleanup
 * run in the caller's context. Bootstrap starts on the main thread while the first composition is still being produced,
 * so a hop back to the caller between the two native stages would queue configuration behind that composition.
 */
internal class BootstrapRuntimeCoordinator<T : Any>(
    private val nativeContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val lock = Mutex()
    private var runtime: T? = null
    private var started = false
    private var initializationFailure: Throwable? = null

    /**
     * Returns the started runtime, constructing and configuring it in [nativeContext] and then starting it in the
     * caller's context. A failure after construction closes that runtime, and a failed close blocks every later open.
     */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // Closes failed runtime before rethrow.
    suspend fun open(
        construct: suspend () -> T,
        configure: suspend (T) -> Unit,
        start: suspend (T) -> Unit,
        closeAfterFailure: suspend (T) -> Unit,
    ): T =
        lock.withLock {
            initializationFailure?.let { throw it }
            runtime?.takeIf { started }?.let { return@withLock it }
            var opened: T? = runtime
            try {
                withContext(nativeContext) {
                    val constructed = opened ?: construct().also { runtime = it }
                    opened = constructed
                    configure(constructed)
                }
                val configured = checkNotNull(opened)
                start(configured)
                started = true
                configured
            } catch (failure: Throwable) {
                // A construction failure leaves nothing to close.
                opened?.let { failed ->
                    try {
                        withContext(NonCancellable) { closeAfterFailure(failed) }
                        runtime = null
                    } catch (cleanupFailure: Throwable) {
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                        initializationFailure = failure
                    }
                }
                throw failure
            }
        }
}

/**
 * The one owner of "a staged-attachment send is in flight" for a mounted conversation composer.
 *
 * Keyboard Send and dictation Send reach the same attachment send, and each captures the staged shelf when it
 * starts but only removes it once the send is accepted. Two sends that overlap in that window would capture the
 * same shelf and queue every attachment twice, so the claim is taken here, on the main thread, before the shelf
 * is captured, and a competing send is refused without touching the first send's ownership.
 *
 * [isHeld] is Compose snapshot state, so the shelf UI that locks while a send is pending recomposes on release.
 * Claiming and releasing belong on the main thread, where the check-then-claim in [tryClaim] cannot interleave.
 */
@Stable
internal class StagedAttachmentSendClaim {
    private var holder by mutableStateOf<Hold?>(null)

    /** Whether a send currently owns the shelf. Safe to read from any thread, only the main thread may claim. */
    val isHeld: Boolean
        get() = holder != null

    /** Takes the claim and returns its [Hold], or null, changing nothing, when a send already owns it. */
    fun tryClaim(): Hold? {
        if (holder != null) return null
        return Hold().also { holder = it }
    }

    /**
     * Runs one attachment send under the claim, reporting through [onResult] whether it was accepted.
     *
     * A held claim refuses with `onResult(false)` and changes nothing else, so the earlier send keeps its
     * ownership. Otherwise [canStart] gets a say before anything is claimed (returning false refuses the same
     * way, after reporting its own reason), then the claim is taken and [start] captures the shelf and begins
     * the send. [start] must call exactly one of the callbacks it is handed once the send settles, and either
     * one releases the claim before reporting. A [start] that throws before returning releases the claim and
     * rethrows, so a failed dispatch cannot lock the shelf.
     */
    fun send(
        onResult: (accepted: Boolean) -> Unit,
        canStart: () -> Boolean = { true },
        start: (onAccepted: () -> Unit, onRejected: () -> Unit) -> Unit,
    ) {
        if (isHeld || !canStart()) {
            onResult(false)
            return
        }
        val hold = tryClaim()
        if (hold == null) {
            onResult(false)
            return
        }
        var started = false
        try {
            start(
                {
                    hold.release()
                    onResult(true)
                },
                {
                    hold.release()
                    onResult(false)
                },
            )
            started = true
        } finally {
            if (!started) hold.release()
        }
    }

    /** Proof of ownership, so only the send that took the claim can give it up, and only once. */
    inner class Hold internal constructor() {
        /** Gives the claim up if this hold still owns it, so a stale or repeated release cannot free a newer send. */
        fun release() {
            if (holder === this) holder = null
        }
    }
}
