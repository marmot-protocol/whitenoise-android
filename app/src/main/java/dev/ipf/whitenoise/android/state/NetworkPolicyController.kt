package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkPolicySaveFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException

/** Coordinates loading, validating, testing, saving, and restarting MDK's network policy. */
internal class NetworkPolicyController(
    private val gateway: NetworkPolicyGateway,
    initialState: NetworkProxyUiState = NetworkProxyUiState(),
) {
    var uiState by mutableStateOf(initialState)
        private set

    /** Returns the initial endpoint text that should seed the custom SOCKS5 input field. */
    var initialCustomEndpoint by mutableStateOf(
        (initialState.savedStatus ?: initialState.liveStatus)
            ?.proxyEndpoint
            ?.takeIf { initialState.selectedOption == NetworkProxyOption.CustomSocks5 && it.isNotBlank() }
            ?: DEFAULT_CUSTOM_SOCKS5_ENDPOINT,
    )
        private set

    /** Loads installed status, saved status, and Orbot availability off the main thread. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun load() {
        if (uiState.loading) return
        uiState = uiState.copy(loading = true, loadErrorRes = null)
        var live: NetworkStatusFfi? = uiState.liveStatus
        val orbotInstalled = readOrbotInstalledSafely(gateway, uiState.orbotInstalled)
        try {
            live = gateway.installedStatus()
            val saved = gateway.loadSavedPolicy()
            val displayStatus = saved ?: live
            val option = displayStatus.toProxyOption()
            initialCustomEndpoint = resolveInitialCustomEndpoint(option, displayStatus)
            uiState =
                uiState.copy(
                    loaded = true,
                    loading = false,
                    liveStatus = live,
                    savedStatus = saved,
                    selectedOption = option,
                    customTorEgress = option == NetworkProxyOption.CustomSocks5 && displayStatus?.torEgress == true,
                    savedAuthenticated = displayStatus?.authenticated == true,
                    removeSavedCredentials = false,
                    orbotInstalled = orbotInstalled,
                    restartRequired = isNetworkRestartRequired(live, saved, gateway.isRestartPending()),
                    loadErrorRes = null,
                )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            val fallbackOption = live.toProxyOption()
            initialCustomEndpoint = resolveInitialCustomEndpoint(fallbackOption, live)
            uiState =
                buildLoadFailureUiState(
                    current = uiState,
                    live = live,
                    fallbackOption = fallbackOption,
                    orbotInstalled = orbotInstalled,
                    restartPending = gateway.isRestartPending(),
                )
        }
    }

    /** Refreshes whether Orbot is installed (for example after returning from browser/install). */
    @Suppress("TooGenericExceptionCaught")
    suspend fun refreshOrbotStatus() {
        val installed =
            try {
                gateway.isOrbotInstalled()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
        uiState = uiState.copy(orbotInstalled = installed)
    }

    /** Updates the selected routing preset and clears stale probe/error notices. */
    fun selectOption(option: NetworkProxyOption) {
        if (uiState.selectedOption == option) return
        uiState =
            uiState.copy(
                selectedOption = option,
                removeSavedCredentials = false,
                checkOutcome = null,
                saveErrorRes = null,
                savedConfirmation = false,
            )
    }

    /** Updates the Tor remote DNS toggle for Custom SOCKS5 mode. */
    fun setCustomTorEgress(enabled: Boolean) {
        uiState =
            uiState.copy(
                customTorEgress = enabled,
                checkOutcome = null,
                saveErrorRes = null,
                savedConfirmation = false,
            )
    }

    /** Toggles explicit removal of saved SOCKS5 credentials on the current endpoint. */
    fun setRemoveSavedCredentials(remove: Boolean) {
        uiState =
            uiState.copy(
                removeSavedCredentials = remove,
                checkOutcome = null,
                saveErrorRes = null,
                savedConfirmation = false,
            )
    }

    /** Clears transient validation or probe feedback when text inputs change. */
    fun clearTransientFeedback() {
        if (uiState.saveErrorRes != null || uiState.checkOutcome != null || uiState.savedConfirmation) {
            uiState = uiState.copy(saveErrorRes = null, checkOutcome = null, savedConfirmation = false)
        }
    }

    /** Probes the currently configured proxy candidate without changing the saved policy. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun testConnection(
        customEndpoint: String,
        username: String,
        password: String,
    ) {
        if (uiState.busy) return
        if (uiState.needsSavedCredentialReentry(customEndpoint, username, password)) {
            uiState = uiState.copy(saveErrorRes = R.string.network_proxy_error_reenter_credentials, checkOutcome = null)
            return
        }
        when (
            val validated =
                validateCandidatePolicy(
                    option = uiState.selectedOption,
                    customEndpoint = customEndpoint,
                    username = username,
                    password = password,
                    customTorEgress = uiState.customTorEgress,
                )
        ) {
            is CandidatePolicyValidation.Invalid -> {
                uiState = uiState.copy(saveErrorRes = validated.errorRes, checkOutcome = null)
            }
            is CandidatePolicyValidation.Valid -> {
                uiState = uiState.copy(checking = true, saveErrorRes = null, checkOutcome = null)
                val outcome =
                    try {
                        gateway.checkPolicy(validated.policy)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                        NetworkCheckOutcomeFfi.INVALID_RESPONSE
                    }
                uiState = uiState.copy(checking = false, checkOutcome = outcome)
            }
        }
    }

    /** Saves the currently selected policy; returns true when persisted successfully. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun save(
        customEndpoint: String,
        username: String,
        password: String,
    ): Boolean {
        if (uiState.busy) return false
        if (uiState.needsSavedCredentialReentry(customEndpoint, username, password)) {
            uiState =
                uiState.copy(
                    saveErrorRes = R.string.network_proxy_error_reenter_credentials,
                    savedConfirmation = false,
                )
            return false
        }
        return when (
            val validated =
                validateCandidatePolicy(
                    option = uiState.selectedOption,
                    customEndpoint = customEndpoint,
                    username = username,
                    password = password,
                    customTorEgress = uiState.customTorEgress,
                )
        ) {
            is CandidatePolicyValidation.Invalid -> {
                uiState = uiState.copy(saveErrorRes = validated.errorRes, savedConfirmation = false)
                false
            }
            is CandidatePolicyValidation.Valid -> persistValidPolicy(validated.policy)
        }
    }

    /** Persists a validated [policy] via the gateway and updates restart/confirmation state. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun persistValidPolicy(policy: NetworkPolicyFfi): Boolean {
        uiState = uiState.copy(saving = true, saveErrorRes = null, savedConfirmation = false)
        val result =
            try {
                gateway.savePolicy(policy)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                uiState =
                    uiState.copy(
                        saving = false,
                        saveErrorRes = mapSaveErrorRes(error),
                        savedConfirmation = false,
                    )
                return false
            }
        val optimisticSaved = policy.toStatus()
        val (saved, live) =
            try {
                (gateway.loadSavedPolicy() ?: optimisticSaved) to gateway.installedStatus()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                optimisticSaved to uiState.liveStatus
            }
        val needsRestart =
            result == NetworkPolicySaveFfi.SAVED_FOR_RESTART ||
                isNetworkRestartRequired(live, saved, gateway.isRestartPending())
        initialCustomEndpoint = resolveInitialCustomEndpoint(uiState.selectedOption, saved)
        uiState =
            uiState.copy(
                saving = false,
                liveStatus = live,
                savedStatus = saved,
                customTorEgress = uiState.selectedOption == NetworkProxyOption.CustomSocks5 && saved.torEgress,
                savedAuthenticated = saved.authenticated,
                removeSavedCredentials = false,
                restartRequired = needsRestart,
                loadErrorRes = null,
                saveErrorRes = null,
                savedConfirmation = !needsRestart,
            )
        return true
    }

    /** Launches Orbot if installed, otherwise opens the official Orbot website, surfacing launch failure inline. */
    fun openOrInstallOrbot(): Boolean {
        val opened = if (uiState.orbotInstalled) gateway.openOrbot() else gateway.openOrbotDownload()
        if (!opened) {
            uiState = uiState.copy(saveErrorRes = R.string.network_proxy_error_open_orbot, savedConfirmation = false)
        }
        return opened
    }

    /** Triggers a clean process restart so the newly saved policy becomes active immediately. */
    suspend fun restartApp() {
        if (uiState.busy) return
        uiState = uiState.copy(restarting = true)
        if (!gateway.restartProcess()) {
            uiState = uiState.copy(restarting = false, saveErrorRes = R.string.network_proxy_restart_detail)
        }
    }
}

/** Preserves known live policy and Orbot availability when reading the saved policy fails. */
private fun buildLoadFailureUiState(
    current: NetworkProxyUiState,
    live: NetworkStatusFfi?,
    fallbackOption: NetworkProxyOption,
    orbotInstalled: Boolean,
    restartPending: Boolean,
): NetworkProxyUiState =
    current.copy(
        loaded = true,
        loading = false,
        liveStatus = live,
        selectedOption = fallbackOption,
        customTorEgress = fallbackOption == NetworkProxyOption.CustomSocks5 && live?.torEgress == true,
        savedAuthenticated = live?.authenticated == true,
        removeSavedCredentials = false,
        orbotInstalled = orbotInstalled,
        restartRequired = restartPending,
        loadErrorRes = R.string.network_proxy_load_error,
    )

/** Reads Orbot installation state without letting package-query failures abort policy loading. */
@Suppress("TooGenericExceptionCaught")
private suspend fun readOrbotInstalledSafely(
    gateway: NetworkPolicyGateway,
    fallback: Boolean,
): Boolean =
    try {
        gateway.isOrbotInstalled()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Throwable) {
        fallback
    }

/** Picks the endpoint seed for [option] from [status], falling back to the default custom endpoint. */
private fun resolveInitialCustomEndpoint(
    option: NetworkProxyOption,
    status: NetworkStatusFfi?,
): String =
    if (option == NetworkProxyOption.CustomSocks5 && !status?.proxyEndpoint.isNullOrBlank()) {
        status.proxyEndpoint.orEmpty()
    } else {
        DEFAULT_CUSTOM_SOCKS5_ENDPOINT
    }
