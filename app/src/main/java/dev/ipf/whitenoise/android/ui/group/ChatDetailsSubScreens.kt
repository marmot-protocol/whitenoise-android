package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** The chat-details screens that live on the shell's route stack, one level above the details list. */
internal enum class ChatDetailsDestination {
    /** The chat's relay list. */
    Relays,

    /** The developer tools screen with the chat's group identifiers and diagnostics. */
    GroupInfo,

    /** The chat's sounds and notifications screen. */
    NotificationSettings,

    /** Per-chat preferences and actions (notifications, scoped settings, folders, actions). */
    ChatSettings,

    /** Shared groups and group-creation actions for a direct message peer. */
    DmGroups,

    /** Group-wide policy, relays, linked devices and administration controls. */
    GroupManagement,

    /** The group's encrypted-media servers. */
    MediaServers,
}

/**
 * Which chat-details screen is open above the details list. Inside the shell it is an entry on the route stack, so
 * it survives Activity recreation and app lock with the conversation and is dropped by process death and every
 * account change. Outside the shell it is local state, as it was before.
 */
internal interface ChatDetailsSubScreens {
    /** The open screen, or null while the details list itself shows. */
    val current: ChatDetailsDestination?

    /** Opens the signed-in account's relay settings when the surrounding shell can navigate there. */
    val onOpenAccountRelays: (() -> Unit)? get() = null

    /** Whether [destination] still owns the live screen, including while outgoing content is retained. */
    fun isActive(destination: ChatDetailsDestination): Boolean = current == destination

    /** Opens [destination] above the details list, replacing any open one. */
    fun open(destination: ChatDetailsDestination)

    /** Opens [child] from [parent] so [close] returns to [parent] before returning to the details list. */
    fun openChild(
        parent: ChatDetailsDestination,
        child: ChatDetailsDestination,
    ) = open(child)

    /** Closes the open screen, returning to its parent hub if opened via [openChild], else the details list. */
    fun close()
}

/** The shell's route-stack backed screens for the conversation being composed, or null outside the shell. */
internal val LocalChatDetailsSubScreens = staticCompositionLocalOf<ChatDetailsSubScreens?> { null }

/** The shell's screens when it provides them, else composition-local ones that reset with [key]. */
@Composable
internal fun rememberChatDetailsSubScreens(key: Any): ChatDetailsSubScreens {
    val shell = LocalChatDetailsSubScreens.current
    return remember(key, shell) {
        NestedChatDetailsSubScreens(shell ?: LocalChatDetailsSubScreenState())
    }
}

/**
 * Wraps a 1-slot [ChatDetailsSubScreens] delegate with single-step parent return for Layer 2 → Layer 3 routes.
 * [returnParent] is intentionally composition-scoped (cleared on recreation and app lock) to preserve the 1-slot
 * shell stack and [ShellLiftedChatDetailsScreenContractTest].
 */
private class NestedChatDetailsSubScreens(
    private val delegate: ChatDetailsSubScreens,
) : ChatDetailsSubScreens {
    private var returnParent: ChatDetailsDestination? = null

    override val current: ChatDetailsDestination?
        get() = delegate.current.also { if (it == null) returnParent = null }

    override val onOpenAccountRelays: (() -> Unit)? get() = delegate.onOpenAccountRelays

    override fun isActive(destination: ChatDetailsDestination): Boolean = delegate.isActive(destination)

    override fun open(destination: ChatDetailsDestination) {
        returnParent = null
        delegate.open(destination)
    }

    override fun openChild(
        parent: ChatDetailsDestination,
        child: ChatDetailsDestination,
    ) {
        returnParent = parent
        delegate.open(child)
    }

    override fun close() {
        val parent = returnParent
        if (parent != null && delegate.current != null && delegate.current != parent) {
            returnParent = null
            delegate.open(parent)
        } else {
            returnParent = null
            delegate.close()
        }
    }
}

/** Chat-details screens held in composition, for group details composed outside the shell. */
private class LocalChatDetailsSubScreenState : ChatDetailsSubScreens {
    override var current: ChatDetailsDestination? by mutableStateOf(null)
        private set

    /** Shows [destination]. */
    override fun open(destination: ChatDetailsDestination) {
        current = destination
    }

    /** Returns to the details list. */
    override fun close() {
        current = null
    }
}
