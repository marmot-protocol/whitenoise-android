@file:Suppress("FunctionNaming") // Compose functions use framework naming.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Exact endpoint selections, not independent raw-tag occurrences or inferred relay health. */
@Suppress("LongMethod") // One endpoint list owns its transient remove/undo controls.
@Composable
internal fun SetupRelayEditorRows(
    editor: SetupEditor,
    fields: SetupEditorFields,
    busy: Boolean,
    findings: List<OnboardingFindingFfi> = emptyList(),
) {
    val current = fields.current(editor)
    val endpoints =
        (
            trimmedRelayLines(current.originalReads) + trimmedRelayLines(current.originalWrites) +
                trimmedRelayLines(current.reads) + trimmedRelayLines(current.writes)
        ).distinct()
    val labels = setupRelayDisplayLabels(endpoints)
    var undo by remember(fields) { mutableStateOf<RelayRemovalUndo?>(null) }
    endpoints.forEachIndexed { index, endpoint ->
        val reads = trimmedRelayLines(current.reads)
        val writes = trimmedRelayLines(current.writes)
        val selected = endpoint in reads || endpoint in writes
        if (selected) {
            val displayLabel = labels.getValue(endpoint)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        displayLabel,
                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                    )
                    Text(
                        stringResource(
                            when {
                                editor.step == OnboardingStepFfi.INBOX_RELAYS -> R.string.setup_repair_inbox
                                endpoint in reads && endpoint in writes -> R.string.setup_review_role_both
                                endpoint in writes -> R.string.setup_review_role_write
                                else -> R.string.setup_review_role_read
                            },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    findings.filter { it.endpoint == endpoint }.distinct().forEach {
                        SetupFindingEvidence(it)
                        Text(stringResource(setupFindingTitle(it.issue)), style = MaterialTheme.typography.bodySmall)
                    }
                }
                val removeLabel = stringResource(R.string.remove_named_relay, displayLabel)
                IconButton(
                    onClick = {
                        val before = fields.current(editor)
                        val after = before.withoutRelayEndpoint(endpoint)
                        fields.reads.setTextAndPlaceCursorAtEnd(after.reads)
                        fields.writes.setTextAndPlaceCursorAtEnd(after.writes)
                        undo = RelayRemovalUndo(before.reads, before.writes, after.reads, after.writes)
                    },
                    enabled = !busy && editor.canEditRelayDeclaration,
                    modifier =
                        Modifier
                            .size(48.dp)
                            .explainOnLongPress(removeLabel, R.string.explanation_account_setup_remove_relay)
                            .testTag("setup.relay.remove.$index"),
                ) {
                    Icon(painterResource(R.drawable.ic_delete), removeLabel)
                }
            }
        }
    }
    val saved = undo
    if (saved != null && saved.afterReads == current.reads && saved.afterWrites == current.writes) {
        TextButton(
            onClick = {
                fields.reads.setTextAndPlaceCursorAtEnd(saved.beforeReads)
                fields.writes.setTextAndPlaceCursorAtEnd(saved.beforeWrites)
                undo = null
            },
            enabled = !busy,
            modifier =
                Modifier
                    .testTag("setup.relay.undo")
                    .explainOnLongPress(R.string.setup_undo_removal, R.string.explanation_relays_setup_undo),
        ) {
            Text(stringResource(R.string.setup_undo_removal))
        }
    }
}

/** Exact pre-removal text restores duplicate addresses, order, and whitespace on Undo. */
private data class RelayRemovalUndo(
    val beforeReads: String,
    val beforeWrites: String,
    val afterReads: String,
    val afterWrites: String,
)

/** Removes every line matching the selected trimmed address in both roles; other draft text and Undo stay raw. */
internal fun SetupEditor.withoutRelayEndpoint(endpoint: String): SetupEditor =
    copy(
        reads = reads.lines().filterNot { it.trim() == endpoint }.joinToString("\n"),
        writes = writes.lines().filterNot { it.trim() == endpoint }.joinToString("\n"),
    )

/** Maps each draft endpoint to a unique label, falling back to raw addresses until no two rows collide. */
internal fun setupRelayDisplayLabels(endpoints: List<String>): Map<String, String> {
    val labels = endpoints.associateWith(::setupRelayDisplayName).toMutableMap()
    while (true) {
        val counts = labels.values.groupingBy { it }.eachCount()
        val colliding = labels.filter { (endpoint, label) -> counts.getValue(label) > 1 && label != endpoint }
        if (colliding.isEmpty()) return labels
        colliding.keys.forEach { endpoint -> labels[endpoint] = endpoint }
    }
}

/** Splits a multiline relay editor field into trimmed non-blank endpoint lines. */
private fun trimmedRelayLines(raw: String): List<String> = raw.lines().map(String::trim).filter(String::isNotBlank)

/** Grouped relay-repair row combining separate read/write tag entries for the same disposition and endpoint. */
internal data class GroupedRelayChange(
    val disposition: OnboardingRelayTagDispositionFfi,
    val endpoint: String?,
    val roles: Set<OnboardingRelayTagRoleFfi>,
    val removalReasons: List<OnboardingRelayRemovalReasonFfi>,
)

/**
 * Collapses duplicate `(disposition, endpoint)` relay tag changes into one review row while preserving first-seen
 * order and keeping opaque entries (`endpoint == null`) distinct.
 */
internal fun groupRelayChanges(changes: List<OnboardingRelayTagChangeFfi>): List<GroupedRelayChange> {
    val grouped = mutableListOf<GroupedRelayChange>()
    val indexByKey = mutableMapOf<Pair<OnboardingRelayTagDispositionFfi, String>, Int>()
    changes.forEach { change ->
        val endpoint = change.endpoint
        if (endpoint == null) {
            grouped +=
                GroupedRelayChange(
                    disposition = change.disposition,
                    endpoint = null,
                    roles = linkedSetOf(change.role),
                    removalReasons = listOf(change.removalReason),
                )
        } else {
            val key = change.disposition to endpoint
            val existingIndex = indexByKey[key]
            if (existingIndex == null) {
                indexByKey[key] = grouped.size
                grouped +=
                    GroupedRelayChange(
                        disposition = change.disposition,
                        endpoint = endpoint,
                        roles = linkedSetOf(change.role),
                        removalReasons = listOf(change.removalReason),
                    )
            } else {
                val existing = grouped[existingIndex]
                grouped[existingIndex] =
                    existing.copy(
                        roles = existing.roles + change.role,
                        removalReasons = (existing.removalReasons + change.removalReason).distinct(),
                    )
            }
        }
    }
    return grouped
}
