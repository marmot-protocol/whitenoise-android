package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * An agent harness the setup prompt works with. [name] is a product name and stays untranslated; [iconRes] is the
 * project's own one-colour mark, or a neutral monogram where no clean official vector exists.
 */
internal data class AgentHarness(
    val id: String,
    val name: String,
    @DrawableRes val iconRes: Int,
)

/** The harnesses the Marmot Agents installation guide supports, in the order the screen lists them. */
internal val agentHarnesses =
    listOf(
        AgentHarness("claude", "Claude Code", R.drawable.ic_agent_lab_claude),
        AgentHarness("codex", "Codex", R.drawable.ic_agent_lab_openai),
        AgentHarness("cursor", "Cursor", R.drawable.ic_harness_cursor),
        AgentHarness("opencode", "OpenCode", R.drawable.ic_harness_opencode),
        AgentHarness("hermes", "Hermes", R.drawable.ic_harness_hermes),
        AgentHarness("openclaw", "OpenClaw", R.drawable.ic_harness_openclaw),
        AgentHarness("goose", "Goose", R.drawable.ic_harness_goose),
        AgentHarness("pi", "Pi", R.drawable.ic_harness_pi),
        AgentHarness("antigravity", "Antigravity", R.drawable.ic_harness_antigravity),
    )

/** The harness's display name for an agent-reported [id], or null when the app does not know it. */
internal fun agentHarnessName(id: String): String? =
    agentHarnesses.firstOrNull { it.id.equals(id, ignoreCase = true) }?.name

/**
 * One quiet, read-only surface listing every harness by mark and name. Nothing in it is clickable: the names are
 * information, not choices, since the one setup prompt serves them all. A cell is as wide as the longest word in
 * any name at the current text size, so names wrap only between words and the grid drops to fewer columns as the
 * font grows. The grid follows the layout direction.
 */
@Suppress("FunctionNaming")
@Composable
internal fun AgentHarnessGrid(modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val widestWord =
        remember(measurer, style) {
            agentHarnesses.flatMap { it.name.split(' ') }.maxOf { measurer.measure(it, style).size.width }
        }
    SettingsPanel(modifier = modifier.testTag("ai_agents.works_with")) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.FormField)) {
            val density = LocalDensity.current
            val columns =
                harnessColumns(
                    availablePx = constraints.maxWidth,
                    cellPx = maxOf(widestWord, with(density) { HarnessCellMinWidth.roundToPx() }) + CELL_CUSHION_PX,
                    spacingPx = with(density) { WhiteNoiseSpacing.Related.roundToPx() },
                )
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField)) {
                agentHarnesses.chunked(columns).forEach { rowHarnesses ->
                    Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                        rowHarnesses.forEach { harness ->
                            AgentHarnessCell(harness, Modifier.weight(1f))
                        }
                        repeat(columns - rowHarnesses.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/**
 * The most columns, up to [MAX_COLUMNS], whose cells are each at least [cellPx] wide once [spacingPx] gaps are taken
 * out of [availablePx]. Whole pixels match how the row divides its width, so a fractional density cannot leave a
 * cell a pixel too narrow and wrap a name mid-word.
 */
internal fun harnessColumns(
    availablePx: Int,
    cellPx: Int,
    spacingPx: Int,
): Int = (MAX_COLUMNS downTo 2).firstOrNull { (availablePx - spacingPx * (it - 1)) / it >= cellPx } ?: 1

/** A harness mark over its name, read by TalkBack as one item. The mark is decorative; the name is what it reads. */
@Suppress("FunctionNaming")
@Composable
private fun AgentHarnessCell(
    harness: AgentHarness,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {}.testTag("ai_agents.works_with.${harness.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        // Every mark takes the content colour so the list stays monochrome and readable in either theme.
        Icon(
            painter = painterResource(harness.iconRes),
            contentDescription = null,
            modifier = Modifier.size(HarnessMarkSize),
            tint = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = harness.name,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
        )
    }
}

private val HarnessMarkSize = 28.dp
private val HarnessCellMinWidth = 88.dp
private const val MAX_COLUMNS = 3

// Absorbs the row's rounding when it splits leftover pixels between weighted cells.
private const val CELL_CUSHION_PX = 2
