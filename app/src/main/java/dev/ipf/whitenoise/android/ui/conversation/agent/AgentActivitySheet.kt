@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.rememberKnownAgents
import dev.ipf.whitenoise.android.state.timelineMayContainAgentSettlements
import dev.ipf.whitenoise.android.ui.common.StateContent
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledSheetContainerColor

/** Keeps the sheet and action progress bound to the account's current conversation. */
@Composable
internal fun rememberConversationAgentActivity(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): ConversationAgentActivity {
    val hasActivity = remember(controller) { mutableStateOf(false) }
    val windowHasActivity = controller.agentTimeline.rows.isNotEmpty()
    if (windowHasActivity) SideEffect { hasActivity.value = true }
    val showShortcut = windowHasActivity || hasActivity.value
    val target = rememberAgentMessageTarget(appState, controller)
    // The entry keeps every agent it has seen while the viewport moves past their rows, so a picked agent stays known.
    val shownAgents = rememberSeenAgents(controller)
    val seen = shownAgents.value
    val account = controller.conversationAccountRef
    LaunchedEffect(account, seen) {
        if (account != null && seen.isNotEmpty()) controller.appState.rememberKnownAgents(account, seen)
    }
    // Known agents in the roster count from the start, wherever the timeline is, and leave with the roster.
    val rosterAgents = rememberUpdatedState(rememberRosterAgents(controller))
    val sessions =
        rememberAgentSessionsOwner(controller) {
            seenAgents(shownAgents.value, rosterAgents.value + listOfNotNull(target.pubkeyHex))
        }
    val open = remember(controller) { mutableStateOf(false) }
    val logOpen = remember(controller) { mutableStateOf(false) }
    val threadPath = remember(controller) { mutableStateOf(emptyList<String>()) }
    val selectedAgent = remember(controller) { mutableStateOf<String?>(null) }
    val displayedAgent = remember(controller) { mutableStateOf<String?>(null) }
    val pinned = remember(controller) { mutableStateOf(false) }
    val progress = rememberAgentRequestProgress(controller)
    val projected =
        remember(controller) {
            derivedStateOf(structuralEqualityPolicy()) {
                val currentTimeline = controller.timeline
                if (!controller.timelineMayContainAgentSettlements) return@derivedStateOf emptyList()
                currentTimeline.mapNotNull { row ->
                    row.projected?.takeIf { it.isAgentSettlementRow() }
                }
            }
        }.value
    ObserveAgentSettlements(controller, progress, projected)
    ObserveAgentSettlementEvents(controller, progress)
    return remember(controller, showShortcut, target) {
        ConversationAgentActivity(
            controller = controller,
            showShortcut = showShortcut,
            agents = shownAgents,
            rosterAgents = rosterAgents,
            open = open,
            logOpen = logOpen,
            threadPath = threadPath,
            selectedAgent = selectedAgent,
            displayedAgent = displayedAgent,
            pinned = pinned,
            requestProgress = progress,
            messageTarget = target,
            sessions = sessions,
        )
    }
}

@Stable
@Suppress("LongParameterList")
internal class ConversationAgentActivity(
    private val controller: ConversationController,
    private val showShortcut: Boolean,
    private val agents: State<List<String>>,
    private val rosterAgents: State<List<String>> = mutableStateOf(emptyList()),
    private val open: MutableState<Boolean>,
    private val logOpen: MutableState<Boolean>,
    private val threadPath: MutableState<List<String>>,
    private val selectedAgent: MutableState<String?> = mutableStateOf(null),
    private val displayedAgent: MutableState<String?> = mutableStateOf(null),
    /** Whether the overview stays on [selectedAgent], opened as its Agent details, rather than falling back. */
    private val pinned: MutableState<Boolean> = mutableStateOf(false),
    val requestProgress: AgentRequestProgress,
    /** The agent the viewer's messages go to, picked in the composer's agent menu. */
    val messageTarget: AgentMessageTarget = AgentMessageTarget(),
    /** The chat's agents and their latest sessions and turns, for every agent surface of this chat. */
    val sessions: ConversationAgentSessions? = null,
) {
    val headerSlots: Int get() = if (showShortcut) 1 else 0

    /**
     * The agents seen sending items in the loaded timeline, then the roster's known agents, plus any active persisted
     * target.
     */
    val knownAgents: List<String>
        get() = seenAgents(agents.value, rosterAgents.value + listOfNotNull(messageTarget.pubkeyHex))

    /**
     * Whether this chat has anything for Agent activity: agent rows seen during this visit, a current member this
     * device knows as an agent, or a picked agent target. A chat with only people shows no agent entry in Chat
     * details, the way Chat details lists shared content only once something was shared.
     */
    val isRelevant: Boolean
        get() = showShortcut || knownAgents.isNotEmpty()

    /**
     * The Chat details entry, which runs [beforeOpen] and opens the sheet at the top level, or null when the chat is
     * not [isRelevant]. It stays reachable before the viewport finds agent items as long as the chat has a known agent.
     */
    fun detailsEntry(beforeOpen: () -> Unit): (() -> Unit)? =
        if (isRelevant) {
            {
                beforeOpen()
                show()
            }
        } else {
            null
        }

    /**
     * Opens on the overview, or on [agentPubkeyHex]'s details from its menu page or turn line; the sheet then stays on
     * that agent through loading and roster changes, showing it unavailable rather than another agent until the person
     * switches or closes.
     */
    fun show(agentPubkeyHex: String? = null) {
        selectedAgent.value = agentPubkeyHex
        pinned.value = agentPubkeyHex != null
        displayedAgent.value = null
        threadPath.value = emptyList()
        logOpen.value = false
        open.value = true
    }

    /** Optional Chat header shortcut label and callback; null until the chat has agent activity. */
    @Composable
    fun headerShortcut(onOpen: () -> Unit): Pair<String, () -> Unit>? =
        if (showShortcut) {
            entryLabel() to {
                onOpen()
                show()
            }
        } else {
            null
        }

    /**
     * Opens the sheet on the task's thread, pushing it onto the thread path or popping back to it when it is already on
     * the path.
     */
    fun showThread(taskId: String) {
        val path = threadPath.value
        val existingIndex = path.indexOf(taskId)
        threadPath.value = if (existingIndex < 0) path + taskId else path.take(existingIndex + 1)
        logOpen.value = true
        open.value = true
    }

    /** Dismisses the whole sheet and clears the agent and thread chosen for this visit. */
    fun close() {
        open.value = false
        logOpen.value = false
        threadPath.value = emptyList()
        selectedAgent.value = null
        displayedAgent.value = null
        pinned.value = false
    }

    /** What the transcript's agent rows read from this chat: request progress, the sheet openers and agent reads. */
    fun transcriptLocals(): Array<ProvidedValue<*>> =
        arrayOf(
            LocalAgentRequestProgress provides requestProgress,
            LocalOpenAgentThread provides ::showThread,
            LocalOpenAgentDetails provides ::show,
            LocalConversationAgentSessions provides sessions,
        )

    /** Shows the activity shortcut when enabled, calling `onOpen` before opening the sheet at the top level. */
    @Composable
    fun ActivityButton(onOpen: () -> Unit) {
        if (showShortcut) {
            AgentActivityButton(entryLabel()) {
                onOpen()
                show()
            }
        }
    }

    /** Names the agent the entry opens, "Agents in this chat" for several, or the log before any agent is seen. */
    @Composable
    fun entryLabel(): String = agentEntryLabel(knownAgents, controller)

    /**
     * Keeps the sheet in the current chat's composition and action scope. It opens on the agents' overview, which
     * pushes the log; a chat whose agents have no session item shows the log directly, as before.
     */
    @Composable
    fun ActivitySheet(
        appState: WhiteNoiseAppState,
        readOnly: Boolean,
    ) = ProvideConversationAgentSessions(this) {
        if (open.value && controller.ownsRetainedForegroundPresentation) {
            val taskId = threadPath.value.lastOrNull()
            val load = rememberAgentOverviews(appState, controller, knownAgents)
            val overviews = load.overviews
            val pinnedAgent = selectedAgent.value?.takeIf { pinned.value }
            val showLog = taskId != null || logOpen.value || (overviews?.isEmpty() == true && pinnedAgent == null)
            val selection =
                overviews?.let {
                    resolveAgentOverviewSelection(it, selectedAgent.value, displayedAgent.value, pinned.value)
                }
            val unavailableAgentHex = (selection as? AgentOverviewSelection.Unavailable)?.agentPubkeyHex
            AgentActivitySheet(
                title = sheetTitle(taskId, showLog, overviews, unavailableAgentHex, controller),
                onClose = ::close,
                onBack =
                    when {
                        taskId != null -> ({ threadPath.value = threadPath.value.dropLast(1) })
                        logOpen.value && (!overviews.isNullOrEmpty() || pinnedAgent != null) ->
                            ({ logOpen.value = false })
                        else -> null
                    },
            ) {
                val sheetReadOnly = readOnly || controller.group.pendingConfirmation
                // A draft put in the message box is for the chat, so the sheet steps aside to show it.
                CompositionLocalProvider(
                    LocalAgentDraftInsert provides closingAfterInsert(LocalAgentDraftInsert.current, ::close),
                ) {
                    AgentSheetBody(
                        load = load,
                        showLog = showLog,
                        taskId = taskId,
                        pinned = pinned.value,
                        selectedAgentHex = selectedAgent.value,
                        onSelectAgent = { selectedAgent.value = it },
                        displayedAgentHex = displayedAgent.value,
                        onDisplayedAgent = { displayedAgent.value = it },
                        appState = appState,
                        controller = controller,
                        readOnly = sheetReadOnly,
                        onOpenLog = { logOpen.value = true },
                    )
                }
            }
        }
    }

    @Composable
    private fun sheetTitle(
        taskId: String?,
        showLog: Boolean,
        overviews: List<AgentOverview>?,
        unavailableAgentHex: String?,
        controller: ConversationController,
    ): String =
        when {
            taskId != null -> stringResource(R.string.agent_thread_title)
            showLog -> stringResource(R.string.agent_activity)
            else -> {
                val titleAgents =
                    overviews
                        ?.let { loaded ->
                            (loaded.map { it.agentPubkeyHex } + listOfNotNull(unavailableAgentHex))
                                .distinctBy { it.lowercase() }
                        } ?: knownAgents
                agentEntryLabel(titleAgents, controller)
            }
        }
}

/** The thread or log when [showLog], the loading state until the overviews are read, otherwise the overview. */
@Composable
@Suppress("LongParameterList")
private fun AgentSheetBody(
    load: AgentOverviewLoad,
    showLog: Boolean,
    taskId: String?,
    pinned: Boolean,
    selectedAgentHex: String?,
    onSelectAgent: (String) -> Unit,
    displayedAgentHex: String?,
    onDisplayedAgent: (String?) -> Unit,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
    onOpenLog: () -> Unit,
) {
    val overviews = load.overviews
    when {
        showLog -> AgentActivityHistory(appState, controller, readOnly, taskId)
        overviews == null ->
            AgentActivityHistoryState(load.disconnected, !load.disconnected, empty = false, load.onRetry)
        else ->
            AgentOverviews(
                overviews = overviews,
                appState = appState,
                controller = controller,
                readOnly = readOnly,
                onOpenActivity = onOpenLog,
                selectedAgentHex = selectedAgentHex,
                onSelectAgent = onSelectAgent,
                displayedAgentHex = displayedAgentHex,
                onDisplayedAgent = onDisplayedAgent,
                pinned = pinned,
                onRetry = load.onRetry,
            )
    }
}

/** "Codex agent" for one agent, "Agents in this chat" for several, and "Agent activity" before any is known. */
@Composable
private fun agentEntryLabel(
    agents: List<String>,
    controller: ConversationController,
): String =
    when (agents.size) {
        0 -> stringResource(R.string.agent_activity)
        1 -> {
            val name = controller.appState.displayNameForAccount(controller.conversationAccountRef, agents.single())
            stringResource(R.string.agent_entry, name)
        }
        else -> stringResource(R.string.agent_entry_several)
    }

/** One stable entry point, independent of the number or state of incoming agent steps, named by [label]. */
@Composable
internal fun AgentActivityButton(
    label: String,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick) {
        Icon(painter = painterResource(R.drawable.ic_ai_agents), contentDescription = label)
    }
}

/** The Chat details entry, titled like the top bar's; added only for a chat with agents or agent activity. */
internal fun SettingsGroupScope.agentActivityDetailsRow(
    title: String?,
    onOpen: () -> Unit,
) {
    row("agent_activity") { context ->
        SettingsLink(
            context = context,
            title = title ?: stringResource(R.string.agent_activity),
            onClick = onOpen,
            modifier = Modifier.testTag(AGENT_ACTIVITY_DETAILS_ROW_TAG),
            leading = { SettingsLeadingIcon(R.drawable.ic_ai_agents) },
        )
    }
}

/**
 * Presents the agents' overview or the activity log under [title] without changing the chat's scroll position. [onBack]
 * goes up one level, from a subagent thread or from the log to the overview, from the header's Back and from system
 * Back; Close dismisses the whole sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentActivitySheet(
    title: String,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = onClose, containerColor = amoledSheetContainerColor()) {
        BackHandler(enabled = onBack != null) { onBack?.invoke() }
        WhiteNoiseSheetHeader(title, onClose = onClose, onBack = onBack)
        content()
    }
}

/**
 * Opens at the latest loaded turn, with older retained events above it, and reveals the rows an Older page loads
 * above the top row through [olderReveal].
 */
@Composable
internal fun AgentActivityList(
    rows: List<TimelineMessage>,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
    activeSessions: Map<String, String> = emptyMap(),
    olderReveal: OlderPageReveal? = null,
) {
    val account = controller.conversationAccountRef
    val latestTurn = rows.indexOfLast { it.projected?.agentItem?.itemType == "turn" }
    val answeredBy = rememberAgentAnswerAttribution(controller, rows)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = latestTurn.coerceAtLeast(0))
    olderReveal?.let { RevealOlderRows(state, it) }
    WhiteNoiseLazyColumn(
        state = state,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = LocalWindowInfo.current.containerDpSize.height * SHEET_LIST_HEIGHT_SHARE),
        contentPadding = agentActivityListPadding,
    ) {
        itemsIndexed(rows, key = { _, row -> row.presentationId }) { index, row ->
            val input = AgentItemReader.input(row.record, row.projected)
            val item = remember(controller, input) { input?.let(controller.agentTimeline::itemFor) }
            if (item == null) {
                row.projected?.let { AgentThreadMessage(it, appState.displayNameForAccount(account, it.sender)) }
            } else {
                val previous = rows.getOrNull(index - 1)
                val showSenderName =
                    item.body is AgentItemBody.Turn ||
                        !item.agentPubkeyHex.equals(previous?.record?.sender, ignoreCase = true)
                AgentItemTimelineRow(
                    agentItem = item,
                    controller = controller,
                    appState = appState,
                    context =
                        AgentItemRowContext(
                            showSenderName = showSenderName,
                            readOnly = readOnly,
                            sessionControls = row.id == activeSessions[row.record.sender],
                            threadTaskId = item.rowId.takeIf { (item.body as? AgentItemBody.Task)?.kind == "subagent" },
                            answeredBy = answeredBy[row.id]?.let { appState.displayNameForAccount(account, it) },
                        ),
                )
            }
        }
    }
}

internal const val SHEET_LIST_HEIGHT_SHARE = 0.7f

/** The activity list's content padding. Its top padding can hold part of the row above the first visible one. */
internal val agentActivityListPadding =
    PaddingValues(horizontal = WhiteNoiseSpacing.Section, vertical = WhiteNoiseSpacing.Related)

internal const val AGENT_ACTIVITY_DETAILS_ROW_TAG = "chat_info.agent_activity"

/**
 * The shared state layout for a stretch of the chat that holds no agent activity. A centered, muted message
 * rather than a headline, since it is a one-line note at the foot of a short sheet.
 */
@Composable
internal fun AgentActivityEmpty(modifier: Modifier = Modifier) {
    StateContent(
        modifier = modifier.fillMaxWidth().padding(WhiteNoiseSpacing.Section),
        message = stringResource(R.string.agent_activity_empty),
    )
}
