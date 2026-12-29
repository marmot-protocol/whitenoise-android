@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Binds one agent's section to the request sender of its session. */
@Composable
@Suppress("LongParameterList") // The section's inputs and the chat that sends for them.
internal fun AgentLoadedOverview(
    overview: AgentOverview,
    people: AgentOverviewPeople,
    stop: AgentItemActions?,
    rename: AgentGroupRename?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    readOnly: Boolean,
) {
    val requests = rememberAgentRequestSender(overview.session, controller, appState)
    val sessionReadPending = controller.agentTimeline.sessionReads.mayHideRunningSession(overview.session)
    val actions =
        AgentItemActions(
            agentName = people.agentName,
            enabled = !readOnly && !sessionReadPending,
            rowId = overview.session.rowId,
            status = requests.status,
            onSend = requests::send,
            noResponse = requests.noResponse,
        )
    AgentOverviewSection(overview, people, actions, rename, stop)
}

/** Offers the session's title as the group's name, for a viewer who may rename the group. */
internal fun groupRenameFor(
    overview: AgentOverview,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    canRename: Boolean,
    readOnly: Boolean,
): AgentGroupRename? =
    sessionTitleGroupName(overview.body.title, controller.group.name)
        ?.takeIf { canRename }
        ?.let { name ->
            AgentGroupRename(name, enabled = !readOnly && !controller.mutationInFlight) {
                appState.launchMutation {
                    controller.updateGroupProfile(name, controller.group.description)
                }
            }
        }
