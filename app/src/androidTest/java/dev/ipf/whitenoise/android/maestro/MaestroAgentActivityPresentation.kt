package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentActivity
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentSessionsOwner
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberRosterAgents
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberSeenAgents
import dev.ipf.whitenoise.android.ui.conversation.agent.seenAgents
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first

/**
 * Production Chat details for the generated native group, whose other member this device knows as an agent, so Chat
 * details offers Agent activity. Its row closes details and opens the production activity sheet over the group's
 * native agent history, wired as the conversation wires it; closing the sheet finishes the presentation. Nothing is
 * sent and no agent is asked to do anything.
 */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroAgentActivityPresentation(fixture: MaestroPresentationFixture) {
    val controller = checkNotNull(fixture.nativeController)
    val appState = fixture.appState
    check(controller.ownsRetainedForegroundPresentation) { "The activity sheet renders only for the foreground chat" }
    val known =
        remember(fixture) {
            KnownAgentAccounts.of(listOf(fixture.peerAccountIdHex), appState.activeAccount?.accountIdHex)
        }
    CompositionLocalProvider(LocalKnownAgentAccounts provides known) {
        val activity = rememberMaestroAgentActivity(controller) { fixture.finish("close") }
        var showDetails by remember(controller) { mutableStateOf(true) }
        if (showDetails) {
            GroupDetailsScreen(
                appState = appState,
                controller = controller,
                onBack = { fixture.record("unexpected-back") },
                onLeft = { fixture.record("unexpected-leave") },
                onOpenActivity =
                    activity.detailsEntry {
                        fixture.record("open")
                        showDetails = false
                    },
                activityTitle = activity.entryLabel(),
            )
        }
        activity.ActivitySheet(appState, readOnly = false)
    }
}

/**
 * The conversation's agent activity for [controller], from the same roster, seen-agent and session owners as
 * `rememberConversationAgentActivity`, without its request-settlement observers. It owns the sheet's open state so
 * [onClosed] runs once when the production sheet, having opened, is dismissed.
 */
@Composable
private fun rememberMaestroAgentActivity(
    controller: ConversationController,
    onClosed: () -> Unit,
): ConversationAgentActivity {
    val shownAgents = rememberSeenAgents(controller)
    val rosterAgents = rememberUpdatedState(rememberRosterAgents(controller))
    val sessions = rememberAgentSessionsOwner(controller) { seenAgents(shownAgents.value, rosterAgents.value) }
    val open = remember(controller) { mutableStateOf(false) }
    val currentOnClosed by rememberUpdatedState(onClosed)
    LaunchedEffect(open) {
        snapshotFlow { open.value }.dropWhile { !it }.first { !it }
        currentOnClosed()
    }
    return remember(controller, sessions) {
        ConversationAgentActivity(
            controller = controller,
            showShortcut = false,
            agents = shownAgents,
            rosterAgents = rosterAgents,
            open = open,
            logOpen = mutableStateOf(false),
            threadPath = mutableStateOf(emptyList()),
            requestProgress = AgentRequestProgress(),
            sessions = sessions,
        )
    }
}
