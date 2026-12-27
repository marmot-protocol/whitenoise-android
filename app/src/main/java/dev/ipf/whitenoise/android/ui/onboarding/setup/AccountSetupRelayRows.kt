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
            current.originalReads.trimmedLines() + current.originalWrites.trimmedLines() +
                current.reads.trimmedLines() + current.writes.trimmedLines()
        ).distinct()
    val displayLabels = resolveDisplayEndpoints(endpoints)
    var undo by remember(fields) { mutableStateOf<RelayRemovalUndo?>(null) }
    endpoints.forEachIndexed { index, endpoint ->
        val reads = current.reads.trimmedLines()
        val writes = current.writes.trimmedLines()
        val selected = endpoint in reads || endpoint in writes
        if (selected) {
            val displayLabel = displayLabels.getValue(endpoint)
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
                    findings.filter { it.endpoint == endpoint }.distinctBy { it.issue }.forEach {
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

private fun String.trimmedLines(): List<String> = lines().map(String::trim).filter(String::isNotBlank)

/** Maps each endpoint to its stripped display text, keeping the full address when stripped labels collide. */
private fun resolveDisplayEndpoints(endpoints: List<String>): Map<String, String> {
    val colliding =
        endpoints
            .groupingBy(::displayRelayEndpoint)
            .eachCount()
            .filterValues { it > 1 }
            .keys
    return endpoints.associateWith { endpoint ->
        displayRelayEndpoint(endpoint).let { if (it in colliding) endpoint else it }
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
