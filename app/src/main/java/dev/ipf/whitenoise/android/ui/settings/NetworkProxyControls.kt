@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import dev.ipf.marmotkit.NetworkCheckOutcomeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.NetworkPolicyGateway
import dev.ipf.whitenoise.android.state.NetworkProxyOption
import dev.ipf.whitenoise.android.state.NetworkProxyUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.messageRes
import dev.ipf.whitenoise.android.state.networkPolicyGateway
import dev.ipf.whitenoise.android.state.networkProxySummaryRes
import dev.ipf.whitenoise.android.ui.common.ExactLinkKeyboard
import dev.ipf.whitenoise.android.ui.common.ExactTextKeyboard
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSecureTextField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads the current Tor/SOCKS5 summary from [gateway], reporting unavailable instead of Off on read failure. */
internal suspend fun loadNetworkProxySummaryRes(gateway: NetworkPolicyGateway): Int =
    runCatching {
        networkProxySummaryRes(
            gateway.installedStatus(),
            gateway.loadSavedPolicy(),
            gateway.isRestartPending(),
        )
    }.getOrDefault(R.string.network_proxy_summary_unavailable)

/** Loads the current Tor/SOCKS5 summary off-main unless [overrideRes] is supplied by a test; null while loading. */
@Composable
internal fun rememberNetworkProxySummaryRes(
    appState: WhiteNoiseAppState,
    overrideRes: Int?,
): Int? {
    val context = LocalContext.current
    val loaded by
        produceState(initialValue = overrideRes, context, appState, overrideRes) {
            value =
                overrideRes
                    ?: withContext(Dispatchers.IO) {
                        loadNetworkProxySummaryRes(networkPolicyGateway(context, appState))
                    }
        }
    return loaded
}

/** Banner shown when a saved policy differs from the active process policy and needs a restart. */
@Composable
internal fun NetworkProxyRestartCallout(
    restarting: Boolean,
    enabled: Boolean = !restarting,
    onRestart: () -> Unit,
) {
    WhiteNoiseCallout(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("network_proxy.restart_callout"),
        title = stringResource(R.string.network_proxy_restart_title),
        text = stringResource(R.string.network_proxy_restart_detail),
        icon = R.drawable.ic_restart_alt,
    ) {
        WhiteNoiseButton(
            onClick = onRestart,
            enabled = enabled,
            loading = restarting,
            loadingLabel = stringResource(R.string.network_proxy_restarting),
            modifier = Modifier.fillMaxWidth().testTag("network_proxy.restart_button"),
        ) {
            Text(stringResource(R.string.network_proxy_restart_action))
        }
    }
}

/** Error banner shown when reading the saved network policy failed, with a Retry action. */
@Composable
internal fun NetworkProxyLoadErrorCallout(
    errorRes: Int,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    WhiteNoiseCallout(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("network_proxy.load_error"),
        text = stringResource(errorRes),
        isError = true,
    ) {
        WhiteNoiseOutlinedButton(
            onClick = onRetry,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("network_proxy.load_retry"),
        ) {
            Text(stringResource(R.string.retry))
        }
    }
}

/** Radio selector choosing Direct, Tor (Orbot), or Custom SOCKS5 routing. */
@Composable
internal fun NetworkProxyModeGroup(
    selected: NetworkProxyOption,
    enabled: Boolean,
    onSelect: (NetworkProxyOption) -> Unit,
) {
    SettingsGroup(
        destination = SettingsDetail.NetworkProxy,
        surface = "network-proxy-mode",
        modifier = Modifier.selectableGroup().testTag("network_proxy.mode_group"),
    ) {
        row("direct") { rowContext ->
            SettingsChoice(
                context = rowContext,
                title = stringResource(R.string.network_proxy_mode_direct),
                subtitle = stringResource(R.string.network_proxy_mode_direct_detail),
                explanation = stringResource(R.string.explanation_privacy_network_direct),
                selected = selected == NetworkProxyOption.Direct,
                enabled = enabled,
                highlightSelected = false,
                modifier = Modifier.testTag("network_proxy.mode.direct"),
                onClick = { onSelect(NetworkProxyOption.Direct) },
            )
        }
        row("tor_orbot") { rowContext ->
            SettingsChoice(
                context = rowContext,
                title = stringResource(R.string.network_proxy_mode_tor_orbot),
                subtitle = stringResource(R.string.network_proxy_mode_tor_orbot_detail),
                explanation = stringResource(R.string.explanation_privacy_network_tor),
                selected = selected == NetworkProxyOption.TorOrbot,
                enabled = enabled,
                highlightSelected = false,
                modifier = Modifier.testTag("network_proxy.mode.tor_orbot"),
                onClick = { onSelect(NetworkProxyOption.TorOrbot) },
            )
        }
        row("custom_socks5") { rowContext ->
            SettingsChoice(
                context = rowContext,
                title = stringResource(R.string.network_proxy_mode_custom),
                subtitle = stringResource(R.string.network_proxy_mode_custom_detail),
                explanation = stringResource(R.string.explanation_privacy_network_custom),
                selected = selected == NetworkProxyOption.CustomSocks5,
                enabled = enabled,
                highlightSelected = false,
                modifier = Modifier.testTag("network_proxy.mode.custom"),
                onClick = { onSelect(NetworkProxyOption.CustomSocks5) },
            )
        }
    }
}

/** Compact Orbot status row that opens Orbot if installed or links to orbot.app otherwise. */
@Composable
internal fun NetworkProxyOrbotCard(
    installed: Boolean,
    onAction: () -> Unit,
) {
    SettingsGroup(modifier = Modifier.testTag("network_proxy.orbot_group")) {
        actionRow(
            key = "orbot_app",
            titleRes =
                if (installed) R.string.network_proxy_open_orbot else R.string.network_proxy_get_orbot,
            onClick = onAction,
            iconRes = R.drawable.ic_open_in_new,
            explanationRes = R.string.explanation_privacy_network_orbot,
            subtitleRes =
                if (installed) R.string.network_proxy_orbot_installed else R.string.network_proxy_orbot_not_installed,
            modifier = Modifier.testTag("network_proxy.orbot_action"),
        )
    }
}

/** Custom SOCKS5 numeric IP:port, optional credentials, and Tor remote DNS switch. */
@Suppress("LongMethod", "LongParameterList")
@Composable
internal fun NetworkProxyCustomFields(
    endpointField: TextFieldState,
    usernameField: TextFieldState,
    passwordField: TextFieldState,
    state: NetworkProxyUiState,
    onTorDnsChange: (Boolean) -> Unit,
    onRemoveSavedCredentialsChange: (Boolean) -> Unit = {},
    onSubmit: () -> Unit,
) {
    val editable = state.loaded && !state.busy
    SettingsPanel(modifier = Modifier.testTag("network_proxy.custom_panel")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            WhiteNoiseTextField(
                state = endpointField,
                enabled = editable,
                modifier = Modifier.fillMaxWidth().testTag("network_proxy.endpoint_field"),
                label = { Text(stringResource(R.string.network_proxy_endpoint_label)) },
                placeholder = { Text(stringResource(R.string.network_proxy_endpoint_placeholder)) },
                supportingText = { Text(stringResource(R.string.network_proxy_endpoint_hint)) },
                keyboardOptions = ExactLinkKeyboard.copy(imeAction = ImeAction.Next),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            WhiteNoiseTextField(
                state = usernameField,
                enabled = editable,
                modifier = Modifier.fillMaxWidth().testTag("network_proxy.username_field"),
                label = { Text(stringResource(R.string.network_proxy_username_label)) },
                keyboardOptions = ExactTextKeyboard.copy(imeAction = ImeAction.Next),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            WhiteNoiseSecureTextField(
                state = passwordField,
                enabled = editable,
                modifier = Modifier.fillMaxWidth().testTag("network_proxy.password_field"),
                label = { Text(stringResource(R.string.network_proxy_password_label)) },
                supportingText =
                    if (state.savedAuthenticated) {
                        { Text(stringResource(R.string.network_proxy_credentials_saved_hint)) }
                    } else {
                        null
                    },
                keyboardOptions =
                    ExactTextKeyboard.copy(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                onKeyboardAction = { onSubmit() },
            )
        }
    }
    SettingsGroup(modifier = Modifier.testTag("network_proxy.tor_dns_group")) {
        switchRow(
            key = "tor_dns",
            titleRes = R.string.network_proxy_tor_dns_title,
            checked = state.customTorEgress,
            onCheckedChange = onTorDnsChange,
            iconRes = R.drawable.ic_dns,
            explanationRes = R.string.explanation_privacy_network_tor_dns,
            subtitleRes = R.string.network_proxy_tor_dns_subtitle,
            enabled = editable,
            modifier = Modifier.testTag("network_proxy.tor_dns_switch"),
        )
        if (state.savedAuthenticated) {
            switchRow(
                key = "remove_credentials",
                titleRes = R.string.network_proxy_remove_credentials_title,
                checked = state.removeSavedCredentials,
                onCheckedChange = onRemoveSavedCredentialsChange,
                iconRes = R.drawable.ic_lock,
                subtitleRes = R.string.network_proxy_remove_credentials_subtitle,
                enabled = editable,
                modifier = Modifier.testTag("network_proxy.remove_credentials_switch"),
            )
        }
    }
}

/** Secondary Test connection button plus one-line probe result callout. */
@Composable
internal fun NetworkProxyTestSection(
    state: NetworkProxyUiState,
    onTestConnection: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseOutlinedButton(
            onClick = onTestConnection,
            enabled = state.loaded && !state.busy,
            loading = state.checking,
            loadingLabel = stringResource(R.string.network_proxy_testing),
            modifier = Modifier.fillMaxWidth().testTag("network_proxy.test_button"),
        ) {
            Text(stringResource(R.string.network_proxy_test_action))
        }
    }
    state.checkOutcome?.let { outcome ->
        val isError = outcome.isFailureOutcome()
        val icon =
            when {
                outcome == NetworkCheckOutcomeFfi.TOR -> R.drawable.ic_check
                outcome == NetworkCheckOutcomeFfi.NOT_TOR -> R.drawable.ic_warning
                isError -> R.drawable.ic_error
                else -> R.drawable.ic_info
            }
        SettingsCallout(
            text = stringResource(outcome.messageRes()),
            isError = isError,
            icon = icon,
            modifier =
                Modifier
                    .testTag("network_proxy.check_result")
                    .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Returns true when a probe outcome represents an error or unreachable proxy state. */
private fun NetworkCheckOutcomeFfi.isFailureOutcome(): Boolean =
    when (this) {
        NetworkCheckOutcomeFfi.INVALID_CANDIDATE,
        NetworkCheckOutcomeFfi.PROXY_UNREACHABLE,
        NetworkCheckOutcomeFfi.TIMEOUT,
        NetworkCheckOutcomeFfi.INVALID_RESPONSE,
        -> true
        NetworkCheckOutcomeFfi.OFF,
        NetworkCheckOutcomeFfi.TOR,
        NetworkCheckOutcomeFfi.NOT_TOR,
        -> false
    }
