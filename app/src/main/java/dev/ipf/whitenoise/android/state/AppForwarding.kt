package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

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
    val isVisible: Boolean get() = state.value != null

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
     * A private key in any message refuses the whole selection before a session exists, and reports it through
     * [onSecretRefused] so the picker can say why.
     */
    fun start(
        targetGroupIds: List<String>,
        messages: List<ForwardMessagePayload>,
        sourceAccountRef: String?,
        destinationAccountRef: String?,
        targetTitles: Map<String, String> = emptyMap(),
        onSecretRefused: () -> Unit = {},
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
        if (messages.any { it.containsOutgoingSecret() }) {
            onSecretRefused()
            return false
        }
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

/** Checks the text carried by a forward before it can materialize attachments or contact any destination. */
private fun ForwardMessagePayload.containsOutgoingSecret(): Boolean {
    val outgoingText =
        when (this) {
            is ForwardMessagePayload.Text -> text
            is ForwardMessagePayload.Media -> caption ?: return false
        }
    return OutgoingSecretDetector.detect(outgoingText) != null
}

/** Builds the app-wide forwarding owner wired to this state's mutation scope and transports. */
internal fun WhiteNoiseAppState.createAppForwarding(scope: CoroutineScope): AppForwarding =
    AppForwarding(
        scope = scope,
        isOwnerSignedIn = { isForwardOwnerSignedIn(it) },
        buildTransport = { source, destination, diagnostics -> forwardTransport(source, destination, diagnostics) },
    )
