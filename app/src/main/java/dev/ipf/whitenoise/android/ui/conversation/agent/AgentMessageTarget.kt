package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.agentShortcutPinned
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * The agent the viewer's messages go to in a group chat, picked in the composer's agent menu. Agents in a group hear
 * only messages that mention them or reply to them, so each typed message is sent with the agent's mention first. The
 * choice persists per chat on this device until cleared, switched to another agent, the Agent shortcut is unpinned, or
 * the agent leaves the group; nothing reaches the group until a message is sent.
 */
@Stable
internal class AgentMessageTarget(
    initial: TargetAgent? = null,
    private val onChange: (TargetAgent?) -> Unit = {},
) {
    private var selectionToken = 0L

    /** The picked agent, or null while messages are sent as typed. */
    var agent by mutableStateOf(initial)
        private set

    /** Whether [pubkeyHex] is the picked agent, in any case. */
    fun targets(pubkeyHex: String): Boolean = agent?.pubkeyHex.equals(pubkeyHex, ignoreCase = true)

    /** Picks the agent, or clears the choice when it is already picked. Blank npubs never clear another agent. */
    fun toggle(
        pubkeyHex: String,
        npub: String,
    ) {
        selectionToken++
        val next =
            when {
                targets(pubkeyHex) -> null
                npub.isBlank() -> return
                else -> TargetAgent(pubkeyHex, npub)
            }
        if (next != agent) {
            agent = next
            onChange(next)
        }
    }

    /**
     * Toggles [pubkeyHex], resolving its npub off-main on a cold cache behind a latest-tap token so
     * tapping an uncached agent preserves any existing selection until resolution succeeds.
     */
    fun toggleAsync(
        pubkeyHex: String,
        appState: WhiteNoiseAppState,
        scope: CoroutineScope,
        isCurrent: () -> Boolean = { true },
    ) {
        val token = ++selectionToken
        if (targets(pubkeyHex)) {
            clear()
            return
        }
        val cached = appState.profiles.cachedNpub(pubkeyHex)
        if (cached != null) {
            toggle(pubkeyHex, cached)
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val resolved = appState.resolveNpubForDisplay(pubkeyHex)
            if (isCurrent() && selectionToken == token && resolved.isNotBlank()) {
                toggle(pubkeyHex, resolved)
            }
        }
    }

    /** Drops the choice and notifies persistence, so messages are sent as typed again. */
    fun clear() {
        selectionToken++
        if (agent != null) {
            agent = null
            onChange(null)
        }
    }

    /** Restores a previously persisted target into memory without re-writing preferences. */
    internal fun restore(restored: TargetAgent) {
        selectionToken++
        agent = restored
    }

    /** Clears only in-memory state without touching stored preferences. */
    internal fun reset() {
        selectionToken++
        agent = null
    }
}

/**
 * Remembers the chat's persisted [AgentMessageTarget] for [controller], resolves its npub off the main thread, and
 * clears it if the Agent shortcut is unpinned or the targeted agent leaves the committed group roster.
 */
@Composable
internal fun rememberAgentMessageTarget(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): AgentMessageTarget {
    val target =
        remember(appState, controller) {
            AgentMessageTarget { updated ->
                if (!controller.isDirectConversation) {
                    appState.agentMessageTargetPreferences.updateTarget(
                        controller.conversationAccountRef,
                        controller.group.groupIdHex,
                        updated?.pubkeyHex,
                    )
                }
            }
        }
    val pinned = appState.agentShortcutPinned(controller.conversationAccountRef, controller.group.groupIdHex)
    val isDirect = controller.isDirectConversation
    val viewerHex = controller.conversationAccountIdHex
    val memberIds = remember(controller.members) { controller.members.map { it.memberIdHex } }
    val blocks = appState.runtimeMirrors.blocks
    LaunchedEffect(
        appState,
        controller,
        pinned,
        isDirect,
        viewerHex,
        appState.runtimeGeneration,
        blocks.revision,
        blocks.accountRef,
    ) {
        syncPersistedAgentTarget(appState, controller, target, pinned)
    }
    if (shouldClearDepartedTarget(target.agent?.pubkeyHex, controller.membersLoaded, memberIds)) {
        SideEffect { target.clear() }
    }
    return target
}

/** Syncs persisted target preferences with pin/block state, resolving stored agent npubs off-main. */
private suspend fun syncPersistedAgentTarget(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    target: AgentMessageTarget,
    pinned: Boolean,
) {
    val prefs = appState.agentMessageTargetPreferences
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    val storedHex = if (pinned && !controller.isDirectConversation) prefs.targetPubkeyHex(account, group) else null
    val isSelf = storedHex != null && storedHex.equals(controller.conversationAccountIdHex, ignoreCase = true)
    val blockedOrUnresolved =
        storedHex != null &&
            (account == null || appState.runtimeMirrors.blocks.isBlockedOrUnresolved(account, storedHex))
    when {
        !pinned || isSelf -> {
            target.reset()
            prefs.clearGroup(account, group)
        }
        storedHex == null || blockedOrUnresolved -> target.reset()
        !target.targets(storedHex) -> {
            val npub = appState.resolveNpubForDisplay(storedHex)
            if (npub.isNotBlank() && prefs.targetPubkeyHex(account, group) == storedHex) {
                target.restore(TargetAgent(storedHex, npub))
            }
        }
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

/** The picked agent's key and the npub its mention is written with. */
@Immutable
internal data class TargetAgent(
    val pubkeyHex: String,
    val npub: String,
)

/**
 * The agents a chat has shown so far plus those in the loaded [window]. A history jump that loads only other agents
 * keeps the earlier ones, so a picked agent stays a known target.
 */
internal fun seenAgents(
    seen: List<String>,
    window: List<String>,
): List<String> = (seen + window).distinct()
