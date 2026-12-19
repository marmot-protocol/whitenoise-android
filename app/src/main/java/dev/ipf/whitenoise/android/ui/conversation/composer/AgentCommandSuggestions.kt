@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
import dev.ipf.whitenoise.android.core.agent.AgentCommandComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

internal const val AGENT_COMMAND_SUGGESTIONS_TEST_TAG = "composer.agent_commands"
internal const val MAX_VISIBLE_AGENT_COMMAND_ROWS = 64

/** About five two-line rows, the most the mention picker shows; longer lists scroll. */
private val AgentCommandListMaxHeight = 320.dp

private val AgentCommandHeaderPadding =
    PaddingValues(start = Dimens.spaceLg, top = WhiteNoiseSpacing.Related, end = Dimens.spaceLg)

/**
 * Sanitizes [sets] and caps total rendered command rows to [maxRows], splitting the budget
 * fairly across agents that have commands while preserving agent and command order.
 */
internal fun boundedAgentCommandSuggestionSets(
    sets: List<AgentCommandSet>,
    maxRows: Int = MAX_VISIBLE_AGENT_COMMAND_ROWS,
): List<AgentCommandSet> = boundSanitizedAgentCommandSuggestionSets(AgentCommandComposer.sanitizeSets(sets), maxRows)

/**
 * Caps already-sanitized [sets] to [maxRows] total rendered command rows, splitting the budget
 * fairly across agents that have commands while preserving agent and command order.
 */
internal fun boundSanitizedAgentCommandSuggestionSets(
    sets: List<AgentCommandSet>,
    maxRows: Int = MAX_VISIBLE_AGENT_COMMAND_ROWS,
): List<AgentCommandSet> {
    val budget = maxRows.coerceAtLeast(0)
    val nonEmpty = sets.filter { it.commands.isNotEmpty() }
    if (budget == 0 || nonEmpty.isEmpty()) return emptyList()
    val counts = allocateVisibleCommandCounts(nonEmpty, budget)
    return nonEmpty.mapIndexedNotNull { index, set ->
        counts[index].takeIf { it > 0 }?.let { count -> set.copy(commands = set.commands.take(count)) }
    }
}

/** Allocates up to [budget] visible rows fairly across non-empty [sets], preserving agent and command order. */
private fun allocateVisibleCommandCounts(
    sets: List<AgentCommandSet>,
    budget: Int,
): IntArray {
    val counts = IntArray(sets.size)
    var remaining = budget
    var needy = sets.indices.filter { counts[it] < sets[it].commands.size }
    while (remaining > 0 && needy.isNotEmpty()) {
        val share = maxOf(1, remaining / needy.size)
        for (index in needy) {
            val add = minOf(share, sets[index].commands.size - counts[index], remaining)
            counts[index] += add
            remaining -= add
        }
        needy = needy.filter { counts[it] < sets[it].commands.size }
    }
    return counts
}

/**
 * The agents' slash commands that match the draft's leading `/word`, as a sibling surface above the composer like
 * [MentionPicker]. Each row shows `/name`, its hint and its description. With [grouped], the rows sit under their
 * agent's name. Set [alreadySanitized] only when [sets] already passed [AgentCommandComposer.sanitizeSets].
 */
@Composable
internal fun AgentCommandSuggestions(
    sets: List<AgentCommandSet>,
    grouped: Boolean,
    onPick: (AgentCommandSet, AgentSessionCommand) -> Unit,
    modifier: Modifier = Modifier,
    alreadySanitized: Boolean = false,
) {
    val safeSets =
        remember(sets, alreadySanitized) {
            if (alreadySanitized) {
                boundSanitizedAgentCommandSuggestionSets(sets)
            } else {
                boundedAgentCommandSuggestionSets(sets)
            }
        }
    if (safeSets.isEmpty()) return
    val motionEnabled = rememberSystemAnimationsEnabled()
    val listState = rememberLazyListState()
    val resultIds = remember(safeSets) { safeSets.map { set -> set.agentPubkeyHex to set.commands.map { it.name } } }
    // A changed result set scrolls back to the first match without tearing down the lazy list.
    LaunchedEffect(resultIds) { listState.scrollToItem(0) }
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
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = AgentCommandListMaxHeight),
            state = listState,
        ) {
            safeSets.forEachIndexed { setIndex, set ->
                if (grouped) {
                    item(key = agentCommandHeaderKey(setIndex, set.agentPubkeyHex), contentType = "header") {
                        SectionHeader(set.agentName, contentPadding = AgentCommandHeaderPadding)
                    }
                }
                itemsIndexed(
                    items = set.commands,
                    key = { cmdIndex, command ->
                        agentCommandRowKey(setIndex, set.agentPubkeyHex, cmdIndex, command.name)
                    },
                    contentType = { _, _ -> "command" },
                ) { _, command ->
                    AgentCommandRow(command) { onPick(set, command) }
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

/** Builds a unique lazy-list header key even if agent metadata repeats [agentPubkeyHex]. */
internal fun agentCommandHeaderKey(
    setIndex: Int,
    agentPubkeyHex: String,
): String = "agent:$setIndex:$agentPubkeyHex:header"

/** Builds a unique lazy-list row key even if an agent advertises duplicate command names. */
internal fun agentCommandRowKey(
    setIndex: Int,
    agentPubkeyHex: String,
    commandIndex: Int,
    commandName: String,
): String = "agent:$setIndex:$agentPubkeyHex:cmd:$commandIndex:$commandName"

private const val LEFT_TO_RIGHT_ISOLATE = "\u2066"
private const val POP_DIRECTIONAL_ISOLATE = "\u2069"
