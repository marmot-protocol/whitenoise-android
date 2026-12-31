package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R

/** The line under an agent's name. It wraps rather than cut off a model or version beside the row's buttons. */
@Composable
internal fun AgentSelectorSubtitleLine(
    entry: AgentSelectorEntry,
    line: AgentOptionText,
) {
    Text(
        line.shown,
        style = agentSubtitleStyle,
        color =
            if (entry.status == AgentStatus.WaitingForYou) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        textAlign = LocalLayoutDirection.current.leadingTextAlign,
        maxLines = AGENT_SUBTITLE_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.speakingExactValue(line.shown, line.exact),
    )
}

private val agentSubtitleStyle: TextStyle
    @Composable get() = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content)

/**
 * Room under an agent's name for each line [agentSelectorSubtitle] can show for its current label and model, whatever
 * the agent does and however a Stop goes. [subtitle] is the line shown now. With [lateRestriction] a working agent's
 * line also has room for a prompt restriction that comes after what Stop says while the menu is open.
 */
@Composable
internal fun Modifier.roomForSubtitles(
    entry: AgentSelectorEntry,
    subtitle: AgentOptionText?,
    includeModel: Boolean,
    includeLabel: Boolean = true,
    lateRestriction: Boolean = false,
): Modifier {
    val stop = entry.stop ?: AgentItemActions(agentName = entry.name, enabled = false)
    val lines =
        AgentStatus.entries.flatMap { status ->
            listOf(null, stop).mapNotNull {
                val possible = entry.copy(status = status, stop = it, loading = false)
                agentSelectorSubtitle(possible, includeModel, includeLabel)?.shown
            }
        }
    val stopLines = stopStatusTexts()
    val restriction = stringResource(R.string.agent_prompt_nobody, entry.name)
    val restricted = stopLines.takeIf { lateRestriction && entry.stop != null }.orEmpty().map { "$it · $restriction" }
    val possible = (lines + stopLines + restricted).distinct()
    return roomForLines(subtitle?.shown, possible, agentSubtitleStyle, AGENT_SUBTITLE_MAX_LINES)
}

/**
 * Concise subtitle combining optional install label, status (or Loading), and the agent's model when [includeModel]
 * asks for it, with the model's exact id for TalkBack. An agent that has been read and named no model says so instead
 * of leaving it out. A pending or unanswered Stop replaces the whole line. Beside a Stop only TalkBack still says that
 * the agent is working, which leaves the short line to the model and its version.
 */
@Composable
internal fun agentSelectorSubtitle(
    entry: AgentSelectorEntry,
    includeModel: Boolean,
    includeLabel: Boolean = true,
): AgentOptionText? {
    entry.stop?.stopStatusText()?.let { return AgentOptionText(it) }
    val labelText = entry.label?.takeIf { includeLabel && it.isNotBlank() }
    val statusText =
        (entry.status?.selectorLabel ?: R.string.agent_selector_loading.takeIf { entry.loading })
            ?.let { stringResource(it) }
    val modelText =
        when {
            !includeModel -> null
            entry.modelValue == null && !entry.loading -> stringResource(R.string.agent_selector_model_not_reported)
            else -> entry.modelValue
        }
    val stopSaysWorking =
        entry.stop != null && entry.status == AgentStatus.Working && modelText != null
    val parts = listOfNotNull(labelText, statusText.takeUnless { stopSaysWorking }, modelText)
    val spoken = listOfNotNull(statusText.takeIf { stopSaysWorking }, entry.modelId.takeIf { includeModel })
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let {
        AgentOptionText(it, spoken.takeIf(List<String>::isNotEmpty)?.joinToString(", "))
    }
}

/** Wrapped lines follow the row, not their own words: a model name reads left to right in every language. */
private val LayoutDirection.leadingTextAlign: TextAlign
    get() = if (this == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left

/** Enough lines for "No response yet. Try again." beside the buttons at double font scale. */
private const val AGENT_SUBTITLE_MAX_LINES = 4
