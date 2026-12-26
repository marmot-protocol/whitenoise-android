@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.NetworkPolicyController
import dev.ipf.whitenoise.android.state.NetworkPolicyGateway
import dev.ipf.whitenoise.android.state.NetworkProxyOption
import dev.ipf.whitenoise.android.state.NetworkProxyUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.networkPolicyGateway
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.clearSecretText
import kotlinx.coroutines.launch

/**
 * Installation-wide Tor (Orbot) and SOCKS5 proxy configuration screen, reachable both before sign-in
 * and from Privacy & security.
 */
@Composable
internal fun NetworkProxyScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    gatewayOverride: NetworkPolicyGateway? = null,
    handleSystemBack: Boolean = false,
) {
    val context = LocalContext.current
    val gateway =
        remember(context, appState, gatewayOverride) {
            gatewayOverride ?: networkPolicyGateway(context, appState)
        }
    val controller = remember(gateway) { NetworkPolicyController(gateway) }
    NetworkProxyScreenContent(controller = controller, onBack = onBack, handleSystemBack = handleSystemBack)
}

/** Stateless/controller-driven host for [NetworkProxyScreen], directly exercisable in tests and previews. */
@Suppress("LongMethod")
@Composable
internal fun NetworkProxyScreenContent(
    controller: NetworkPolicyController,
    onBack: () -> Unit,
    handleSystemBack: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val state = controller.uiState
    val endpointField = rememberTextFieldState(controller.initialCustomEndpoint)
    // Keep proxy credentials out of Android saved instance state so plaintext never leaves memory.
    val usernameField = remember { TextFieldState() }
    val passwordField = remember { TextFieldState() }

    if (handleSystemBack) {
        BackHandler { if (!state.restarting) onBack() }
    } else {
        BackHandler(enabled = state.restarting) {}
    }

    LaunchedEffect(controller) { if (!controller.uiState.loaded) controller.load() }
    LaunchedEffect(controller.initialCustomEndpoint, state.loaded) {
        if (state.loaded && endpointField.text.toString() != controller.initialCustomEndpoint) {
            endpointField.setTextAndPlaceCursorAtEnd(controller.initialCustomEndpoint)
        }
    }
    var lastObservedInputs by remember {
        mutableStateOf(
            Triple(endpointField.text.toString(), usernameField.text.toString(), passwordField.text.toString()),
        )
    }
    LaunchedEffect(endpointField.text, usernameField.text, passwordField.text) {
        val current =
            Triple(endpointField.text.toString(), usernameField.text.toString(), passwordField.text.toString())
        if (current != lastObservedInputs) {
            lastObservedInputs = current
            controller.clearTransientFeedback()
        }
    }
    LifecycleResumeEffect(controller) {
        scope.launch { controller.refreshOrbotStatus() }
        onPauseOrDispose { }
    }
    DisposableEffect(usernameField, passwordField) {
        onDispose {
            usernameField.clearSecretText()
            passwordField.clearSecretText()
        }
    }

    val endpointText = endpointField.text.toString()
    val usernameText = usernameField.text.toString()
    val passwordText = passwordField.text.toString()
    val hasChanges =
        state.loaded && controller.hasUnsavedChanges(endpointText, usernameText, passwordText)

    fun saveNow() {
        scope.launch {
            val saved = controller.save(endpointText, usernameText, passwordText)
            if (saved) {
                lastObservedInputs = Triple(endpointField.text.toString(), "", "")
                usernameField.clearSecretText()
                passwordField.clearSecretText()
            }
        }
    }

    SettingsScaffold(
        title = stringResource(R.string.network_proxy_title),
        onBack = { if (!state.restarting) onBack() },
        bottomBar = {
            SettingsBottomAction {
                WhiteNoiseButton(
                    onClick = ::saveNow,
                    enabled = hasChanges && !state.busy,
                    loading = state.saving,
                    loadingLabel = stringResource(R.string.network_proxy_saving),
                    modifier = Modifier.fillMaxWidth().testTag("network_proxy.save_button"),
                ) {
                    Text(stringResource(R.string.save))
                }
            }
        },
    ) {
        SettingsList(listTag = "network_proxy.list") {
            networkProxyStatusItems(
                state = state,
                onRestart = { scope.launch { controller.restartApp() } },
            )
            networkProxyOptionItems(
                state = state,
                endpointField = endpointField,
                usernameField = usernameField,
                passwordField = passwordField,
                onSelectOption = controller::selectOption,
                onOpenOrbot = { controller.openOrInstallOrbot() },
                onTorDnsChange = controller::setCustomTorEgress,
                onSubmit = { if (hasChanges && !state.busy) saveNow() },
            )
            networkProxyFeedbackItems(
                state = state,
                onTestConnection = {
                    scope.launch { controller.testConnection(endpointText, usernameText, passwordText) }
                },
            )
        }
    }
}

/** Emits pending-restart and load-error banners at the top of the Network & proxy list. */
private fun LazyListScope.networkProxyStatusItems(
    state: NetworkProxyUiState,
    onRestart: () -> Unit,
) {
    if (state.restartRequired) {
        item(key = "network_proxy.restart") {
            NetworkProxyRestartCallout(restarting = state.restarting, onRestart = onRestart)
        }
    }
    state.loadErrorRes?.let { errorRes ->
        item(key = "network_proxy.load_error") {
            SettingsCallout(
                text = stringResource(errorRes),
                isError = true,
                modifier = Modifier.testTag("network_proxy.load_error"),
            )
        }
    }
}

/** Emits the routing mode selector and the contextual Orbot or Custom SOCKS5 detail controls. */
@Suppress("LongParameterList")
private fun LazyListScope.networkProxyOptionItems(
    state: NetworkProxyUiState,
    endpointField: TextFieldState,
    usernameField: TextFieldState,
    passwordField: TextFieldState,
    onSelectOption: (NetworkProxyOption) -> Unit,
    onOpenOrbot: () -> Unit,
    onTorDnsChange: (Boolean) -> Unit,
    onSubmit: () -> Unit,
) {
    item(key = "network_proxy.mode_section") {
        SettingsSection(stringResource(R.string.network_proxy_section_connection))
    }
    item(key = "network_proxy.mode_choices") {
        NetworkProxyModeGroup(
            selected = state.selectedOption,
            enabled = state.loaded && !state.busy,
            onSelect = onSelectOption,
        )
    }
    if (state.selectedOption == NetworkProxyOption.TorOrbot) {
        item(key = "network_proxy.orbot") {
            NetworkProxyOrbotCard(installed = state.orbotInstalled, onAction = onOpenOrbot)
        }
    }
    if (state.selectedOption == NetworkProxyOption.CustomSocks5) {
        item(key = "network_proxy.custom_section") {
            SettingsSection(stringResource(R.string.network_proxy_section_details))
        }
        item(key = "network_proxy.custom_fields") {
            NetworkProxyCustomFields(
                endpointField = endpointField,
                usernameField = usernameField,
                passwordField = passwordField,
                state = state,
                onTorDnsChange = onTorDnsChange,
                onSubmit = onSubmit,
            )
        }
    }
}

/** Emits the connection test button, probe result, save status, and `.onion` limitation note. */
private fun LazyListScope.networkProxyFeedbackItems(
    state: NetworkProxyUiState,
    onTestConnection: () -> Unit,
) {
    if (state.selectedOption != NetworkProxyOption.Direct) {
        item(key = "network_proxy.test") {
            NetworkProxyTestSection(state = state, onTestConnection = onTestConnection)
        }
    }
    state.saveErrorRes?.let { errorRes ->
        item(key = "network_proxy.save_error") {
            SettingsCallout(
                text = stringResource(errorRes),
                isError = true,
                modifier =
                    Modifier
                        .testTag("network_proxy.save_error")
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    if (state.savedConfirmation) {
        item(key = "network_proxy.saved") {
            SettingsCallout(
                text = stringResource(R.string.network_proxy_saved_active),
                icon = R.drawable.ic_check,
                modifier =
                    Modifier
                        .testTag("network_proxy.saved_confirmation")
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    if (state.selectedOption != NetworkProxyOption.Direct) {
        item(key = "network_proxy.onion_note") {
            SettingsExplainer(
                text = stringResource(R.string.network_proxy_onion_note),
                modifier = Modifier.testTag("network_proxy.onion_note"),
            )
        }
    }
}
