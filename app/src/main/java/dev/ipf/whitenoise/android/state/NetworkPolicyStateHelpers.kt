package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkPolicyFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.whitenoise.android.core.parseNumericProxyEndpoint

/** Canonicalizes a numeric proxy endpoint so equivalent spellings like `127.0.0.1:01080` match `127.0.0.1:1080`. */
private fun canonicalNumericEndpoint(endpoint: String?): String? =
    parseNumericProxyEndpoint(endpoint)?.let { (host, port) ->
        if (':' in host) "[$host]:$port" else "$host:$port"
    }

/** Returns true when two endpoint strings denote the same numeric proxy address and port. */
private fun sameProxyEndpoint(
    first: String?,
    second: String?,
): Boolean {
    val a = first?.trim().orEmpty()
    val b = second?.trim().orEmpty()
    if (a.isEmpty() || b.isEmpty()) return a == b
    val canonA = canonicalNumericEndpoint(a)
    val canonB = canonicalNumericEndpoint(b)
    return if (canonA != null && canonB != null) canonA == canonB else a == b
}

/** Returns true when [status] matches the unauthenticated Tor (Orbot) preset on 127.0.0.1:9050. */
internal fun isOrbotPresetStatus(status: NetworkStatusFfi): Boolean =
    status.mode == NetworkModeFfi.REQUIRED &&
        status.torEgress &&
        !status.authenticated &&
        status.proxyEndpoint == ORBOT_DEFAULT_ENDPOINT

/** Returns true when custom SOCKS5 inputs differ from [baseline] or supply new credentials. */
internal fun hasCustomSocks5Changes(
    baseline: NetworkStatusFfi,
    trimmedEndpoint: String,
    customTorEgress: Boolean,
    hasNewCredentials: Boolean,
): Boolean {
    val endpointOrModeChanged =
        baseline.mode != NetworkModeFfi.REQUIRED || !sameProxyEndpoint(baseline.proxyEndpoint, trimmedEndpoint)
    return endpointOrModeChanged || baseline.torEgress != customTorEgress || hasNewCredentials
}

/** Returns true when current form inputs differ from the last saved or installed policy. */
internal fun NetworkProxyUiState.hasUnsavedChanges(
    customEndpoint: String,
    username: String,
    password: String,
): Boolean {
    val baseline = effectiveNetworkStatus(savedStatus ?: liveStatus)
    val hasNewCredentials = username.isNotEmpty() || password.isNotEmpty()
    val removingCredentials = savedAuthenticated && removeSavedCredentials
    return when (selectedOption) {
        NetworkProxyOption.Direct -> baseline.mode != NetworkModeFfi.OFF
        NetworkProxyOption.TorOrbot -> !isOrbotPresetStatus(baseline)
        NetworkProxyOption.CustomSocks5 ->
            hasCustomSocks5Changes(
                baseline = baseline,
                trimmedEndpoint = customEndpoint.trim(),
                customTorEgress = customTorEgress,
                hasNewCredentials = hasNewCredentials || removingCredentials,
            )
    }
}

/** True when editing or probing the same saved authenticated custom endpoint with blank credentials. */
internal fun NetworkProxyUiState.needsSavedCredentialReentry(
    customEndpoint: String,
    username: String,
    password: String,
): Boolean {
    val savedEndpoint = savedStatus?.proxyEndpoint
    return selectedOption == NetworkProxyOption.CustomSocks5 &&
        savedAuthenticated &&
        !removeSavedCredentials &&
        !savedEndpoint.isNullOrBlank() &&
        sameProxyEndpoint(customEndpoint, savedEndpoint) &&
        username.isEmpty() &&
        password.isEmpty()
}

/** Projects a written [NetworkPolicyFfi] into its non-secret [NetworkStatusFfi] representation. */
internal fun NetworkPolicyFfi.toStatus(): NetworkStatusFfi =
    when (mode) {
        NetworkModeFfi.OFF -> NetworkStatusFfi(NetworkModeFfi.OFF, null, authenticated = false, torEgress = false)
        NetworkModeFfi.REQUIRED ->
            NetworkStatusFfi(
                mode = NetworkModeFfi.REQUIRED,
                proxyEndpoint = proxyEndpoint,
                authenticated = username.isNotEmpty() && password.isNotEmpty(),
                torEgress = torEgress,
            )
    }
