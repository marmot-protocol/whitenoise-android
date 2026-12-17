package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.RemoteSignerAccountStatus
import dev.ipf.whitenoise.android.state.RemoteSignerHealth
import dev.ipf.whitenoise.android.state.RemoteSignerResume
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountRefFor
import dev.ipf.whitenoise.android.state.completeRemoteSignerApproval
import dev.ipf.whitenoise.android.state.isRememberedRemoteSignerAccount
import dev.ipf.whitenoise.android.state.resumeRemoteSigner
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.watchRemoteSigners
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerApprovalPrompt
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.remoteSignerApprovalHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** How often setup re-reads MDK's local NIP-46 status while an onboarding signing call is in flight. */
private const val SETUP_APPROVAL_POLL_MS = 500L

/** Process-owned remote-signer approval bridge bound to one setup account and runtime. */
internal class SetupSignerApprovalPort(
    private val app: WhiteNoiseAppState,
    private val runtime: MarmotInterface,
    private val account: String,
    private val isCurrent: () -> Boolean,
) {
    /** Account-scoped signer statuses collected with lifecycle awareness so polling sleeps when stopped. */
    val statuses: StateFlow<Map<String, RemoteSignerAccountStatus>>
        get() = app.remoteSigners.statuses

    /**
     * Ensures MDK's restored NIP-46 session is attached for this setup account (using MDK's non-blocking
     * `nip46Resume` even while a foreground onboarding repair is in flight) and refreshes its local status.
     */
    suspend fun ensureSessionAndRefresh(): Boolean {
        val active = resolveActiveSession()
        if (active) {
            withContext(Dispatchers.Default) { runCatchingCancellable { app.remoteSigners.refresh() } }
        }
        return active
    }

    /** Returns whether this setup mount still owns a live NIP-46 session, resuming MDK's session on demand. */
    private suspend fun resolveActiveSession(): Boolean {
        val owned = isCurrent() && app.marmotOrNull() === runtime
        val hasSession =
            if (!owned) {
                false
            } else if (app.remoteSigners.session(runtime, account) != null) {
                true
            } else {
                val knownRemote =
                    app.remoteSigners.status(account) != null ||
                        withContext(Dispatchers.IO) { app.isRememberedRemoteSignerAccount(account) }
                if (knownRemote) {
                    val ref = app.accountRefFor(account)
                    val outcome = app.resumeRemoteSigner(runtime, ref, account, showResumeFailure = false)
                    if (outcome == RemoteSignerResume.Restored && app.marmotOrNull() === runtime) {
                        app.watchRemoteSigners()
                    }
                    app.remoteSigners.session(runtime, account) != null
                } else {
                    false
                }
            }
        return hasSession && isCurrent() && app.marmotOrNull() === runtime
    }

    /** Acknowledges browser authorization for [requestId] on [account] off the main thread. */
    fun acknowledgeApproval(requestId: String) {
        if (!isCurrent() || app.marmotOrNull() !== runtime) return
        app.launchMutation {
            if (!isCurrent() || app.marmotOrNull() !== runtime) return@launchMutation
            withContext(Dispatchers.IO) { app.completeRemoteSignerApproval(account, requestId) }
        }
    }
}

/**
 * Observes the setup account's remote-signer status while STARTED, resumes MDK's session on demand (including after a
 * first-run cold restart when relay approval triggers an `auth_url`), and returns the active browser approval prompt.
 */
@Suppress("FunctionNaming")
@Composable
internal fun rememberSetupSignerApproval(
    controller: AccountSetupController,
    busy: Boolean,
): Pair<RemoteSignerApprovalPrompt?, (String) -> Unit> {
    val port = controller.signerApproval ?: return null to {}
    val statuses by port.statuses.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var acknowledgedRequestId by remember(controller) { mutableStateOf<String?>(null) }

    LaunchedEffect(port, busy, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!port.ensureSessionAndRefresh()) return@repeatOnLifecycle
            while (busy && isActive) {
                delay(SETUP_APPROVAL_POLL_MS)
                if (!port.ensureSessionAndRefresh()) break
            }
        }
    }

    val status = statuses[controller.account]
    LaunchedEffect(status?.health, status?.requestId) {
        if (status?.health != RemoteSignerHealth.ApprovalNeeded) acknowledgedRequestId = null
    }

    val prompt =
        status?.takeIf { it.health == RemoteSignerHealth.ApprovalNeeded }?.let { approval ->
            val url = approval.authUrl
            val requestId = approval.requestId
            if (url != null && requestId != null && requestId != acknowledgedRequestId) {
                RemoteSignerApprovalPrompt(url, remoteSignerApprovalHost(url), requestId)
            } else {
                null
            }
        }
    val onFinish: (String) -> Unit = { requestId ->
        acknowledgedRequestId = requestId
        port.acknowledgeApproval(requestId)
    }
    return prompt to onFinish
}
