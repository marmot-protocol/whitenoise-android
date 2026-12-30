package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.text.BidiFormatter
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentReads
import dev.ipf.whitenoise.android.state.AgentSummary
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.WithKnownAgent
import dev.ipf.whitenoise.android.ui.common.WithPicturePermission
import dev.ipf.whitenoise.android.ui.common.lookalikeSecondaryContent
import dev.ipf.whitenoise.android.ui.common.mayRequest
import dev.ipf.whitenoise.android.ui.common.rememberPicturesOfPeopleIn
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.first

/** The agents the active account shares chats with, for the top of a settings list; no rows while unknown. */
@Composable
internal fun rememberAgentsSection(
    appState: WhiteNoiseAppState,
    onOpenAgent: (String) -> Unit,
): AgentRows {
    val directory = rememberAgentDirectory(appState, findMore = true)
    val agents = directory.agents.orEmpty()
    val reads = rememberAgentReads(appState)
    val pictures = rememberPicturesOfPeopleIn(appState, remember(agents) { agents.flatMap { it.chats }.distinct() })
    return agentRows(agents, directory.retry) { agent, index ->
        WithPicturePermission(pictures) {
            AgentListRow(
                agent = agent,
                title = appState.chatMemberTitle(agent.accountIdHex),
                summary = agentSummary(reads, agent),
                index = index,
                count = agents.size,
                pictureUrl = appState.contactAvatarSource(agent.accountIdHex),
                onClick = { onOpenAgent(agent.accountIdHex) },
            )
        }
    }
}

/**
 * What the reads say about [agent]. They start with its row and stop when it leaves the screen. What they said about
 * other chats than it has now does not count.
 */
@Composable
private fun agentSummary(
    reads: AgentReads?,
    agent: AgentDirectoryEntry,
): AgentSummary {
    // A set, because a new message only changes the order of the chats.
    val chats = agent.chatIds.toSet()
    var summary by remember(reads, agent.accountIdHex, chats, agent.complete) { mutableStateOf(AgentSummary.Unknown) }
    RepeatedAgentRead(listOf(reads, agent.accountIdHex, agent.chatIds, agent.complete)) {
        if (reads != null) summary = reads.summary(agent)
    }
    return summary
}

/** A titled group with one lazy [row] per agent and [retry] when it is given, or nothing without either. */
internal fun agentRows(
    agents: List<AgentDirectoryEntry>,
    retry: (() -> Unit)? = null,
    row: @Composable (AgentDirectoryEntry, Int) -> Unit,
): AgentRows {
    if (agents.isEmpty() && retry == null) return AgentRows()
    val title = "agents.title"
    val people = agents.map { "agents.${it.accountIdHex}" }
    val again = listOfNotNull("agents.retry".takeIf { retry != null })
    return AgentRows(keys = listOf(title) + people + again) {
        item(key = title) { SettingsSection(stringResource(R.string.agent_list_title)) }
        agents.forEachIndexed { index, agent ->
            item(key = people[index]) {
                ConnectedItem(connected = index < agents.lastIndex) { row(agent, index) }
            }
        }
        if (retry != null) item(key = again.single()) { AgentsRetryButton(retry) }
    }
}

/** One agent: its picture, name, badge and one line. A name that copies someone the user trusts gets the warning. */
@Composable
internal fun AgentListRow(
    agent: AgentDirectoryEntry,
    title: String,
    summary: AgentSummary,
    index: Int,
    count: Int,
    pictureUrl: String?,
    onClick: () -> Unit,
) {
    WithKnownAgent(agent.accountIdHex) {
        PersonRow(
            title = title,
            subtitle = null,
            avatarSeed = agent.accountIdHex,
            avatarUrl = pictureUrl,
            avatarDomain = AvatarImageLoader.publicProfiles(),
            allowRemoteAvatarFetch = LocalPicturePermission.current?.mayRequest(agent.accountIdHex) != false,
            officialAccount = agent.accountIdHex,
            agentAccount = agent.accountIdHex,
            index = index,
            count = count,
            onClick = onClick,
            secondaryContent =
                agentSecondLine(
                    agentRowLine(agent.chats.size, summary),
                    agentLookalikeWarning(agent.accountIdHex, agent.trusted),
                ),
            modifier = Modifier.testTag("ai_agents.agent.${agent.accountIdHex}"),
        )
    }
}

/** A row's second line. It wraps, so large text never hides what the user may do; a [warning] goes below it. */
internal fun agentSecondLine(
    text: String?,
    warning: (@Composable () -> Unit)? = null,
): (@Composable () -> Unit)? {
    if (text == null) return warning
    return {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        warning?.invoke()
    }
}

/** The usual lookalike warning, never for an agent the user already [trusts][AgentDirectoryEntry.trusted]. */
@Composable
internal fun agentLookalikeWarning(
    accountIdHex: String,
    trusted: Boolean,
): (@Composable () -> Unit)? {
    val candidate = LookalikeCandidate(accountIdHex, emptyList()).takeUnless { trusted }
    return lookalikeSecondaryContent(candidate, existing = null)
}

/** The number of shared chats and, when known, the one thing worth saying about the agent. */
@Composable
private fun agentRowLine(
    chats: Int,
    summary: AgentSummary,
): String {
    val count = pluralStringResource(R.plurals.chat_folder_chat_count, chats, chats)
    val state =
        when (summary) {
            AgentSummary.Offline -> R.string.agent_offline
            AgentSummary.CanAsk -> R.string.agent_can_reply
            AgentSummary.ViewOnly -> R.string.agent_view_only
            AgentSummary.Unknown -> null
        }
    // A language that lacks one of the two shows it in English, which must not mix with a line that runs the other way.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val bidi = remember(rtl) { BidiFormatter.Builder(rtl).build() }
    // Large text rarely fits on one line. Each part then has its own, so neither breaks inside the other.
    val separator = if (LocalDensity.current.fontScale >= STACKED_ROW_FONT_SCALE) "\n" else " · "
    return listOfNotNull(count, state?.let { stringResource(it) }).joinToString(separator) { bidi.unicodeWrap(it) }
}

/** [agents] before the rest of a settings list. */
@Composable
internal fun AgentsFirstList(
    agents: AgentRows,
    list: LazyListState,
    content: LazyListScope.() -> Unit,
) {
    RevealAgents(list, agents.keys)
    SettingsList(state = list) {
        agents.items(this)
        content()
    }
}

/**
 * Agents are worked out after the first frame. The list keeps its first row in place when rows are added before it,
 * which hides them, so it goes to where it opened: the top, or the saved place after a return or a rotation. The saved
 * place is the agent row at the top then, or the same position while that row is not among [rows]. A row below the
 * agents is found again however many of them there are by then. The first agents can be only some of them, so a saved
 * place is taken again whenever [rows] changes. A list that the user moved or that opened at a search result stays
 * where it is.
 */
@Composable
private fun RevealAgents(
    list: LazyListState,
    rows: List<String>,
) {
    val openedAtResult = LocalSettingsSearchTarget.current?.itemKey != null
    val opened = remember(list) { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
    var moved by remember(list) { mutableStateOf(false) }
    // A restored row stays the saved one until the user moves, because it may not be back yet.
    val current by rememberUpdatedState(rows)
    val saver = ListRow.saver { restored -> if (moved || restored.key == null) list.topRow(current) else restored }
    val left = rememberSaveable(saver = saver) { ListRow() }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.first { it }
        moved = true
    }
    val row = rows.indexOf(left.key)
    val place =
        when {
            row >= 0 -> row to left.offset
            left.below != null -> rows.size + left.below to left.offset
            else -> opened
        }
    // The top stays in place once agents are there.
    val shown: Any = if (place == 0 to 0) rows.isNotEmpty() else rows
    DisposableEffect(shown) {
        val known = rows.isNotEmpty() || left.below != null
        if (known && !openedAtResult && !moved) list.requestScrollToItem(place.first, place.second)
        onDispose {}
    }
}

/** Takes the list's spacing back below a row that the next row connects to. */
@Composable
private fun ConnectedItem(
    connected: Boolean,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val spacing = if (connected) WhiteNoiseSpacing.Related.roundToPx() else 0
            layout(placeable.width, (placeable.height - spacing).coerceAtLeast(0)) { placeable.place(0, 0) }
        },
    ) { content() }
}

private const val STACKED_ROW_FONT_SCALE = 1.5f
