package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RelayHealthFfi
import kotlinx.coroutines.launch

/**
 * Callbacks [AppNetworkConnectivity] needs from the process-wide app state.
 * Permission and recovery callbacks run under the snapshot lock and must enqueue work without blocking.
 */
internal interface AppNetworkConnectivityHost {
    val appInForeground: Boolean

    /** Reads the engine's relay-health snapshot; throws when the engine is unavailable. */
    suspend fun readRelayHealth(): RelayHealthFfi

    /** Schedules any pending push-wake catch-up drain when a usable route returns. */
    fun schedulePendingPushWakeCatchUpDrain()

    /** Triggers a refresh of attachment/network permissions after connectivity changes. */
    fun requestNetworkPermissionRefresh()

    /** A maintenance window can open without changing the current route or its permission. */
    fun onDeviceIdleExit() = requestNetworkPermissionRefresh()

    /**
     * Prompts MDK to wake disconnected relays out of adaptive backoff on foreground route edges
     * without waiting for OS captive-portal validation. Must enqueue work without blocking.
     */
    fun wakeDisconnectedRelaysForForegroundConnectivity() = Unit

    /** Runs first on a usable-internet restored edge, before the recovery generation advances. */
    fun onUsableInternetRestoring()

    /** Runs last on a usable-internet restored edge with the newly advanced recovery [generation]. */
    fun onUsableInternetRestored(generation: Long)
}

/** Builds the [AppNetworkConnectivityHost] bridge for [WhiteNoiseAppState] without bloating `AppState.kt`. */
internal fun WhiteNoiseAppState.createNetworkConnectivityHost(): AppNetworkConnectivityHost =
    object : AppNetworkConnectivityHost {
        override val appInForeground get() = this@createNetworkConnectivityHost.appInForeground

        /** Reads the current MDK relay-health snapshot off the main thread. */
        override suspend fun readRelayHealth() = marmotIo { relayHealth() }

        /** Forwards pending push-wake drain requests to [pushWakeRecovery]. */
        override fun schedulePendingPushWakeCatchUpDrain() = pushWakeRecovery.schedulePendingPushWakeCatchUpDrain()

        /** Forwards network-permission refreshes to [attachmentPermissionRefresh]. */
        override fun requestNetworkPermissionRefresh() {
            attachmentPermissionRefresh.requestNetworkPermissionRefresh()
        }

        /** Retry existing receipts even if the unchanged route deduplicates the permission refresh. */
        override fun onDeviceIdleExit() {
            requestNetworkPermissionRefresh()
            resumeWaitingReceipts(accounts.filterNot { it.signedOut }.map { it.label })
        }

        /** Enqueues a non-blocking MDK connectivity wake for disconnected relays while foregrounded. */
        override fun wakeDisconnectedRelaysForForegroundConnectivity() {
            mutationsScope.launch {
                runCatchingCancellable { marmotIo { notifyConnectivityRestored() } }
                    .onFailure { throwable ->
                        appStateDebug(throwable) {
                            "foreground relay connectivity wake failed: ${throwable.readableMessage()}"
                        }
                    }
            }
        }

        /** Resumes any pending push-wake episode before the recovery generation advances. */
        override fun onUsableInternetRestoring() = pushWakeRecovery.resumePushWakeEpisodeFromLifecycle()

        /** Notifies the notification reconnect coordinator that usable internet settled. */
        @Suppress("MaxLineLength")
        override fun onUsableInternetRestored(generation: Long) = notificationNetworkRecovery.noteNetworkRestored(generation)
    }

/** Wakes disconnected MDK relays promptly on foreground route edges, rate-limited in [AppNetworkConnectivity]. */
internal fun WhiteNoiseAppState.wakeDisconnectedRelaysForForeground() = network.requestForegroundRelayWake()

/** Launches a fresh catch-up guaranteed to start after any pre-connect or pre-outage in-flight drain. */
internal fun WhiteNoiseAppState.launchFreshCatchUpAccounts() = pushWakeRecovery.launchFreshCatchUpAccounts()
