@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import dev.ipf.whitenoise.android.state.hasUnsavedChanges
import dev.ipf.whitenoise.android.state.networkPolicyGateway
import dev.ipf.whitenoise.android.ui.common.SecureSecretSurface
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.clearSecretText
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveConfirmation
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellRouteLeaveGuard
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
    val listState = rememberLazyListState()
    val state = controller.uiState
    val endpointField = rememberTextFieldState(controller.initialCustomEndpoint)
    var endpointEdited by rememberSaveable { mutableStateOf(false) }
    // Keep proxy credentials out of Android saved instance state so plaintext never leaves memory.
    val usernameField = remember { TextFieldState() }
    val passwordField = remember { TextFieldState() }
    var lastObservedInputs by remember {
        mutableStateOf(
            Triple(endpointField.text.toString(), usernameField.text.toString(), passwordField.text.toString()),
        )
    }

    NetworkProxyScreenEffects(
        controller = controller,
        state = state,
        endpointField = endpointField,
        endpointEdited = endpointEdited,
        onEndpointEdited = { endpointEdited = true },
        usernameField = usernameField,
        passwordField = passwordField,
        handleSystemBack = handleSystemBack,
        onBack = onBack,
        lastObservedInputs = { lastObservedInputs },
        onInputsObserved = { lastObservedInputs = it },
    )

    val endpointText = endpointField.text.toString()
    val usernameText = usernameField.text.toString()
    val passwordText = passwordField.text.toString()
    val hasChanges = state.loaded && state.hasUnsavedChanges(endpointText, usernameText, passwordText)
    val saveEnabled = state.canSaveNetworkPolicy(hasChanges)

    /** Resets only the form inputs and keeps the Settings page's viewport. */
    fun resetInputs(endpoint: String) {
        if (endpointField.text.toString() != endpoint) endpointField.setTextAndPlaceCursorAtEnd(endpoint)
        endpointEdited = false
        lastObservedInputs = Triple(endpoint, "", "")
        usernameField.clearSecretText()
        passwordField.clearSecretText()
    }
    val hasDraft =
        state.networkProxyDraftRequiresConfirmation(
            hasChanges,
            endpointText.takeIf { endpointEdited },
            controller.initialCustomEndpoint,
            usernameText,
            passwordText,
        )
    NetworkProxyRelayRecoveryGuard(state, hasDraft) {
        if (state.hasHiddenDnsDraft) controller.setCustomTorEgress(false)
        resetInputs(controller.initialCustomEndpoint)
    }

    /** Persists the current form inputs and clears secret fields when the save succeeds. */
    fun saveNow() {
        scope.launch {
            if (controller.save(endpointText, usernameText, passwordText)) {
                val saved = controller.uiState
                val canonical =
                    saved.savedStatus?.proxyEndpoint?.takeIf {
                        saved.selectedOption == NetworkProxyOption.CustomSocks5 && it.isNotBlank()
                    }
                resetInputs(canonical ?: endpointField.text.toString())
                if (saved.restartRequired) listState.animateScrollToItem(0)
            }
        }
    }

    SettingsScaffold(
        title = stringResource(R.string.network_proxy_title),
        onBack = { if (!state.restarting) onBack() },
        bottomBar = { NetworkProxySaveAction(state, saveEnabled, ::saveNow) },
    ) {
        SettingsList(state = listState, listTag = "network_proxy.list") {
            networkProxyStatusItems(
                state = state,
                onRestart = { scope.launch { controller.restartApp() } },
                onRetryLoad = { scope.launch { controller.load() } },
            )
            networkProxyOptionItems(
                state = state,
                endpointField = endpointField,
                usernameField = usernameField,
                passwordField = passwordField,
                onSelectOption = controller::selectOption,
                onOpenOrbot = { controller.openOrInstallOrbot() },
                onTorDnsChange = controller::setCustomTorEgress,
                onRemoveSavedCredentialsChange = { remove ->
                    if (remove) {
                        lastObservedInputs = Triple(endpointField.text.toString(), "", "")
                        usernameField.clearSecretText()
                        passwordField.clearSecretText()
                    }
                    controller.setRemoveSavedCredentials(remove)
                },
                onSubmit = { if (saveEnabled) saveNow() },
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

/** Keep Direct available to repair an unreadable policy even when there is no draft to discard. */
private fun NetworkProxyUiState.canSaveNetworkPolicy(hasChanges: Boolean): Boolean =
    loaded && !busy && (hasChanges || (selectedOption == NetworkProxyOption.Direct && loadErrorRes != null))

/** Direct and Orbot both start with custom DNS off, but changing modes keeps an unsaved toggle. */
private val NetworkProxyUiState.hasHiddenDnsDraft: Boolean
    get() = selectedOption != NetworkProxyOption.CustomSocks5 && customTorEgress

/** Include retained DNS edits even when the selected transport hides the toggle. */
private fun NetworkProxyUiState.networkProxyDraftRequiresConfirmation(
    hasChanges: Boolean,
    editedEndpoint: String?,
    savedEndpoint: String,
    username: String,
    password: String,
): Boolean =
    hasChanges ||
        hasHiddenDnsDraft ||
        (editedEndpoint != null && editedEndpoint != savedEndpoint) ||
        username.isNotEmpty() ||
        password.isNotEmpty()

@Composable
private fun NetworkProxySaveAction(
    state: NetworkProxyUiState,
    enabled: Boolean,
    onSave: () -> Unit,
) {
    SettingsBottomAction {
        WhiteNoiseButton(
            onClick = onSave,
            enabled = enabled,
            loading = state.saving,
            loadingLabel = stringResource(R.string.network_proxy_saving),
            modifier = Modifier.fillMaxWidth().testTag("network_proxy.save_button"),
        ) {
            Text(stringResource(R.string.save))
        }
    }
}

/** Keeps the current proxy inputs in memory while the user decides whether to leave for Relays. */
@Composable
internal fun NetworkProxyRelayRecoveryGuard(
    state: NetworkProxyUiState,
    hasChanges: Boolean,
    onDiscard: () -> Unit,
) {
    var pendingExit by remember { mutableStateOf<ShellLeaveConfirmation?>(null) }
    var dismissedExit by remember { mutableStateOf<ShellLeaveConfirmation?>(null) }
    val waitForCommit = state.saving || state.restarting
    ShellRouteLeaveGuard(onlyFor = ShellLeaveDestination.AccountRelays) { confirmation ->
        if (waitForCommit || hasChanges) {
            dismissedExit = null
            pendingExit = confirmation
        } else {
            confirmation.proceed()
        }
    }
    val confirmation = pendingExit ?: return
    LaunchedEffect(confirmation, waitForCommit, hasChanges) {
        if (!waitForCommit && !hasChanges && dismissedExit !== confirmation) {
            pendingExit = null
            confirmation.proceed()
        }
    }
    if (hasChanges || dismissedExit === confirmation) {
        key(confirmation) {
            SettingsDraftDiscardDialog(
                onDiscard = {
                    pendingExit = null
                    if (!state.busy) confirmation.proceed(onDiscard)
                },
                onKeepEditing = {
                    if (pendingExit === confirmation) pendingExit = null
                    if (dismissedExit === confirmation) dismissedExit = null
                },
                showFolderDetails = false,
                confirmEnabled = !state.busy,
                onKeepEditingStarted = { dismissedExit = confirmation },
            )
        }
    }
}

/** Runs lifecycle, Back-handling, endpoint sync, and secret-clearing effects for [NetworkProxyScreenContent]. */
@Suppress("LongParameterList")
@Composable
private fun NetworkProxyScreenEffects(
    controller: NetworkPolicyController,
    state: NetworkProxyUiState,
    endpointField: TextFieldState,
    endpointEdited: Boolean,
    onEndpointEdited: () -> Unit,
    usernameField: TextFieldState,
    passwordField: TextFieldState,
    handleSystemBack: Boolean,
    onBack: () -> Unit,
    lastObservedInputs: () -> Triple<String, String, String>,
    onInputsObserved: (Triple<String, String, String>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (state.selectedOption == NetworkProxyOption.CustomSocks5) SecureSecretSurface()
    if (handleSystemBack) {
        BackHandler { if (!state.restarting) onBack() }
    } else {
        BackHandler(enabled = state.restarting) {}
    }
    LaunchedEffect(controller) { if (!controller.uiState.loaded) controller.load() }
    LaunchedEffect(controller.initialCustomEndpoint, state.loaded, endpointEdited) {
        if (state.loaded && !endpointEdited && endpointField.text.toString() != controller.initialCustomEndpoint) {
            endpointField.setTextAndPlaceCursorAtEnd(controller.initialCustomEndpoint)
            onInputsObserved(
                Triple(
                    controller.initialCustomEndpoint,
                    usernameField.text.toString(),
                    passwordField.text.toString(),
                ),
            )
        }
    }
    LaunchedEffect(endpointField.text, usernameField.text, passwordField.text) {
        val current =
            Triple(endpointField.text.toString(), usernameField.text.toString(), passwordField.text.toString())
        val previous = lastObservedInputs()
        if (current != previous) {
            if (current.first != previous.first) onEndpointEdited()
            onInputsObserved(current)
            if (current.second.isNotEmpty() || current.third.isNotEmpty()) {
                controller.setRemoveSavedCredentials(false)
            }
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
}

/** Emits pending-restart and load-error banners at the top of the Network & proxy list. */
private fun LazyListScope.networkProxyStatusItems(
    state: NetworkProxyUiState,
    onRestart: () -> Unit,
    onRetryLoad: () -> Unit,
) {
    if (state.restartRequired) {
        item(key = "network_proxy.restart") {
            NetworkProxyRestartCallout(
                restarting = state.restarting,
                enabled = !state.busy,
                onRestart = onRestart,
            )
        }
    }
    state.loadErrorRes?.let { errorRes ->
        item(key = "network_proxy.load_error") {
            NetworkProxyLoadErrorCallout(
                errorRes = errorRes,
                enabled = !state.busy,
                onRetry = onRetryLoad,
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
    onRemoveSavedCredentialsChange: (Boolean) -> Unit,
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
                onRemoveSavedCredentialsChange = onRemoveSavedCredentialsChange,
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
