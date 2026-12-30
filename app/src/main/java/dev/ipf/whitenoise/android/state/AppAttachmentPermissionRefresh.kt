package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.work.NetworkType
import androidx.work.WorkManager
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val NATIVE_ATTACHMENT_PERMISSION_RETRY_LIMIT = 3
private const val NATIVE_ATTACHMENT_PERMISSION_RETRY_DELAY_MILLIS = 500L

/**
 * Owns the host's automatic attachment permission refresh, from a network or settings change to native approval.
 * Download admission reads the same [permissions] state that runtime replacement invalidates.
 */
internal class AppAttachmentPermissionRefresh(
    private val appState: WhiteNoiseAppState,
    private val currentRuntime: () -> AppMarmotRuntime?,
    private val preferenceCommitMutex: Mutex,
    private val onApplied: () -> Unit,
) {
    internal val permissions = NativeAttachmentPermissions()

    /** Whether a network callback asked for a permission refresh that has not started applying yet. */
    private val networkPermissionRefreshRequested = AtomicBoolean(false)

    /** Whether the coalesced network refresh is running, from its start until its apply has finished. */
    private val networkPermissionRefreshRunning = AtomicBoolean(false)

    /** Makes a refresh's invalidate and in-flight mark, and a settle timeout's check before it, one step. */
    private val permissionRefreshLock = Any()

    /** Retire prior revisions at the native runtime publication boundary. */
    internal fun invalidateRuntime(runtime: AppMarmotRuntime?) {
        permissions.invalidate(runtime)
    }

    /** Refreshes after a preference, account or runtime change and widens waiting downloads under the new policy. */
    internal fun refresh(): Job? = refreshPermissions(widenWaiting = true, networkCallback = false)

    private fun refreshPermissions(
        widenWaiting: Boolean,
        networkCallback: Boolean,
    ): Job? {
        val accountRefs = appState.accounts.filterNot { it.signedOut }.map { it.label }
        AutomaticAttachmentNetworkWaits.policyNetworkType = ::liveAutomaticNetworkType
        AutomaticAttachmentNetworkWaits.policyAllows = ::allowsRoute
        if (widenWaiting) widenWaitingAutomaticDownloads(accountRefs)
        val runtime: AppMarmotRuntime?
        val revision: Long
        synchronized(permissionRefreshLock) {
            runtime = currentRuntime()
            revision =
                if (networkCallback && runtime != null) {
                    permissions.beginNetworkRefresh(
                        attachmentPermissionNetworkSnapshot(),
                        accountRefs.toSet(),
                        runtime,
                    ) ?: return null
                } else {
                    permissions.invalidate(runtime).also {
                        if (runtime != null) permissions.beginRefresh(it)
                    }
                }
        }
        return runtime?.let { activeRuntime ->
            val engine = activeRuntime.marmot
            // Marmot binding calls remain on the mutations scope's Main.immediate dispatcher.
            appState.mutationsScope.launch {
                try {
                    applyNativeAttachmentPermissions(revision, activeRuntime, engine, accountRefs, networkCallback)
                } finally {
                    permissions.endRefresh(revision)
                }
            }
        }
    }

    /** Detached platform facts used for both network-only evaluation and its equivalence key. */
    private fun attachmentPermissionNetworkSnapshot(): AttachmentPermissionNetworkSnapshot =
        AttachmentPermissionNetworkSnapshot(
            defaultNetworkHandle = appState.network.activeDefaultNetwork.identitySnapshot(),
            validatedNetworkHandles = appState.network.validatedInternetNetworks.identitySnapshot(),
            hasActiveNetwork = appState.network.hasActiveNetworkSnapshot,
            hasValidatedInternet = appState.hasValidatedInternet(),
            networkTypes = appState.activeNetworkTypes().toSet(),
            systemSaverRestricted = appState.systemSaverRestrictsAutoDownloads,
        )

    /**
     * Coalesces refreshes requested by network callbacks, which can arrive in bursts. One refresh runs at a time and
     * stays running until its apply has finished; callbacks that arrive meanwhile fold into a single follow-up that
     * reads the network when it starts, so the latest state applies without invalidating the generation still
     * applying. Such refreshes never widen waiting work, since a network edge cannot change its target.
     */
    internal fun requestNetworkPermissionRefresh() {
        networkPermissionRefreshRequested.set(true)
        if (!networkPermissionRefreshRunning.compareAndSet(false, true)) return
        appState.mutationsScope.launch {
            try {
                while (networkPermissionRefreshRequested.getAndSet(false)) {
                    refreshPermissions(widenWaiting = false, networkCallback = true)?.join()
                }
            } finally {
                networkPermissionRefreshRunning.set(false)
                // A callback that landed after the last check but before the flag cleared still gets its refresh.
                if (networkPermissionRefreshRequested.get()) requestNetworkPermissionRefresh()
            }
        }
    }

    /**
     * Starts a refresh for a settle timeout unless one under the latest revision is already applying. The check and
     * the refresh's invalidate share [permissionRefreshLock], so album workers that time out together start at
     * most one refresh instead of each superseding the generation another just began.
     */
    internal fun refreshAfterSettleTimeout() {
        synchronized(permissionRefreshLock) {
            if (!permissions.refreshInFlight(currentRuntime())) {
                refreshPermissions(widenWaiting = false, networkCallback = false)
            }
        }
    }

    /** Applies [revision]'s permissions for [accountRefs], retrying failed accounts while it stays current. */
    private suspend fun applyNativeAttachmentPermissions(
        revision: Long,
        runtime: AppMarmotRuntime,
        engine: MarmotInterface,
        accountRefs: List<String>,
        networkCallback: Boolean = false,
    ) {
        var pending = accountRefs.toSet()
        var attempt = 0
        while (pending.isNotEmpty() && permissions.isCurrent(revision, runtime)) {
            val attempted = pending
            pending =
                permissions.update(revision, runtime, engine, pending.toList()) { account ->
                    // The editor commits off-main. Revoke first, then wait for queued
                    // settings saves so this generation never restores an obsolete matrix.
                    preferenceCommitMutex.withLock {
                        val evaluatedNetwork = attachmentPermissionNetworkSnapshot()
                        if (networkCallback) {
                            permissions.noteNetworkEvaluation(revision, runtime, evaluatedNetwork)
                        }
                        evaluatedNetwork.fetchPlan(
                            appState.settings.loadMediaAutoDownloadMatrix(account),
                            appState.isAutomaticDownloadPausedForAccount(account),
                        )
                    }
                }
            if (!permissions.isCurrent(revision, runtime)) return
            val applied = attempted - pending
            if (applied.isNotEmpty()) rearmAllowedRoutes(applied)
            if (pending.isEmpty()) {
                onApplied()
                appState.resumeWaitingReceipts(accountRefs)
                return
            }
            attempt += 1
            if (attempt >= NATIVE_ATTACHMENT_PERMISSION_RETRY_LIMIT) break
            delay(NATIVE_ATTACHMENT_PERMISSION_RETRY_DELAY_MILLIS * attempt)
        }
        if (pending.isNotEmpty() && permissions.isCurrent(revision, runtime)) {
            Log.w("AttachmentPermissions", "permission_update_failed accounts=${pending.size}")
        }
    }

    /**
     * The network [accountRef]'s live policy allows [type] on, for settling a receipt against the current policy.
     * Null for an account that is not loaded and signed in, so an unknown policy never widens a waiting spec.
     */
    private fun liveAutomaticNetworkType(
        accountRef: String,
        type: MediaAutoDownloadType,
    ): NetworkType? {
        if (appState.accounts.none { it.label == accountRef && !it.signedOut }) return null
        return runCatching { appState.automaticAttachmentPolicy(accountRef).networkType(type) }.getOrNull()
    }

    /**
     * Widens waiting automatic downloads of the signed-in [accountRefs] to the network each one's type is allowed
     * on now (#3308), so a policy that starts allowing a wider network, such as metered downloads turned on, reaches
     * work queued under the old one without a new receipt or a reconnect. Only work recorded as narrowed is read;
     * the policy is computed after queued settings saves, and the WorkManager reads run off the main thread.
     */
    private fun widenWaitingAutomaticDownloads(accountRefs: List<String>) {
        if (accountRefs.isEmpty()) return
        val waits = AutomaticAttachmentNetworkWaits.get(appState.appContext)
        appState.mutationsScope.launch {
            val policies =
                preferenceCommitMutex.withLock { accountRefs.associateWith(appState::automaticAttachmentPolicy) }
            withContext(Dispatchers.IO) {
                // One read of the sealed records serves every account of the sweep.
                runCatching {
                    waits.widenAll(WorkManager.getInstance(appState.appContext)) { account, type ->
                        policies[account]?.networkType(type)
                    }
                }.onSuccess { count ->
                    if (count > 0) Log.i(INCOMING_ATTACHMENT_TAG, "attachment_network_widened count=$count")
                }.onFailure { Log.w(INCOMING_ATTACHMENT_TAG, "attachment_network_widening_failed") }
            }
        }
    }

    /** Only an applied, live route may clear the delay of a previously held automatic download. */
    private fun allowsRoute(
        account: String,
        type: MediaAutoDownloadType,
    ): Boolean = appState.automaticAttachmentPolicy(account).hold(type) == null

    /** A Wi-Fi to cellular handoff can change eligibility without changing the coarse WorkManager constraint. */
    private fun rearmAllowedRoutes(accounts: Set<String>) {
        appState.mutationsScope.launch(Dispatchers.IO) {
            runCatchingCancellable {
                AutomaticAttachmentNetworkWaits.get(appState.appContext).rearmRoutes(
                    WorkManager.getInstance(appState.appContext),
                ) { account, type -> account in accounts && allowsRoute(account, type) }
            }.onFailure { Log.w(INCOMING_ATTACHMENT_TAG, "attachment_route_rearm_failed") }
        }
    }
}
