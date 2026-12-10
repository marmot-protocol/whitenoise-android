@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

internal const val AGENT_COMMAND_SUGGESTIONS_TEST_TAG = "composer.agent_commands"

/** About five two-line rows, the most the mention picker shows; longer lists scroll. */
private val AgentCommandListMaxHeight = 320.dp

private val AgentCommandHeaderPadding =
    PaddingValues(start = Dimens.spaceLg, top = WhiteNoiseSpacing.Related, end = Dimens.spaceLg)

/**
 * The agents' slash commands that match the draft's leading `/word`, as a sibling surface above the composer like
 * [MentionPicker]. Each row shows `/name`, its hint and its description. With [grouped], the rows sit under their
 * agent's name.
 */
@Composable
internal fun AgentCommandSuggestions(
    sets: List<AgentCommandSet>,
    grouped: Boolean,
    onPick: (AgentCommandSet, AgentSessionCommand) -> Unit,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = rememberSystemAnimationsEnabled()
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .composerSuggestionFilterSize(motionEnabled)
                .testTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = amoledOutlineBorder(),
    ) {
        // A changed result set starts at the first match.
        key(sets.map { set -> set.agentPubkeyHex to set.commands.map { it.name } }) {
            Column(Modifier.heightIn(max = AgentCommandListMaxHeight).fadingVerticalScroll(rememberScrollState())) {
                sets.forEach { set ->
                    if (grouped) SectionHeader(set.agentName, contentPadding = AgentCommandHeaderPadding)
                    set.commands.forEach { command -> AgentCommandRow(command) { onPick(set, command) } }
                }
            }
        }
    }
}

/** One command: `/name` and its hint on the first line, the agent's description beneath. */
@Composable
private fun AgentCommandRow(
    command: AgentSessionCommand,
    onPick: () -> Unit,
) {
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant
    // Commands are typed left to right, so they stay in that order in a right-to-left layout.
    val headline =
        buildAnnotatedString {
            append(LEFT_TO_RIGHT_ISOLATE)
            append("/${command.name}")
            if (command.hint.isNotBlank()) {
                append(" ")
                withStyle(SpanStyle(color = hintColor)) { append(command.hint) }
            }
            append(POP_DIRECTIONAL_ISOLATE)
        }
    ListItem(
        headlineContent = { Text(headline, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent =
            command.description?.takeIf { it.isNotBlank() }?.let { description ->
                { Text(description, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            },
        modifier =
            Modifier
                .testTag("composer.agent_command.${command.name}")
                .clickable(onClickLabel = stringResource(R.string.agent_command_insert)) { onPick() },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

private const val LEFT_TO_RIGHT_ISOLATE = "\u2066"
private const val POP_DIRECTIONAL_ISOLATE = "\u2069"
