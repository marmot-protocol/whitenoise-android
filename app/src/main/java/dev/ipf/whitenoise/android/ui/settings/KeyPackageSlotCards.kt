@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.byteCountText
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import dev.ipf.whitenoise.android.ui.theme.statusColors
import java.util.Locale

private const val QUANTUM_PILL_SURFACE_ALPHA = 0.14f
private val KIND_BADGE_ICON_SIZE = 14.dp
private val KIND_BADGE_CORNER_RADIUS = 12.dp

/** Localized publication state label for one of this device's KeyPackage slots. */
@StringRes
internal fun slotStatusLabelRes(slot: KeyPackageCurrentSlot): Int =
    when {
        slot.replacementPending -> R.string.key_package_status_updating
        slot.published -> R.string.key_package_status_published
        else -> R.string.key_package_status_not_published
    }

/** Compact pill badge indicating whether a KeyPackage is quantum-safe, classical, or unknown. */
@Composable
internal fun KeyPackageKindBadge(
    kind: KeyPackageKind,
    modifier: Modifier = Modifier,
) {
    val (labelRes, iconRes) =
        when (kind) {
            KeyPackageKind.QUANTUM_SAFE -> R.string.quantum_safe_badge to R.drawable.ic_verified_user
            KeyPackageKind.CLASSICAL -> R.string.classical_badge to R.drawable.ic_settings_key
            KeyPackageKind.UNKNOWN -> R.string.unknown to R.drawable.ic_settings_key
        }
    val isQuantum = kind == KeyPackageKind.QUANTUM_SAFE
    val amoled = isAmoledSurfaceTheme()
    val containerColor =
        when {
            isQuantum -> MaterialTheme.statusColors.success.copy(alpha = QUANTUM_PILL_SURFACE_ALPHA)
            amoled -> MaterialTheme.colorScheme.surface
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        }
    val contentColor =
        if (isQuantum) {
            MaterialTheme.statusColors.success
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Surface(
        color = containerColor,
        border = if (!isQuantum) amoledOutlineBorder() else null,
        shape = RoundedCornerShape(KIND_BADGE_CORNER_RADIUS),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(KIND_BADGE_ICON_SIZE),
            )
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
            )
        }
    }
}

/** Emits the published packages beyond this device's own, relay history, and retained local material. */
internal fun LazyListScope.keyPackageInventoryItems(
    state: KeyPackagesState,
    presentation: KeyPackagesPresentation,
    relayEvents: List<AccountKeyPackageRelayEventFfi>,
    onDelete: (AccountKeyPackageFfi) -> Unit,
) {
    if (!presentation.hasCurrentSlots || presentation.otherPublished.isNotEmpty()) {
        val headerRes = if (presentation.hasCurrentSlots) R.string.key_package_other_relay else R.string.published
        item { SettingsSection(stringResource(headerRes)) }
    }
    if (!presentation.hasCurrentSlots && KeyPackagesSection.Empty in state.sections) {
        item {
            SettingsExplainer(
                stringResource(
                    if (presentation.retained.isEmpty()) {
                        R.string.developer_not_published
                    } else {
                        R.string.retained_key_packages_not_published_help
                    },
                ),
            )
        }
    }
    itemsIndexed(
        presentation.otherPublished,
        key = { index, entry -> "published-${entry.record.eventIdHex}:$index" },
    ) { _, entry ->
        val kind =
            if (presentation.hasCurrentSlots) {
                presentation.kindFor(entry.record.eventIdHex, entry.record.keyPackageId)
            } else {
                null
            }
        PublishedKeyPackage(
            kp = entry.record,
            actionsEnabled = state.packageActionsEnabled,
            localState = entry.localState,
            kind = kind,
            onDelete = { onDelete(entry.record) },
        )
    }
    item {
        KeyPackageRelayHistory(
            events = relayEvents,
            kindForEvent = if (presentation.hasCurrentSlots) presentation::kindForRelayEvent else null,
            isCurrentEvent = presentation::isCurrentRelayEvent,
        )
    }
    retainedKeyPackageItems(state, presentation)
}

/** Emits retained local-only key package material below relay history. */
private fun LazyListScope.retainedKeyPackageItems(
    state: KeyPackagesState,
    presentation: KeyPackagesPresentation,
) {
    item { SettingsSection(stringResource(R.string.developer_retained)) }
    val packagesResolved =
        KeyPackagesSection.Empty in state.sections ||
            KeyPackagesSection.PackageList in state.sections
    if (presentation.retained.isEmpty() && !state.showLoadingIndicator && packagesResolved) {
        item { SettingsExplainer(stringResource(R.string.developer_no_retained)) }
    }
    itemsIndexed(
        presentation.retained,
        key = { index, entry -> "local-${entry.record.keyPackageId}:$index" },
    ) { _, entry ->
        RetainedKeyPackage(entry.record, entry.localState)
    }
    item { SettingsExplainer(stringResource(R.string.developer_retained_help)) }
}

/** Displays one active KeyPackage slot on this device with ciphersuite, publication state, and copyable IDs. */
@Composable
internal fun CurrentKeyPackageSlotCard(
    slot: KeyPackageCurrentSlot,
    actionsEnabled: Boolean = true,
    onDelete: (AccountKeyPackageFfi) -> Unit = {},
) {
    val statusText = stringResource(slotStatusLabelRes(slot))
    val deleteLabel = stringResource(R.string.delete_key_package)
    val statusColor =
        when {
            slot.replacementPending -> MaterialTheme.colorScheme.primary
            slot.published -> MaterialTheme.statusColors.success
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val slotTag = "key_packages.slot.${String.format(Locale.US, "%04x", slot.ciphersuite.toInt())}"
    val deletableRecord = slot.matchedEntry?.record?.takeIf { it.isRelayDeletionTarget() }
    SettingsGroup(modifier = Modifier.testTag(slotTag)) {
        row("header") { context ->
            SettingsGroupPanel(context) {
                SettingsRichRow(
                    headlineContent = { KeyPackageKindBadge(slot.kind) },
                    supportingContent = {
                        Text(
                            text = ciphersuiteSummary(slot.ciphersuite),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = statusColor,
                            )
                            if (deletableRecord != null) {
                                KeyPackageSlotOverflowMenu(
                                    moreTag = "$slotTag.more",
                                    targetEventId = deletableRecord.eventIdHex,
                                    deleteLabel = deleteLabel,
                                    actionsEnabled = actionsEnabled,
                                    onDelete = { onDelete(deletableRecord) },
                                )
                            }
                        }
                    },
                )
            }
        }
        slotMetadataRows(slot)
        slotProvenanceRows(slot)
    }
}

/** Keeps validated slot deletion reachable in a compact overflow menu instead of an inline danger row. */
@Composable
private fun KeyPackageSlotOverflowMenu(
    moreTag: String,
    targetEventId: String,
    deleteLabel: String,
    actionsEnabled: Boolean,
    onDelete: () -> Unit,
) {
    var expanded by remember(targetEventId) { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            enabled = actionsEnabled,
            modifier = Modifier.testTag(moreTag),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert),
                contentDescription = stringResource(R.string.more_options),
            )
        }
        WhiteNoiseDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            items =
                listOf(
                    WhiteNoiseMenuItem(
                        label = stringResource(R.string.developer_delete_package),
                        onClick = onDelete,
                        icon = R.drawable.ic_delete,
                        enabled = actionsEnabled,
                        destructive = true,
                        modifier = Modifier.semantics { contentDescription = deleteLabel },
                    ),
                ),
        )
    }
}

/** Emits copyable slot d-tag, event ID, and quantum-safe key hash rows. */
private fun SettingsGroupScope.slotMetadataRows(slot: KeyPackageCurrentSlot) {
    slot.slotIdHex?.let { slotId ->
        row("d_tag") { context ->
            KeyPackageCopyValue(
                context = context,
                title = stringResource(R.string.key_package_d_tag),
                value = slotId,
                icon = R.drawable.ic_fingerprint,
                explanation = stringResource(R.string.explanation_relays_key_package_id),
            )
        }
    }
    slot.eventIdHex?.let { eventId ->
        row("event") { context ->
            KeyPackageCopyValue(
                context = context,
                title = stringResource(R.string.event),
                value = eventId,
                icon = R.drawable.ic_data_object,
                explanation = stringResource(R.string.explanation_relays_key_package_event),
            )
        }
    }
    slot.accountPqKeyHashHex?.let { pqHash ->
        row("pq_key") { context ->
            KeyPackageCopyValue(
                context = context,
                title = stringResource(R.string.key_package_quantum_safe_key),
                value = pqHash,
                icon = R.drawable.ic_verified_user,
                explanation = stringResource(R.string.explanation_relays_key_package_quantum_safe_key),
            )
        }
    }
    slotPublishedAndRelayRows(slot)
}

/** Emits publication timestamp, byte size, and seen-on relays rows for a slot. */
private fun SettingsGroupScope.slotPublishedAndRelayRows(slot: KeyPackageCurrentSlot) {
    slot.publishedAt?.let { publishedAt ->
        row("published_at") { context ->
            SettingsValue(
                context = context,
                title = stringResource(R.string.published),
                value =
                    formatPublishedAt(
                        publishedAt,
                        stringResource(R.string.unknown_publish_time),
                        LocalConfiguration.current.locales[0],
                        currentDateTimeDisplay(),
                    ),
                leading = { SettingsLeadingIcon(R.drawable.ic_calendar_month) },
            )
        }
    }
    slot.keyPackageBytes?.let { bytes ->
        row("size") { context ->
            SettingsValue(
                context = context,
                title = stringResource(R.string.size),
                value = byteCountText(bytes.toLong()),
                leading = { SettingsLeadingIcon(R.drawable.ic_settings_hard_drive) },
            )
        }
    }
    if (slot.sourceRelays.isNotEmpty()) {
        row("relays") { context ->
            SettingsValue(
                context = context,
                title = stringResource(R.string.developer_seen_on),
                value = slot.sourceRelays.joinToString("\n"),
                leading = { SettingsLeadingIcon(R.drawable.ic_settings_cell_tower) },
                explanation = stringResource(R.string.explanation_relays_key_package_seen_on),
            )
        }
    }
}

/** Preserves copyable Ref and durable local-state provenance on matched slots. */
private fun SettingsGroupScope.slotProvenanceRows(slot: KeyPackageCurrentSlot) {
    val entry = slot.matchedEntry ?: return
    val record = entry.record
    if (record.keyPackageRefHex.isNotBlank()) {
        row("ref") { context ->
            KeyPackageCopyValue(
                context = context,
                title = stringResource(R.string.ref),
                value = record.keyPackageRefHex,
                icon = R.drawable.ic_link,
                explanation = stringResource(R.string.explanation_relays_key_package_ref),
            )
        }
    }
    row("local_state") { context ->
        SettingsValue(
            context = context,
            title = stringResource(R.string.key_package_local_state),
            value = stringResource(entry.localState.labelResource()),
            leading = { SettingsLeadingIcon(R.drawable.ic_lock) },
            explanation = stringResource(R.string.explanation_relays_key_package_local_state),
        )
    }
}
