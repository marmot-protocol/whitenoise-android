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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayAddressAttention
import dev.ipf.whitenoise.android.state.relayAddressAttention
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The Add relay task sheet offers one-tap Inbox additions and keeps the manual URL and role controls available.
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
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
            WhiteNoiseSheetHeader(title = stringResource(R.string.add_relay), onClose = close)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                SuggestedInboxRelayRows(
                    relays = suggestedInboxRelays.takeIf { AccountRelayRole.Inbox in roles }.orEmpty(),
                    rejectedUrls = rejectedUrls,
                    enabled = !busy && terminal.acceptsInput,
                    onAdd = { urls -> onAdd(urls, setOf(AccountRelayRole.Inbox)) { terminal.close(onDismiss) } },
                )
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
@Suppress("FunctionNaming")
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

/** Each suggested relay publishes only to the inbox list, regardless of the manual form's other selections. */
@Suppress("FunctionNaming")
@Composable
private fun SuggestedInboxRelayRows(
    relays: List<String>,
    rejectedUrls: List<String>,
    enabled: Boolean,
    onAdd: (List<String>) -> Unit,
) {
    if (relays.isEmpty()) return
    SettingsSection(stringResource(R.string.relay_suggested_inbox))
    SettingsGroup {
        if (relays.size == 2) {
            suggestedRelayRow(
                tag = "relay.add.suggested.all",
                title = { stringResource(R.string.relay_add_both_whitenoise) },
                enabled = enabled,
                rejected = relays == rejectedUrls,
                onClick = { onAdd(relays) },
            )
        }
        relays.forEach { url ->
            suggestedRelayRow(
                tag = "relay.add.suggested.$url",
                title = { stringResource(R.string.relay_add_suggested, relayName(url)) },
                enabled = enabled,
                rejected = url == rejectedUrls.singleOrNull(),
                onClick = { onAdd(listOf(url)) },
            )
        }
    }
}

/** Adds one recommendation action to the group with its own retry feedback. */
private fun SettingsGroupScope.suggestedRelayRow(
    tag: String,
    title: @Composable () -> String,
    enabled: Boolean,
    rejected: Boolean,
    onClick: () -> Unit,
) {
    row(tag) { context ->
        SettingsAction(
            context = context,
            title = title(),
            onClick = onClick,
            modifier = Modifier.testTag(tag),
            subtitle = if (rejected) stringResource(R.string.toast_relay_update_failed) else null,
            enabled = enabled,
            leading = { SettingsLeadingIcon(R.drawable.ic_add) },
            titleCanContainEmoji = false,
        )
    }
}
