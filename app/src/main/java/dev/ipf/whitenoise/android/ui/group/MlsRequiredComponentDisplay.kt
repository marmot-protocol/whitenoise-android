@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.DiagnosticRow
import dev.ipf.whitenoise.android.ui.theme.Dimens
import java.util.Locale

internal const val MLS_REQUIRED_COMPONENTS_TAG = "group_info.mls_required_components"

/** Human-readable entry for one MLS required app component ID. */
internal data class MlsRequiredComponentDisplay(
    val id: UShort,
    val name: String,
    val hexId: String,
)

private val KNOWN_MLS_COMPONENT_NAMES: Map<UShort, String> =
    mapOf(
        0x0001u.toUShort() to "App Components",
        0x0002u.toUShort() to "Safe AAD",
        0x8001u.toUShort() to "Group Profile",
        0x8002u.toUShort() to "Blossom Image",
        0x8003u.toUShort() to "Admin Policy",
        0x8004u.toUShort() to "Nostr Routing",
        0x8005u.toUShort() to "Message Retention",
        0x8006u.toUShort() to "Agent Text Stream (QUIC)",
        0x8007u.toUShort() to "Group Avatar URL",
        0x8008u.toUShort() to "Encrypted Media v1",
        0x8009u.toUShort() to "Identity Proof v2",
        0x800bu.toUShort() to "Encrypted Media v2",
        0x800cu.toUShort() to "Group Lifecycle",
        0x800du.toUShort() to "Account Devices",
        0x800eu.toUShort() to "Device Roster",
        0x800fu.toUShort() to "Device Tag",
        0x8010u.toUShort() to "Group ReInit",
        0x8011u.toUShort() to "Identity Proof v3 (PQ)",
        0x8013u.toUShort() to "Leaf Instance",
        0x8014u.toUShort() to "Welcome Wrap Key (PQ)",
        0xf2e1u.toUShort() to "Ratchet Tree Reference",
        0xf2e3u.toUShort() to "Push Notifications v2",
        0xf2f1u.toUShort() to "Legacy Identity Proof",
    )

/** Formats one MLS required app component ID as a readable name plus canonical lowercase hex ID. */
internal fun formatMlsRequiredComponent(
    id: UShort,
    unknownLabel: String,
): MlsRequiredComponentDisplay =
    MlsRequiredComponentDisplay(
        id = id,
        name = KNOWN_MLS_COMPONENT_NAMES[id] ?: unknownLabel,
        hexId = String.format(Locale.US, "0x%04x", id.toInt()),
    )

/** Explains MLS required components, then lists them as readable names paired with monospaced hex IDs. */
@Composable
internal fun MlsRequiredComponentsSection(
    componentIds: List<UShort>,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.required_components)
    if (componentIds.isEmpty()) {
        DiagnosticRow(label, "—")
        return
    }
    val unknownLabel = stringResource(R.string.mls_component_unknown)
    Column(
        modifier = modifier.fillMaxWidth().testTag(MLS_REQUIRED_COMPONENTS_TAG),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.required_components_detail),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        componentIds.forEach { componentId ->
            val entry = formatMlsRequiredComponent(componentId, unknownLabel)
            Row(
                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = entry.hexId,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
