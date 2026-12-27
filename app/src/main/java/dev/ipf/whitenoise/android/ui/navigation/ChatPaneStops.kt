package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.ui.common.LocalWindowFolds
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout

/** The three places the divider between the chat list and the conversation can rest (#6449). */
internal enum class ChatPaneStop {
    /** The chat list fills the window. An open conversation stays selected behind it. */
    ListOnly,

    /** The chat list and the conversation share the window. */
    Both,

    /** The conversation fills the window, as on a phone held upright. */
    ConversationOnly,
}

/**
 * The single owner of the stop the person chose. The Activity's retained shell holder keeps it, so it survives
 * rotation, and it is never saved, so a fresh start shows both panes.
 */
@Stable
internal class ChatPaneStops {
    /** The chosen stop, which [chatPanes] turns into the panes the window can show. */
    var chosen by mutableStateOf(ChatPaneStop.Both)

    /** True while a finger holds the divider, when a pane that is hidden at rest can be partly on screen. */
    var dragging by mutableStateOf(false)

    /** Brings a hidden conversation on screen, as every way of opening a chat does. Both panes stay as they are. */
    fun revealConversation() {
        if (chosen == ChatPaneStop.ListOnly) chosen = ChatPaneStop.ConversationOnly
    }
}

/**
 * What the window shows. [room] says two panes fit, [visible] says which of them are on screen, and [offered] lists
 * the stops the divider can be moved to, empty when it has no handle. A window without [room] shows one pane, as a
 * phone held upright does.
 */
@Immutable
internal data class ChatPanes(
    val room: Boolean,
    val visible: ChatPaneStop,
    val offered: List<ChatPaneStop> = emptyList(),
) {
    /** The chat list and the conversation are side by side. */
    val both: Boolean get() = visible == ChatPaneStop.Both

    /** The chat list, or the section that replaces it, is on screen. */
    val listShown: Boolean get() = visible != ChatPaneStop.ConversationOnly

    /** The conversation pane is on screen. */
    val conversationShown: Boolean get() = visible != ChatPaneStop.ListOnly

    /** One pane fills a window that has room for both. */
    val oneOfTwo: Boolean get() = room && !both

    /** An open conversation arrives by sliding over the list, which is then its whole opening animation. */
    val chatSlides: Boolean get() = room && visible == ChatPaneStop.ConversationOnly
}

/**
 * Turns the [chosen] stop into visible panes. A window without [room] shows the conversation when one is open. A
 * half-open fold ([hinged]) keeps a pane on either side of the hinge. The conversation cannot fill the window while
 * none is open, so closing it there uncovers the chat list.
 */
internal fun chatPanes(
    chosen: ChatPaneStop,
    room: Boolean,
    hinged: Boolean,
    conversationOpen: Boolean,
): ChatPanes {
    val alone = if (conversationOpen) ChatPaneStop.ConversationOnly else ChatPaneStop.ListOnly
    return when {
        !room -> ChatPanes(room = false, visible = alone)
        hinged -> ChatPanes(room = true, visible = ChatPaneStop.Both)
        else ->
            ChatPanes(
                room = true,
                visible = if (chosen == ChatPaneStop.ConversationOnly) alone else chosen,
                offered = ChatPaneStop.entries.filter { conversationOpen || it != ChatPaneStop.ConversationOnly },
            )
    }
}

/**
 * The panes this window shows for the stop chosen in this holder. It is a state so the chat list's callbacks can read
 * the latest panes without capturing them, which would compose the list again on every open (#5987).
 */
@Composable
internal fun ChatPaneStops.currentPanes(conversationOpen: Boolean): State<ChatPanes> {
    val folds = LocalWindowFolds.current
    return rememberUpdatedState(
        chatPanes(
            chosen = chosen,
            room = listBesideConversation(LocalWindowLayout.current, folds),
            hinged = folds.upright.any { it.separating },
            conversationOpen = conversationOpen,
        ),
    )
}
