package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilledTonalButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Restore controls belong to general Relay Settings. A review opened from Chats offers individual edits. */
internal fun LazyListScope.relayRestoreSection(
    available: Boolean,
    defaultsInUse: Boolean,
    onRestore: () -> Unit,
) {
    item(key = "search.Relays.8") {
        WhiteNoiseFilledTonalButton(
            onClick = onRestore,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = WhiteNoiseSpacing.Section,
                        end = WhiteNoiseSpacing.CompactScreenMargin,
                    ).testTag("relays.restore")
                    .explainOnLongPress(R.string.restore_default_relays, R.string.explanation_relays_restore),
            enabled = available && !defaultsInUse,
        ) { Text(stringResource(R.string.restore_default_relays)) }
    }
    item(key = "search.Relays.9") {
        SettingsExplainer(
            stringResource(if (defaultsInUse) R.string.relay_defaults_in_use else R.string.relay_restore_help),
        )
    }
}

/** Shows the observed status of each list and a read-only refresh action. */
internal fun SettingsGroupScope.relayPublicationRows(
    state: RelaysUiState,
    onRefresh: () -> Unit,
) {
    val lists = state.lists
    row("posting") { context ->
        SettingsValue(
            context = context,
            title = stringResource(R.string.nip_65),
            value = stringResource(relayListStatusRes(lists, MissingRelayListKindFfi.NIP65)),
            modifier = Modifier.testTag("relay.publication.posting"),
            explanation = stringResource(R.string.explanation_relays_posting),
            leading = { SettingsLeadingIcon(R.drawable.ic_send) },
        )
    }
    row("receiving") { context ->
        SettingsValue(
            context = context,
            title = stringResource(R.string.inbox),
            value = stringResource(relayListStatusRes(lists, MissingRelayListKindFfi.INBOX)),
            modifier = Modifier.testTag("relay.publication.receiving"),
            explanation = stringResource(R.string.explanation_relays_receiving),
            leading = { SettingsLeadingIcon(R.drawable.ic_inbox) },
        )
    }
    relayPublicationAction(state, onRefresh)
}

/** Shows refresh progress, retries a failed read, or starts a new refresh. */
private fun SettingsGroupScope.relayPublicationAction(
    state: RelaysUiState,
    onRefresh: () -> Unit,
) {
    when (state.refresh) {
        RelayListRefresh.Running ->
            row("running") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.relay_list_refreshing),
                    onClick = {},
                    enabled = false,
                    leading = {
                        CircularProgressIndicator(
                            Modifier.size(RelayProgressSize).clearAndSetSemantics {},
                            strokeWidth = 2.dp,
                        )
                    },
                )
            }
        RelayListRefresh.Failed ->
            row("retry") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.retry),
                    onClick = onRefresh,
                    modifier = Modifier.testTag("relay.publication.retry"),
                    subtitle = stringResource(R.string.relay_list_refresh_failed),
                    explanation = stringResource(R.string.explanation_relays_retry),
                    enabled = !state.busy,
                    leading = { SettingsLeadingIcon(R.drawable.ic_replay) },
                )
            }
        RelayListRefresh.Idle ->
            actionRow(
                "refresh",
                R.string.relay_list_refresh,
                onRefresh,
                iconRes = R.drawable.ic_refresh,
                explanationRes = R.string.explanation_relays_refresh,
                modifier = Modifier.testTag("relay.publication.refresh"),
                enabled = !state.busy,
            )
    }
}
