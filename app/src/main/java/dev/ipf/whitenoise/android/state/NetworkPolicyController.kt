package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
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
        try {
            val live = gateway.installedStatus()
            val saved = gateway.loadSavedPolicy()
            val orbotInstalled = gateway.isOrbotInstalled()
            val displayStatus = saved ?: live
            val option = displayStatus.toProxyOption()
            val customEndpoint =
                if (option == NetworkProxyOption.CustomSocks5 && !displayStatus?.proxyEndpoint.isNullOrBlank()) {
                    displayStatus.proxyEndpoint.orEmpty()
                } else {
                    DEFAULT_CUSTOM_SOCKS5_ENDPOINT
                }
            initialCustomEndpoint = customEndpoint
            uiState =
                uiState.copy(
                    loaded = true,
                    loading = false,
                    liveStatus = live,
                    savedStatus = saved,
                    selectedOption = option,
                    customTorEgress = option == NetworkProxyOption.CustomSocks5 && displayStatus?.torEgress == true,
                    savedAuthenticated = displayStatus?.authenticated == true,
                    orbotInstalled = orbotInstalled,
                    restartRequired = isNetworkRestartRequired(live, saved, gateway.isRestartPending()),
                    loadErrorRes = null,
                )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            uiState =
                uiState.copy(
                    loaded = true,
                    loading = false,
                    loadErrorRes = R.string.network_proxy_load_error,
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

    /** Clears transient validation or probe feedback when text inputs change. */
    fun clearTransientFeedback() {
        if (uiState.saveErrorRes != null || uiState.checkOutcome != null || uiState.savedConfirmation) {
            uiState = uiState.copy(saveErrorRes = null, checkOutcome = null, savedConfirmation = false)
        }
    }

    /** Returns true when current form inputs differ from the last saved/installed policy. */
    fun hasUnsavedChanges(
        customEndpoint: String,
        username: String,
        password: String,
    ): Boolean {
        val baseline = effectiveNetworkStatus(uiState.savedStatus ?: uiState.liveStatus)
        val hasNewCredentials = username.isNotEmpty() || password.isNotEmpty()
        return when (uiState.selectedOption) {
            NetworkProxyOption.Direct -> baseline.mode != NetworkModeFfi.OFF
            NetworkProxyOption.TorOrbot -> !isOrbotPresetStatus(baseline)
            NetworkProxyOption.CustomSocks5 ->
                hasCustomSocks5Changes(baseline, customEndpoint.trim(), uiState.customTorEgress, hasNewCredentials)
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
        val needsCredentialReentry =
            uiState.selectedOption == NetworkProxyOption.CustomSocks5 &&
                uiState.savedAuthenticated &&
                username.isEmpty() &&
                password.isEmpty()
        if (needsCredentialReentry) {
            uiState = uiState.copy(saveErrorRes = R.string.network_proxy_error_credentials_pair, checkOutcome = null)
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
        return try {
            val result = gateway.savePolicy(policy)
            val saved = gateway.loadSavedPolicy() ?: policy.toStatus()
            val live = gateway.installedStatus()
            val needsRestart =
                result == NetworkPolicySaveFfi.SAVED_FOR_RESTART ||
                    isNetworkRestartRequired(live, saved, gateway.isRestartPending())
            uiState =
                uiState.copy(
                    saving = false,
                    liveStatus = live,
                    savedStatus = saved,
                    savedAuthenticated = saved.authenticated,
                    restartRequired = needsRestart,
                    saveErrorRes = null,
                    savedConfirmation = !needsRestart,
                )
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            uiState =
                uiState.copy(
                    saving = false,
                    saveErrorRes = mapSaveErrorRes(error),
                    savedConfirmation = false,
                )
            false
        }
    }

    /** Launches Orbot if installed, otherwise opens the official Orbot website. */
    fun openOrInstallOrbot(): Boolean = if (uiState.orbotInstalled) gateway.openOrbot() else gateway.openOrbotDownload()

    /** Triggers a clean process restart so the newly saved policy becomes active immediately. */
    suspend fun restartApp() {
        if (uiState.restarting) return
        uiState = uiState.copy(restarting = true)
        gateway.restartProcess()
    }
}

/** Returns true when [status] matches the unauthenticated Tor (Orbot) preset on 127.0.0.1:9050. */
private fun isOrbotPresetStatus(status: NetworkStatusFfi): Boolean =
    status.mode == NetworkModeFfi.REQUIRED &&
        status.torEgress &&
        !status.authenticated &&
        status.proxyEndpoint == ORBOT_DEFAULT_ENDPOINT

/** Returns true when custom SOCKS5 inputs differ from [baseline] or supply new credentials. */
private fun hasCustomSocks5Changes(
    baseline: NetworkStatusFfi,
    trimmedEndpoint: String,
    customTorEgress: Boolean,
    hasNewCredentials: Boolean,
): Boolean {
    val endpointOrModeChanged =
        baseline.mode != NetworkModeFfi.REQUIRED || baseline.proxyEndpoint != trimmedEndpoint
    return endpointOrModeChanged || baseline.torEgress != customTorEgress || hasNewCredentials
}

/** Projects a written [NetworkPolicyFfi] into its non-secret [NetworkStatusFfi] representation. */
private fun NetworkPolicyFfi.toStatus(): NetworkStatusFfi =
    when (mode) {
        NetworkModeFfi.OFF ->
            NetworkStatusFfi(
                mode = NetworkModeFfi.OFF,
                proxyEndpoint = null,
                authenticated = false,
                torEgress = false,
            )
        NetworkModeFfi.REQUIRED ->
            NetworkStatusFfi(
                mode = NetworkModeFfi.REQUIRED,
                proxyEndpoint = proxyEndpoint,
                authenticated = username.isNotEmpty() && password.isNotEmpty(),
                torEgress = torEgress,
            )
    }

/** Maps a native policy save exception to a localized user-facing error message resource. */
@StringRes
private fun mapSaveErrorRes(error: Throwable): Int =
    when (error) {
        is MarmotKitException.InvalidNetworkPolicy -> R.string.network_proxy_error_invalid_policy
        is MarmotKitException.NetworkPolicyUnavailable -> R.string.network_proxy_error_save_unavailable
        else -> R.string.network_proxy_error_save_failed
    }
