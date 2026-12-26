package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.parseNumericProxyEndpoint

internal const val ORBOT_DEFAULT_ENDPOINT = "127.0.0.1:9050"
internal const val DEFAULT_CUSTOM_SOCKS5_ENDPOINT = "127.0.0.1:1080"
private const val MAX_PROXY_CREDENTIALS_UTF8_BYTES = 234

/** User-selectable routing presets on the Network & proxy settings screen. */
internal enum class NetworkProxyOption {
    Direct,
    TorOrbot,
    CustomSocks5,
}

/** Validation outcome for building a candidate [NetworkPolicyFfi] from form inputs. */
internal sealed interface CandidatePolicyValidation {
    /** Valid policy ready for [NetworkPolicyGateway.savePolicy] or [NetworkPolicyGateway.checkPolicy]. */
    data class Valid(
        val policy: NetworkPolicyFfi,
    ) : CandidatePolicyValidation

    /** Localized inline validation failure without echoing entered credentials. */
    data class Invalid(
        @param:StringRes val errorRes: Int,
    ) : CandidatePolicyValidation
}

/** Snapshot of all non-secret UI state rendered by the Network & proxy screen. */
internal data class NetworkProxyUiState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val liveStatus: NetworkStatusFfi? = null,
    val savedStatus: NetworkStatusFfi? = null,
    val selectedOption: NetworkProxyOption = NetworkProxyOption.Direct,
    val customTorEgress: Boolean = false,
    val savedAuthenticated: Boolean = false,
    val removeSavedCredentials: Boolean = false,
    val orbotInstalled: Boolean = false,
    val saving: Boolean = false,
    val checking: Boolean = false,
    val restarting: Boolean = false,
    val restartRequired: Boolean = false,
    val checkOutcome: NetworkCheckOutcomeFfi? = null,
    @param:StringRes val saveErrorRes: Int? = null,
    @param:StringRes val loadErrorRes: Int? = null,
    val savedConfirmation: Boolean = false,
) {
    /** Busy while any load, save, probe, or restart operation is running. */
    val busy: Boolean
        get() = loading || saving || checking || restarting
}

/** Returns the effective normalized status, treating null as direct mode. */
internal fun effectiveNetworkStatus(status: NetworkStatusFfi?): NetworkStatusFfi =
    status ?: NetworkStatusFfi(
        mode = NetworkModeFfi.OFF,
        proxyEndpoint = null,
        authenticated = false,
        torEgress = false,
    )

/** True when a saved policy differs from the process-installed policy or a pending restart was recorded. */
internal fun isNetworkRestartRequired(
    liveStatus: NetworkStatusFfi?,
    savedStatus: NetworkStatusFfi?,
    restartPending: Boolean = false,
): Boolean {
    if (restartPending) return true
    if (liveStatus == null) return false
    return effectiveNetworkStatus(liveStatus) != effectiveNetworkStatus(savedStatus)
}

/** Maps a [NetworkStatusFfi] into the matching UI preset option. */
internal fun NetworkStatusFfi?.toProxyOption(): NetworkProxyOption {
    val status = effectiveNetworkStatus(this)
    val isOrbotPreset =
        status.mode == NetworkModeFfi.REQUIRED &&
            status.torEgress &&
            !status.authenticated &&
            status.proxyEndpoint == ORBOT_DEFAULT_ENDPOINT
    return when {
        status.mode == NetworkModeFfi.OFF -> NetworkProxyOption.Direct
        isOrbotPreset -> NetworkProxyOption.TorOrbot
        else -> NetworkProxyOption.CustomSocks5
    }
}

/** Concise one-word or two-word summary for the Privacy & security hub and pre-login badge. */
@StringRes
internal fun networkProxySummaryRes(
    liveStatus: NetworkStatusFfi?,
    savedStatus: NetworkStatusFfi?,
    restartPending: Boolean = false,
): Int {
    if (isNetworkRestartRequired(liveStatus, savedStatus, restartPending)) return R.string.network_proxy_summary_restart
    val effective = effectiveNetworkStatus(liveStatus ?: savedStatus)
    return when {
        effective.mode == NetworkModeFfi.OFF -> R.string.network_proxy_summary_off
        effective.torEgress -> R.string.network_proxy_summary_tor
        else -> R.string.network_proxy_summary_socks5
    }
}

/** Validates form inputs into a [NetworkPolicyFfi] matching MDK's strict numeric and credential rules. */
internal fun validateCandidatePolicy(
    option: NetworkProxyOption,
    customEndpoint: String,
    username: String,
    password: String,
    customTorEgress: Boolean,
): CandidatePolicyValidation =
    when (option) {
        NetworkProxyOption.Direct ->
            CandidatePolicyValidation.Valid(
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.OFF,
                    proxyEndpoint = "",
                    username = "",
                    password = "",
                    torEgress = false,
                ),
            )
        NetworkProxyOption.TorOrbot ->
            CandidatePolicyValidation.Valid(
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = ORBOT_DEFAULT_ENDPOINT,
                    username = "",
                    password = "",
                    torEgress = true,
                ),
            )
        NetworkProxyOption.CustomSocks5 ->
            validateCustomSocks5Policy(customEndpoint, username, password, customTorEgress)
    }

/** Validates numeric endpoint and optional credential inputs for a custom SOCKS5 proxy. */
private fun validateCustomSocks5Policy(
    customEndpoint: String,
    username: String,
    password: String,
    customTorEgress: Boolean,
): CandidatePolicyValidation {
    val parsed = parseNumericProxyEndpoint(customEndpoint)
    val credentialError = validateProxyCredentials(username, password)
    return when {
        parsed == null -> CandidatePolicyValidation.Invalid(R.string.network_proxy_error_invalid_endpoint)
        credentialError != null -> CandidatePolicyValidation.Invalid(credentialError)
        else ->
            CandidatePolicyValidation.Valid(
                NetworkPolicyFfi(
                    mode = NetworkModeFfi.REQUIRED,
                    proxyEndpoint = formatNormalizedEndpoint(parsed.first, parsed.second),
                    username = username,
                    password = password,
                    torEgress = customTorEgress,
                ),
            )
    }
}

/** Formats [host] and [port] into the canonical numeric endpoint representation expected by MDK. */
private fun formatNormalizedEndpoint(
    host: String,
    port: Int,
): String = if (':' in host) "[$host]:$port" else "$host:$port"

/** Checks that SOCKS5 credentials are paired, NUL-free, and within MDK's 234-byte limit. */
@StringRes
private fun validateProxyCredentials(
    username: String,
    password: String,
): Int? {
    val bothEmpty = username.isEmpty() && password.isEmpty()
    val bothFilled = username.isNotEmpty() && password.isNotEmpty()
    val hasNul = '\u0000' in username || '\u0000' in password
    val totalBytes = username.toByteArray(Charsets.UTF_8).size + password.toByteArray(Charsets.UTF_8).size
    return when {
        !bothEmpty && !bothFilled -> R.string.network_proxy_error_credentials_pair
        hasNul -> R.string.network_proxy_error_credentials_invalid
        bothFilled && totalBytes > MAX_PROXY_CREDENTIALS_UTF8_BYTES -> R.string.network_proxy_error_credentials_length
        else -> null
    }
}

/** Maps a probe outcome to a concise single-line localized status message. */
@StringRes
internal fun NetworkCheckOutcomeFfi.messageRes(): Int =
    when (this) {
        NetworkCheckOutcomeFfi.OFF -> R.string.network_proxy_check_off
        NetworkCheckOutcomeFfi.INVALID_CANDIDATE -> R.string.network_proxy_check_invalid
        NetworkCheckOutcomeFfi.TOR -> R.string.network_proxy_check_tor
        NetworkCheckOutcomeFfi.NOT_TOR -> R.string.network_proxy_check_not_tor
        NetworkCheckOutcomeFfi.PROXY_UNREACHABLE -> R.string.network_proxy_check_unreachable
        NetworkCheckOutcomeFfi.TIMEOUT -> R.string.network_proxy_check_timeout
        NetworkCheckOutcomeFfi.INVALID_RESPONSE -> R.string.network_proxy_check_invalid_response
    }

/** Maps a native policy save exception to a localized user-facing error message resource. */
@StringRes
internal fun mapSaveErrorRes(error: Throwable): Int =
    when (error) {
        is MarmotKitException.InvalidNetworkPolicy -> R.string.network_proxy_error_invalid_policy
        is MarmotKitException.NetworkPolicyUnavailable -> R.string.network_proxy_error_save_unavailable
        else -> R.string.network_proxy_error_save_failed
    }
