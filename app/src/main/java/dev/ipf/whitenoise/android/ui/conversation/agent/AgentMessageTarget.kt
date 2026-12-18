package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.AgentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.agentShortcutPinned
import dev.ipf.whitenoise.android.state.eligibleControllerTargetHex
import dev.ipf.whitenoise.android.state.hasVerifiedRoster

/**
 * The default mention for group messages, picked in the composer's agent menu. An explicit agent mention takes
 * precedence. The choice persists per chat on this device until cleared, switched to another agent, the Agent
 * shortcut is unpinned, or the agent leaves the group.
 */
@Stable
internal class AgentMessageTarget(
    initial: String? = null,
    private val onChange: (String?) -> Unit = {},
) {
    /** The saved default for an otherwise unaddressed group prompt. */
    var pubkeyHex by mutableStateOf(initial)
        private set

    /** Compares account keys regardless of their hex case. */
    fun targets(agent: String): Boolean = pubkeyHex.equals(agent, ignoreCase = true)

    /** Switches to this agent, or clears it when it is already selected. */
    fun toggle(agent: String) {
        val hex = AgentMessageTargetPreferences.normalizedPubkeyHex(agent) ?: return
        if (targets(hex)) clear() else update(hex)
    }

    /** Clears the default mention for this group. */
    fun clear() = update(null)

    /** Persists the target before exposing it to the UI. */
    private fun update(hex: String?) {
        if (pubkeyHex == hex) return
        onChange(hex)
        pubkeyHex = hex
    }

    /** Mirrors the saved choice after a pin, membership or block change. */
    internal fun restore(hex: String?) {
        pubkeyHex = hex
    }
}

/** Restores the saved key immediately. Send resolves the npub when it writes the actual mention. */
@Composable
internal fun rememberAgentMessageTarget(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): AgentMessageTarget {
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    val pinned = appState.agentShortcutPinned(account, group)
    val prefs = appState.agentMessageTargetPreferences
    val stored = prefs.targetPubkeyHex(account, group)
    val target =
        remember(appState, controller, account, group) {
            val initial = eligibleControllerTargetHex(controller, pinned, stored, includeWhileEditing = true)
            AgentMessageTarget(initial) { updated ->
                if (!controller.isDirectConversation) {
                    appState.agentMessageTargetPreferences.updateTarget(
                        account,
                        group,
                        updated,
                    )
                }
            }
        }
    val isDirect = controller.isDirectConversation
    val viewerHex = controller.conversationAccountIdHex
    val memberIds = remember(controller.members) { controller.members.map { it.memberIdHex } }
    val blocks = appState.runtimeMirrors.blocks
    LaunchedEffect(
        appState,
        controller,
        account,
        group,
        pinned,
        isDirect,
        viewerHex,
        appState.runtimeGeneration,
        blocks.revision,
        blocks.accountRef,
    ) {
        val saved = prefs.targetPubkeyHex(account, group)
        val isSelf = saved != null && saved.equals(viewerHex, ignoreCase = true)
        if (!pinned || isSelf) prefs.clearGroup(account, group)
        val current = prefs.targetPubkeyHex(account, group)
        target.restore(eligibleControllerTargetHex(controller, pinned, current, includeWhileEditing = true))
    }
    if (shouldClearDepartedTarget(stored, controller.hasVerifiedRoster(), memberIds)) {
        SideEffect { target.clearDeparted(stored, prefs, account, group) }
    }
    return target
}

/** Clears the departed agent if a more recent selection has not replaced it. */
private fun AgentMessageTarget.clearDeparted(
    stored: String?,
    prefs: AgentMessageTargetPreferences,
    account: String?,
    group: String,
) {
    if (prefs.targetPubkeyHex(account, group) == stored) {
        prefs.clearGroup(account, group)
        restore(null)
    }
}

/** True when a targeted agent is missing from a loaded, non-empty committed group roster. */
internal fun shouldClearDepartedTarget(
    targetPubkeyHex: String?,
    membersLoaded: Boolean,
    memberIdsHex: List<String>,
): Boolean {
    if (targetPubkeyHex == null || !membersLoaded || memberIdsHex.isEmpty()) return false
    return memberIdsHex.none { it.equals(targetPubkeyHex, ignoreCase = true) }
}

/**
 * The agents a chat has shown so far plus those in the loaded [window]. A history jump that loads only other agents
 * keeps the earlier ones, so a picked agent stays a known target.
 */
internal fun seenAgents(
    seen: List<String>,
    window: List<String>,
): List<String> = (seen + window).distinct()
