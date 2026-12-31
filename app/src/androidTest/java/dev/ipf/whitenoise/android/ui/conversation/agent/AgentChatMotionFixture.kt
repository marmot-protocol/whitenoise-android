package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.core.agent.AgentToolKind
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private val atlasKey = "a1".repeat(32)
private val riverKey = "b2".repeat(32)
private const val ATLAS = "Atlas"
private const val RIVER = "River"
internal const val ATLAS_CHIP = "Atlas · Northern trail planning"
internal const val RIVER_CHIP = "River · Southern trail planning"
internal const val TOOL_LINE = "Read the trail guide"
internal const val FIRST_LINE = "North fork"
internal const val LAST_LINE = "South entrance"

/** Only the supplied items and request admissions are synthetic. The composer owns the popup and its page state. */
internal class AgentChatMotionFixture(
    context: Context,
    private val group: Boolean,
) {
    private val appState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
            preferences = context.getSharedPreferences("agent_motion_fixture", Context.MODE_PRIVATE),
        )
    private val progress = AgentRequestProgress()
    private var turn by mutableStateOf(item("turn", AgentItemBody.Turn(null)))
    private val sender =
        AgentRequestSender(progress, turn.rowId, atlasKey) { request, _, admit ->
            check(request is AgentRequest.Interrupt)
            interrupts++
            admit(AgentRequestAdmission("c3".repeat(32)))
        }
    private var session by mutableStateOf("north")
    private var model by mutableStateOf("Fast")
    private var selected by mutableStateOf(atlasKey)
    private var details by mutableStateOf(false)
    private var showActivity by mutableStateOf(false)
    private var output by mutableStateOf("$FIRST_LINE\n$LAST_LINE")
    private var targeted by mutableStateOf<String?>(null)
    private val failedTurn =
        item("failure", AgentItemBody.Turn(null)).copy(
            state = AgentItemState.Failed,
            text = "Trail map unavailable\nThe southern route has no elevation data.",
        )
    var interrupts = 0
        private set
    val choices = mutableListOf<String>()
    val targets = mutableListOf<String>()

    /** A replacement session revokes the already-open options page. */
    fun replaceSession() {
        session = "north-next"
    }

    /** Starts a read with one visible line of output. */
    fun beginRead() {
        output = FIRST_LINE
    }

    /** Updates an expanded tool in place without changing its row identity. */
    fun finishRead() {
        output = "$FIRST_LINE\nSummit overlook\nPine grove\n$LAST_LINE"
    }

    /** The local turn uses the same request progress in its row and in the agent menu. */
    fun startTurn() {
        turn = turn.copy(state = AgentItemState.Running, version = turn.version + 1)
    }

    /** Simulates the terminal row after the interrupt was admitted. */
    fun confirmCancellation() {
        check(interrupts == 1)
        turn = turn.copy(state = AgentItemState.Cancelled, version = turn.version + 1)
        progress.clear()
    }

    /** Hosts the normal toolbar slot over a few production rows that make popup transparency visible. */
    @Composable
    fun Chat() {
        val slot: ComposerAgentSlot =
            remember {
                { modifier, enabled, canActivate ->
                    AgentComposerSelector(
                        entries = entries(),
                        onSet = { entry, setting, value ->
                            choices += "${entry.name}/${setting.id}/$value"
                            model = value
                        },
                        onDetails = { details = true },
                        onTarget = if (group) ::toggleTarget else null,
                        modifier = modifier,
                        enabled = enabled,
                        canActivate = canActivate,
                    )
                }
            }
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Box(Modifier.fillMaxWidth().weight(1f).padding(Dimens.spaceLg), contentAlignment = Alignment.BottomStart) {
                ActivityRows()
            }
            ComposerBar(
                replyingTo = null,
                messageTextCopy = MessageTextCopy.Default,
                onCancelReply = {},
                onSend = { _, _ -> error("The recording must never send a message") },
                onPickFromGallery = {},
                appState = appState,
                composerTranslation = null,
                agentSelector = slot,
            )
        }
        if (details) Details()
    }

    /** Keep callback history so a second tap cannot silently reselect the same agent. */
    private fun toggleTarget(entry: AgentSelectorEntry) {
        targets += entry.name
        targeted = entry.pubkeyHex.takeUnless { entry.targeted }
    }

    /** Expose model choices and the active mention target in the same selector snapshot. */
    private fun entries(): List<AgentSelectorEntry> {
        val setting = AgentSessionSetting("model", "Model", model, listOf("Fast", "Deep"))
        val atlas =
            AgentSelectorEntry(
                pubkeyHex = atlasKey,
                name = ATLAS,
                pictureUrl = null,
                status = if (turn.state.isOpen) AgentStatus.Working else AgentStatus.Idle,
                lab = null,
                settings = listOf(AgentSelectorSetting(setting, enabled = choices.isEmpty())),
                session = session,
                targeted = targeted == atlasKey,
                allowRemoteAvatarFetch = false,
                stop = if (turn.state.isOpen) sender.stopActions(ATLAS, enabled = true) else null,
            )
        if (!group) return listOf(atlas)
        val river =
            atlas.copy(
                pubkeyHex = riverKey,
                name = RIVER,
                session = "south",
                targeted = targeted == riverKey,
                stop = null,
            )
        return listOf(atlas, river)
    }

    /** Exercise tool expansion as the output and turn state change. */
    @Composable
    private fun ActivityRows() {
        val actions = AgentItemActions(ATLAS, enabled = true, status = sender.status, onSend = sender::send)
        val read = AgentItemBody.Tool(AgentToolKind.Read, path = "trails.md", output = output)
        val tool =
            item("guide", read).copy(
                title = TOOL_LINE,
                state = if (output == FIRST_LINE) AgentItemState.Running else AgentItemState.Done,
                version = if (output == FIRST_LINE) 1L else 2L,
            )
        Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            AgentItemContent(turn, actions)
            AgentItemContent(tool, actions)
            AgentItemContent(failedTurn, actions)
        }
    }

    /** Keep the sheet mounted when navigating from the overview to activity. */
    @Composable
    private fun Details() {
        val title = if (showActivity) R.string.agent_activity else R.string.agent_entry_several
        AgentActivitySheet(
            title = stringResource(title),
            onClose = { details = false },
            onBack = if (showActivity) ({ showActivity = false }) else null,
        ) {
            if (showActivity) {
                Box(Modifier.padding(WhiteNoiseSpacing.Section)) { ActivityRows() }
            } else {
                Overview()
            }
        }
    }

    /** Render the session chips and their detail page inside the production layout. */
    @Composable
    private fun Overview() {
        val entries = entries()
        val sessions = entries.map(::overview)
        val name = { hex: String -> entries.first { it.pubkeyHex == hex }.name }
        AgentOverviewLayout(onOpenActivity = { showActivity = true }) {
            AgentOverviewSwitcher(
                overviews = sessions,
                selectedHex = selected,
                nameOf = name,
                pictureOf = { null },
                onSelect = { selected = it },
                allowRemoteAvatarFetchOf = { false },
            )
            key(selected) {
                AgentOverviewSection(
                    overview = sessions.first { it.agentPubkeyHex == selected },
                    people = AgentOverviewPeople(null, name(selected), null, false, nameOf = name),
                    actions = AgentItemActions(name(selected), enabled = true, onSend = { error("Unexpected action") }),
                )
            }
        }
    }

    /** Give the sessions distinct titles so each chip selection has a visible result. */
    private fun overview(entry: AgentSelectorEntry): AgentOverview {
        val north = entry.pubkeyHex == atlasKey
        val body =
            AgentItemBody.Session(
                settings = entry.settings.map { it.setting },
                label = (if (north) ATLAS_CHIP else RIVER_CHIP).substringAfter(" · "),
                title = if (north) "North route" else "South route",
            )
        val sessionItem =
            item("session-${entry.name}", body).copy(
                agentPubkeyHex = entry.pubkeyHex,
                session = entry.session,
                state = AgentItemState.Running,
            )
        return AgentOverview(sessionItem, body, AgentStatus.Idle)
    }

    /** Give a tool or turn a stable ID while its content changes. */
    private fun item(
        id: String,
        body: AgentItemBody,
    ): AgentItem =
        AgentItem(
            rowId = id,
            agentPubkeyHex = atlasKey,
            version = 1L,
            state = AgentItemState.Done,
            title = "",
            text = "",
            itemId = id,
            session = "north",
            turn = null,
            body = body,
        )
}
