package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.group.ChatDetailsDestination
import dev.ipf.whitenoise.android.ui.group.ChatDetailsSubScreens

/**
 * Chat-details screens on the route stack, for the conversation of [accountRef] and [groupIdHex]. While that
 * conversation is the stack's root this reads and changes the stack. Once it is not, as while the conversation is
 * leaving the screen, it keeps answering the screen it last showed, so the outgoing content does not change mid-exit.
 */
internal class ShellChatDetailsSubScreens(
    private val holder: MainShellStateHolder,
    private val accountRef: String,
    private val groupIdHex: String,
    openAccountRelays: (() -> Unit)? = null,
) : ChatDetailsSubScreens {
    private var lastShown: ChatDetailsDestination? = null

    /** Whether this conversation is the stack's conversation root. */
    val ownsRoot: Boolean
        get() =
            conversationRoot(holder.shellNavigator.stack)?.isSameChat(accountRef, groupIdHex) ?: false

    /** The open chat-details screen of this conversation, or the one it last showed once it has left the root. */
    override val current: ChatDetailsDestination?
        get() {
            if (!ownsRoot) return lastShown
            val top = holder.shellNavigator.stack.last() as? ShellRoute.ChatDetailsScreen
            return top?.destination.also { lastShown = it }
        }

    override val onOpenAccountRelays: (() -> Unit)? =
        openAccountRelays?.let { open -> { if (ownsRoot) open() } }

    override fun isActive(destination: ChatDetailsDestination): Boolean = ownsRoot && current == destination

    /** Puts [destination] on the stack above this conversation. */
    override fun open(destination: ChatDetailsDestination) {
        if (ownsRoot) holder.dispatchShellNav(ShellNavEvent.OpenChatDetailsScreen(destination))
    }

    /** Pops the open screen, as system Back in the conversation's pane does. */
    override fun close() {
        if (ownsRoot && holder.shellNavigator.stack.last() is ShellRoute.ChatDetailsScreen) {
            holder.dispatchShellNav(ShellNavEvent.BackFrom(ShellPane.Content))
        }
    }
}

/**
 * The stack-backed chat-details screens for one composed conversation. When that conversation's details close by
 * any path (Back, a jump to a message, a rebuilt controller resetting its surface state) its screens are dropped
 * from the stack too, as master drops them with the details composition.
 */
@Composable
internal fun rememberShellChatDetailsSubScreens(
    holder: MainShellStateHolder,
    content: ConversationTransitionContent,
    appState: WhiteNoiseAppState,
    openAccountRelays: (List<ShellRoute.Settings>?) -> Unit,
): ShellChatDetailsSubScreens {
    val accountRef = content.accountRef
    val groupIdHex = content.chat.group.groupIdHex
    val playbackHost = LocalShellPlaybackHost.current
    val openCurrentAccountRelays by rememberUpdatedState(openAccountRelays)
    val currentSurface by rememberUpdatedState(content.surfaceState)
    val subScreens =
        remember(holder, accountRef, groupIdHex, appState, playbackHost) {
            ShellChatDetailsSubScreens(holder, accountRef, groupIdHex) {
                if (appState.activeAccountRef == accountRef && !appState.appLock.screenVisible) {
                    val origin = currentSurface
                    val revision = origin?.navigationRevision
                    playbackHost?.openRelayRecoveryAfterEditorExit(
                        holder = holder,
                        originStillCurrent = { currentSurface === origin && origin?.navigationRevision == revision },
                    ) { parents ->
                        openCurrentAccountRelays(parents)
                    }
                }
            }
        }
    val detailsOpen = content.surfaceState?.showDetails?.value ?: true
    val hasScreen = subScreens.ownsRoot && holder.shellNavigator.stack.last() is ShellRoute.ChatDetailsScreen
    LaunchedEffect(content.controller, detailsOpen) {
        if (!detailsOpen) content.controller.unsavedEdits.group = null
    }
    LaunchedEffect(subScreens, detailsOpen, hasScreen) {
        if (!detailsOpen && hasScreen && subScreens.ownsRoot) {
            holder.dispatchShellNav(ShellNavEvent.CloseChatDetailsScreens)
        }
    }
    return subScreens
}
