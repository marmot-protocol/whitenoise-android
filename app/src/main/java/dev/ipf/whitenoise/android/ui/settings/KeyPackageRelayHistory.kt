package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay

/** Current slot winners first, then superseded events newest first, so a stale relay copy is easy to spot. */
internal fun relayHistoryRows(
    events: List<AccountKeyPackageRelayEventFfi>,
    isCurrentEvent: (AccountKeyPackageRelayEventFfi) -> Boolean = { it.isCurrent },
): List<AccountKeyPackageRelayEventFfi> {
    val order =
        compareByDescending<AccountKeyPackageRelayEventFfi> { isCurrentEvent(it) }.thenByDescending { it.createdAt }
    return events.sortedWith(order)
}

/**
 * Relay history section of the Key packages screen (MDK 0.10.0 `accountKeyPackageRelayEvents`): one settings group
 * with a row per event. MDK does not promise one event per id, and the group rejects a repeated key, so each key
 * carries the row's position as well as the event id.
 */
@Suppress("FunctionNaming")
@Composable
internal fun KeyPackageRelayHistory(
    events: List<AccountKeyPackageRelayEventFfi>,
    kindForEvent: ((AccountKeyPackageRelayEventFfi) -> KeyPackageKind)? = null,
    isCurrentEvent: (AccountKeyPackageRelayEventFfi) -> Boolean = { it.isCurrent },
) {
    SettingsSection(stringResource(R.string.key_package_relay_history))
    if (events.isEmpty()) {
        SettingsExplainer(stringResource(R.string.developer_not_published))
        return
    }
    SettingsGroup {
        relayHistoryRows(events, isCurrentEvent).forEachIndexed { index, event ->
            row("relay_event.$index.${event.eventIdHex}") { context ->
                KeyPackageRelayEventRow(
                    context = context,
                    event = event,
                    kind = kindForEvent?.invoke(event),
                    isCurrent = isCurrentEvent(event),
                )
            }
        }
    }
}

/** One observed relay event: short KeyPackage reference, publication time and relays, current or previous key. */
@Suppress("FunctionNaming")
@Composable
internal fun KeyPackageRelayEventRow(
    context: SettingsRowContext,
    event: AccountKeyPackageRelayEventFfi,
    kind: KeyPackageKind? = null,
    isCurrent: Boolean = event.isCurrent,
) {
    val publishedAt =
        IdentityFormatter
            .dateTime(event.createdAt, LocalConfiguration.current.locales[0], display = currentDateTimeDisplay())
            .ifEmpty { "—" }
    val relays = event.sourceRelays.joinToString().ifEmpty { "—" }
    val statusRes =
        when {
            isCurrent -> R.string.key_package_current
            kind != null -> R.string.key_package_previous_key
            else -> R.string.key_package_superseded
        }
    SettingsGroupPanel(context) {
        SettingsRichRow(
            modifier = Modifier.testTag("key_packages.relay_event.${event.eventIdHex}"),
            headlineContent = {
                val shortRef = IdentityFormatter.short(event.keyPackageRefHex, prefix = 12, suffix = 8)
                if (kind == null) {
                    Text(shortRef, fontFamily = FontFamily.Monospace)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeyPackageKindBadge(kind)
                        Text(
                            shortRef,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            supportingContent = {
                Text(stringResource(R.string.key_package_relay_event_summary, publishedAt, relays))
            },
            trailingContent = {
                Text(
                    stringResource(statusRes),
                    style = MaterialTheme.typography.labelMedium,
                    color =
                        if (isCurrent) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            },
        )
    }
}

/**
 * The settings row for content the fixed-text rows cannot carry: a profile or contact identity, a monospace
 * reference, or a coloured status. It is a Material list item on a transparent fill, so the enclosing
 * [SettingsGroupPanel] owns the shape, fill and AMOLED outline. The headline is `bodyLarge`, or `titleMedium` for a
 * [hero] identity row, over supporting text in the variant colour. The slots take the same names as [ListItem]'s,
 * and the caller owns any click or semantics.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun SettingsRichRow(
    headlineContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    hero: Boolean = false,
    supportingContent: (@Composable () -> Unit)? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val headlineStyle = if (hero) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge
    ListItem(
        headlineContent = { ProvideTextStyle(headlineStyle, headlineContent) },
        modifier = modifier,
        supportingContent = supportingContent,
        leadingContent = leadingContent,
        trailingContent = trailingContent,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
