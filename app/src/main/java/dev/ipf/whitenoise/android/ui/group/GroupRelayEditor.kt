@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.RelayProbeFfi
import dev.ipf.marmotkit.RelayProbeStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsRowDefaults
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/**
 * What an admin's relay editor needs from the details screen. [enabled] is false while another group change runs;
 * [saving] while this one does. [probe] asks MDK to test candidate relays; [onSave] proposes the complete list and
 * calls `onSaved` once MDK committed it (a failure keeps the draft open).
 */
internal class GroupRelayEditorHooks(
    val enabled: Boolean,
    val saving: Boolean,
    val probe: suspend (List<String>) -> List<RelayProbeFfi>?,
    val onSave: (relays: List<String>, onSaved: () -> Unit) -> Unit,
)

/** The draft's relays, each with a remove action that stays disabled while it is the last one. */
@Composable
internal fun GroupRelayDraftRows(
    draft: GroupRelayDraft,
    enabled: Boolean,
    onRemove: (String) -> Unit,
) {
    SettingsGroup(
        modifier = Modifier.testTag(GROUP_RELAYS_DRAFT_TAG),
        destination = "relays",
        surface = "group-relays-edit",
    ) {
        draft.relays.forEachIndexed { index, url ->
            row(url) { context ->
                SettingsGroupPanel(context, Modifier.testTag("$GROUP_RELAYS_DRAFT_ROW_TAG_PREFIX$url")) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = WhiteNoiseSpacing.FormField, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SettingsLeadingIcon(
                            R.drawable.ic_dns,
                            Modifier.padding(end = SettingsRowDefaults.LeadingContentGap),
                        )
                        Text(
                            url,
                            modifier = Modifier.weight(1f).padding(vertical = WhiteNoiseSpacing.Related + 4.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                        val removeLabel = stringResource(R.string.group_relays_remove, index + 1)
                        IconButton(
                            onClick = { onRemove(url) },
                            enabled = enabled && draft.canRemove(),
                            modifier = Modifier.testTag("$GROUP_RELAYS_REMOVE_TAG_PREFIX$url"),
                        ) {
                            Icon(painterResource(R.drawable.ic_close), contentDescription = removeLabel)
                        }
                    }
                }
            }
        }
    }
}

/** The address field: adds a canonical secure relay to the draft, or explains why it cannot. */
@Composable
internal fun GroupRelayAddField(
    draft: GroupRelayDraft,
    enabled: Boolean,
    onDraftChange: (GroupRelayDraft) -> Unit,
) {
    val value = rememberTextFieldState()
    var error by remember { mutableStateOf<Int?>(null) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseTextField(
            state = value,
            modifier = Modifier.fillMaxWidth().testTag(GROUP_RELAYS_ADD_FIELD_TAG),
            enabled = enabled,
            label = { Text(stringResource(R.string.relay_url)) },
            placeholder = { Text("wss://relay.example.com") },
            errorMessage = error?.let { stringResource(it) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        WhiteNoiseOutlinedButton(
            onClick = {
                when (val result = draft.add(value.text.toString())) {
                    is GroupRelayAddResult.Added -> {
                        error = null
                        value.clearText()
                        onDraftChange(result.draft)
                    }
                    GroupRelayAddResult.Invalid -> error = R.string.group_relays_error_invalid
                    GroupRelayAddResult.Duplicate -> error = R.string.group_relays_error_duplicate
                    GroupRelayAddResult.Full -> error = R.string.group_relays_error_full
                }
            },
            modifier = Modifier.fillMaxWidth().testTag(GROUP_RELAYS_ADD_TAG),
            enabled = enabled && value.text.isNotBlank(),
        ) { Text(stringResource(R.string.add_relay)) }
    }
}

/**
 * The pinned actions: Edit while viewing; Cancel and Save while editing. Save probes the added relays through MDK,
 * then asks for confirmation with the exact additions and removals before anything is committed.
 */
@Composable
internal fun GroupRelayEditBar(
    committed: List<String>,
    draft: GroupRelayDraft?,
    hooks: GroupRelayEditorHooks,
    onDraftChange: (GroupRelayDraft?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<GroupRelaySaveReview?>(null) }
    SettingsBottomAction(color = MaterialTheme.colorScheme.surfaceContainerLow, elevated = false) {
        if (draft == null) {
            WhiteNoiseButton(
                onClick = { onDraftChange(groupRelayDraftOf(committed)) },
                modifier = Modifier.fillMaxWidth().testTag(GROUP_RELAYS_EDIT_TAG),
                enabled = hooks.enabled,
            ) { Text(stringResource(R.string.group_relays_edit)) }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                WhiteNoiseOutlinedButton(
                    onClick = { onDraftChange(null) },
                    modifier = Modifier.weight(1f).testTag(GROUP_RELAYS_CANCEL_TAG),
                    enabled = !hooks.saving && !checking,
                ) { Text(stringResource(R.string.cancel)) }
                WhiteNoiseButton(
                    onClick = {
                        val diff = draft.diffFrom(committed)
                        checking = true
                        scope.launch {
                            val probes = if (diff.added.isEmpty()) emptyList() else hooks.probe(diff.added)
                            checking = false
                            review = GroupRelaySaveReview(draft.relays, diff, probes)
                        }
                    },
                    modifier = Modifier.weight(1f).testTag(GROUP_RELAYS_SAVE_TAG),
                    enabled = hooks.enabled && draft.canSave(committed),
                    loading = checking || hooks.saving,
                    loadingLabel = stringResource(R.string.group_relays_checking),
                ) { Text(stringResource(R.string.save)) }
            }
        }
    }
    review?.let { pending ->
        GroupRelaySaveDialog(
            review = pending,
            onConfirm = {
                review = null
                hooks.onSave(pending.relays) { onDraftChange(null) }
            },
            onDismiss = { review = null },
        )
    }
}

/** What the confirmation shows: the list to commit, the change it makes and how the added relays answered. */
internal data class GroupRelaySaveReview(
    val relays: List<String>,
    val diff: GroupRelayDiff,
    /** Null when the probe could not run; MDK's commit is then the only check. */
    val probes: List<RelayProbeFfi>?,
)

/** Lists additions, removals and probe cautions; a relay MDK refuses or that never answered blocks the save. */
@Composable
private fun GroupRelaySaveDialog(
    review: GroupRelaySaveReview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val blocking = review.probes?.let { blockingProbes(review.diff, it) }.orEmpty()
    val cautions =
        review.probes
            .orEmpty()
            .filter { it.status == RelayProbeStatusFfi.RESTRICTED && it.relay in review.diff.added }
    ConfirmDialog(
        title = stringResource(R.string.group_relays_confirm_title),
        message = stringResource(R.string.group_relays_confirm_message),
        confirmLabel = stringResource(R.string.save),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = blocking.isEmpty(),
        modifier = Modifier.testTag(GROUP_RELAYS_CONFIRM_TAG),
        identity = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                review.diff.added.forEach { DiffLine(stringResource(R.string.group_relays_confirm_added, it)) }
                review.diff.removed.forEach { DiffLine(stringResource(R.string.group_relays_confirm_removed, it)) }
                if (review.probes == null) DiffLine(stringResource(R.string.group_relays_probe_unavailable))
                blocking.forEach { ProbeLine(it, error = true) }
                cautions.forEach { ProbeLine(it) }
            }
        },
    )
}

/** One added relay's probe answer, with MDK's untranslated reason underneath when the message does not explain it. */
@Composable
private fun ProbeLine(
    probe: RelayProbeFfi,
    error: Boolean = false,
) {
    DiffLine(stringResource(probeMessageRes(probe), probe.relay), error = error)
    probeReason(probe)?.let { reason ->
        Text(
            stringResource(R.string.group_relays_probe_detail, reason),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("$GROUP_RELAYS_PROBE_DETAIL_TAG_PREFIX${probe.relay}"),
        )
    }
}

/**
 * MDK's short technical reason for a probe answer, such as a timeout, so a failed check explains itself. None for a
 * relay that answered, or one whose publishing-limits warning already says why.
 */
internal fun probeReason(probe: RelayProbeFfi): String? =
    probe.detail
        ?.trim()
        ?.takeIf { it.isNotEmpty() && probe.status != RelayProbeStatusFfi.REACHABLE && !probe.limitsPublishing() }

@Composable
private fun DiffLine(
    text: String,
    error: Boolean = false,
) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * The message for one probe answer. A relay that advertises publishing limits gets its own warning: group messages are
 * signed by one-time keys, which such a relay will likely refuse even though it answers reads.
 */
internal fun probeMessageRes(probe: RelayProbeFfi): Int =
    when (probe.status) {
        RelayProbeStatusFfi.REACHABLE -> R.string.group_relays_probe_reachable
        RelayProbeStatusFfi.RESTRICTED ->
            if (probe.limitsPublishing()) R.string.group_relays_probe_write_limited else R.string.group_relays_probe_restricted
        RelayProbeStatusFfi.UNREACHABLE -> R.string.group_relays_probe_unreachable
        RelayProbeStatusFfi.REFUSED -> R.string.group_relays_probe_refused
    }

/** Whether the relay's NIP-11 document says only some publishers may post there. */
internal fun RelayProbeFfi.limitsPublishing(): Boolean = authRequired || paymentRequired || restrictedWrites

internal const val GROUP_RELAYS_EDIT_TAG = "group_relays.edit"
internal const val GROUP_RELAYS_SAVE_TAG = "group_relays.save"
internal const val GROUP_RELAYS_CANCEL_TAG = "group_relays.cancel"
internal const val GROUP_RELAYS_DRAFT_TAG = "group_relays.draft"
internal const val GROUP_RELAYS_DRAFT_ROW_TAG_PREFIX = "group_relays.draft_row."
internal const val GROUP_RELAYS_REMOVE_TAG_PREFIX = "group_relays.remove."
internal const val GROUP_RELAYS_ADD_FIELD_TAG = "group_relays.add_field"
internal const val GROUP_RELAYS_ADD_TAG = "group_relays.add"
internal const val GROUP_RELAYS_CONFIRM_TAG = "group_relays.confirm"
internal const val GROUP_RELAYS_PROBE_DETAIL_TAG_PREFIX = "group_relays.probe_detail."
