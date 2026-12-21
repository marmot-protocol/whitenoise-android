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

/** Published / Missing / Status unavailable per list, then the one contextual action the state allows. */
internal fun SettingsGroupScope.relayPublicationRows(
    state: RelaysUiState,
    onRefresh: () -> Unit,
    onPublishMissing: () -> Unit,
    allowPublishMissing: Boolean,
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
    relayPublicationAction(state, onRefresh, onPublishMissing, allowPublishMissing)
}

/** The single action the current publication state allows: progress, Retry, Refresh, or Publish missing. */
@Suppress("LongMethod")
private fun SettingsGroupScope.relayPublicationAction(
    state: RelaysUiState,
    onRefresh: () -> Unit,
    onPublishMissing: () -> Unit,
    allowPublishMissing: Boolean,
) {
    val lists = state.lists
    val running = state.publication.running
    val failed = state.publication.failed
    when {
        running != null ->
            row("running") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(running.progressRes),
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
        failed != null ->
            row("retry") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.retry),
                    onClick = if (failed == RelayPublicationOperation.Refresh) onRefresh else onPublishMissing,
                    modifier = Modifier.testTag("relay.publication.retry"),
                    subtitle = stringResource(failed.failureRes),
                    explanation = stringResource(R.string.explanation_relays_retry),
                    enabled = !state.busy,
                    leading = { SettingsLeadingIcon(R.drawable.ic_replay) },
                )
            }
        else -> {
            actionRow(
                "refresh",
                R.string.relay_list_refresh,
                onRefresh,
                iconRes = R.drawable.ic_refresh,
                explanationRes = R.string.explanation_relays_refresh,
                modifier = Modifier.testTag("relay.publication.refresh"),
                enabled = !state.busy,
            )
            if (allowPublishMissing && lists != null && lists.missing.isNotEmpty()) {
                actionRow(
                    "publish",
                    R.string.relay_list_publish,
                    onPublishMissing,
                    iconRes = R.drawable.ic_publish,
                    explanationRes = R.string.explanation_relays_publish_missing,
                    subtitleRes = R.string.relay_list_publish_help,
                    modifier = Modifier.testTag("relay.publication.publish"),
                    enabled = !state.busy,
                )
            }
        }
    }
}
