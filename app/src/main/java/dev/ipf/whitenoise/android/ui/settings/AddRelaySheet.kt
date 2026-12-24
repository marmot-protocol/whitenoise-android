package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayAddressAttention
import dev.ipf.whitenoise.android.state.relayAddressAttention
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The Add relay task sheet takes a manual URL and roles. A header warning offers the missing White Noise Inbox relays.
 */
@Suppress("LongMethod")
@Composable
internal fun AddRelaySheet(
    existing: List<AccountRelay>,
    busy: Boolean,
    rejectedUrls: List<String>,
    onDismiss: () -> Unit,
    onAdd: (List<String>, Set<AccountRelayRole>, () -> Unit) -> Unit,
    ownerKey: Any? = Unit,
    initialRoles: Set<AccountRelayRole> = AccountRelayRole.entries.toSet(),
    suggestedInboxRelays: List<String> = emptyList(),
    suggestionError: String? = null,
    onAddSuggested: (List<String>, () -> Unit) -> Unit = { urls, close ->
        onAdd(urls, setOf(AccountRelayRole.Inbox), close)
    },
) {
    val value: TextFieldState = rememberTextFieldState()
    var roles by rememberSaveable { mutableStateOf(initialRoles) }
    val currentValue = value.text.toString().trim()
    val attention = relayAddressAttention(currentValue)
    val onion = attention == RelayAddressAttention.OnionRequiresTor
    // Mirrors MarmotKit, which refuses onion endpoints at classify/publish: None is a structurally acceptable
    // secure address that is not an onion relay, so an onion address is never offered for publication.
    val acceptable = currentValue.isNotEmpty() && attention == RelayAddressAttention.None
    val duplicate = acceptable && roles.isNotEmpty() && missingRelayRoles(existing, currentValue, roles).isEmpty()
    val rejected = rejectedUrls.singleOrNull() == currentValue
    val canAdd = acceptable && !duplicate && roles.isNotEmpty() && !busy
    WhiteNoiseTerminalBottomSheet(onDismiss = onDismiss, ownerKey = ownerKey, lockWhileClosing = true) { terminal ->
        val close = { terminal.close(onDismiss) }
        Column(Modifier.fillMaxWidth()) {
            WhiteNoiseSheetHeader(title = stringResource(R.string.add_relay), onClose = close) {
                InboxSuggestionWarning(
                    relays = suggestedInboxRelays,
                    rejectedUrls = rejectedUrls,
                    suggestionError = suggestionError,
                    busy = busy,
                    enabled = terminal.acceptsInput,
                    onAdd = { urls -> onAddSuggested(urls) { terminal.close(onDismiss) } },
                )
            }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                AddRelayUrlField(value, onion, invalid = duplicate || rejected)
                SettingsSection(stringResource(R.string.use_for))
                SettingsGroup(modifier = Modifier.testTag("relay.add.roles")) {
                    AccountRelayRole.entries.forEach { role ->
                        row(role.name) { context ->
                            SettingsSwitch(
                                context = context,
                                title = stringResource(role.labelRes),
                                checked = role in roles,
                                onCheckedChange = { selected -> roles = if (selected) roles + role else roles - role },
                                subtitle = stringResource(role.helpRes),
                                explanation = stringResource(role.explanationRes()),
                                leading = { SettingsLeadingIcon(role.iconRes) },
                            )
                        }
                    }
                }
                if (roles.isEmpty()) SettingsExplainer(stringResource(R.string.choose_at_least_one_role))
            }
            SettingsBottomAction(color = MaterialTheme.colorScheme.surfaceContainerLow, elevated = false) {
                WhiteNoiseButton(
                    onClick = { onAdd(listOf(currentValue), roles) { terminal.close(onDismiss) } },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("relay.add.submit")
                            .explainOnLongPress(R.string.add_relay, R.string.explanation_relays_add_submit),
                    enabled = canAdd && terminal.acceptsInput,
                    loading = busy,
                    loadingLabel = stringResource(R.string.relay_list_publishing),
                ) { Text(stringResource(R.string.add_relay)) }
            }
        }
    }
}

/** Manual URL entry with inline guidance for unsupported or rejected addresses. */
@Composable
private fun AddRelayUrlField(
    value: TextFieldState,
    onion: Boolean,
    invalid: Boolean,
) {
    WhiteNoiseTextField(
        state = value,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("relay.add.url"),
        label = { Text(stringResource(R.string.relay_url)) },
        placeholder = { Text("wss://relay.example.com") },
        supportingText = { Text(stringResource(addRelayHelpRes(onion))) },
        errorMessage = addRelayErrorRes(onion, invalid)?.let { stringResource(it) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        lineLimits = TextFieldLineLimits.SingleLine,
    )
}

/**
 * A warning triangle in the sheet header when the White Noise relays are missing from Inbox. Tapping it explains why
 * and offers one action that adds every missing default to Inbox; the dialog stays open until that edit succeeds.
 */
@Composable
private fun InboxSuggestionWarning(
    relays: List<String>,
    rejectedUrls: List<String>,
    suggestionError: String?,
    busy: Boolean,
    enabled: Boolean,
    onAdd: (List<String>) -> Unit,
) {
    if (relays.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.relay_inbox_suggestion_title)
    IconButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag("relay.add.inbox_warning")) {
        Icon(painterResource(R.drawable.ic_warning), title, tint = MaterialTheme.colorScheme.error)
    }
    if (!open) return
    val failure =
        if (relays == rejectedUrls) suggestionError ?: stringResource(R.string.toast_relay_update_failed) else null
    ConfirmDialog(
        title = title,
        message = stringResource(R.string.relay_inbox_suggestion_detail),
        confirmLabel =
            relays.singleOrNull()?.let { stringResource(R.string.relay_add_suggested, relayName(it)) }
                ?: stringResource(R.string.relay_add_both_whitenoise),
        onConfirm = { onAdd(relays) },
        onDismiss = { open = false },
        identity = failure?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
        confirmEnabled = enabled && !busy,
        closeOnConfirm = false,
        confirmTag = "relay.add.suggested",
        emojiLabels = false,
    )
}

/**
 * Asks before an addition publishes a relay list that a read of the published lists did not find (#3818). The new
 * list would replace one on relays this device could not reach.
 */
@Composable
internal fun NewRelayListConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.relay_new_list_title),
        message = stringResource(R.string.relay_new_list_detail),
        confirmLabel = stringResource(R.string.add_relay),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
