package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.group.ChatDetailsDestination

/**
 * The only way to change the shell's route stack, which [ShellNavigator] owns. Each event names a user or system
 * intent, and [reduceShellRoute] applies it.
 *
 * Not carried by any event, because they are not route state: the Settings search origin (a screen-local
 * `rememberSaveable` marker in the Settings screen that keeps the search results open behind its result), the
 * just-created and DM-hint flags, conversation surface state such as Group Details itself (its screens above the
 * details list are entries, see [ShellRoute.ChatDetailsScreen]), and every transition
 * layer (pending open, exiting content, displaced controllers, routing overlays).
 */
internal sealed interface ShellNavEvent {
    /** Events that only move within the Settings section, which master ignores while no account owns the shell. */
    sealed interface SectionOnly : ShellNavEvent

    /** The user opens a conversation where they are: a list tap, a profile sheet, or a group they just created. */
    data class OpenConversation(
        val conversation: ShellRoute.Conversation,
    ) : ShellNavEvent

    /** A route jumps into a conversation and leaves Settings: a share, a playback return or the support chat. */
    data class JumpToConversation(
        val conversation: ShellRoute.Conversation,
    ) : ShellNavEvent

    /**
     * A notification tap commits its conversation in one atomic replace and leaves Settings. A re-land in the
     * conversation that is already open is the same event: it takes the fresh open context and row and keeps the
     * screens open above that conversation.
     */
    data class CommitNotificationRoute(
        val conversation: ShellRoute.Conversation,
    ) : ShellNavEvent

    /**
     * A provisional open is upgraded to its authoritative chat-list row [item], without navigating. [accountRef] is
     * the account whose chat list the row was read from: the row upgrades the open conversation only when that is the
     * conversation's own account and [groupIdHex] its group, so another account's row for a shared group never
     * replaces it.
     */
    data class ConversationRowReconciled(
        val accountRef: String?,
        val groupIdHex: String,
        val item: ChatListItem? = null,
    ) : ShellNavEvent

    /** The conversation saved before process death reopens once its account's local snapshot is authoritative. */
    data class RestoreSavedConversation(
        val conversation: ShellRoute.Conversation,
    ) : ShellNavEvent

    /**
     * A chat-details screen opens above the open conversation, replacing any open one. Without an open conversation
     * nothing changes.
     */
    data class OpenChatDetailsScreen(
        val destination: ChatDetailsDestination,
    ) : ShellNavEvent

    /** Chat details closed, so every screen it had open above the conversation goes with it. */
    data object CloseChatDetailsScreens : ShellNavEvent

    /** The open conversation closes and whatever section lies below it shows again. */
    data object CloseConversation : ShellNavEvent

    /** A system route drops everything for the chat list, as an app-update tap does. */
    data object ReturnToChats : ShellNavEvent

    /** Opens Settings at [detail] above the supplied [parents], or synthesizes its default path from Chats. */
    data class OpenSettings(
        val detail: SettingsDetail?,
        val parents: List<ShellRoute.Settings>? = null,
    ) : SectionOnly

    /**
     * The Settings screen moves to [detail] with its [arg], by a tap, a search jump or its own Back. [parents] are the
     * pages below it the person came through, home excluded, so Back returns to the page that opened it (#4095).
     * Null [parents] re-synthesize the fixed parents, as a deep link does.
     */
    data class ChangeSettingsDetail(
        val detail: SettingsDetail?,
        val arg: String? = null,
        val parents: List<ShellRoute.Settings>? = null,
    ) : SectionOnly

    /** Settings is left for the chat list. */
    data object ExitSettings : SectionOnly

    /** Diagnostics opens above the Settings screen it was reached from. */
    data object OpenDiagnostics : SectionOnly

    /** A plain pop of the top entry. From the root nothing is popped and the app is left, see [backLeavesApp]. */
    data object Back : ShellNavEvent

    /**
     * System Back delivered to one pane. On a phone and in the content pane it is a plain [Back]. In the list pane
     * beside an open conversation it pops the top of the section under that conversation, which stays open, as
     * Back from a Settings screen beside a conversation does on master.
     */
    data class BackFrom(
        val pane: ShellPane,
    ) : ShellNavEvent

    /**
     * The Activity's saved section and detail come back, as on a fresh holder or after process death. [chain] is the
     * saved Settings pages from the first below home to [detail], or null when none was saved.
     */
    data class SectionRestored(
        val section: MainSection,
        val detail: SettingsDetail?,
        val chain: List<ShellRoute.Settings>? = null,
    ) : ShellNavEvent

    /**
     * The shell's account-transition guard saw a real switch between two distinct accounts. The navigator never
     * decides whether a change counts as one. [earlyOpenRequestId] is 0 when no notification early open is active.
     */
    data class AccountSwitched(
        val previous: String,
        val current: String,
        val earlyOpenRequestId: Long,
    ) : ShellNavEvent

    /**
     * The route owner was rebound to another account or runtime. Only an exact notification-pinned route survives an
     * account replacement within the same runtime, as on master.
     */
    data class OwnerReplaced(
        val previousAccountRef: String?,
        val previousRuntimeGeneration: Int?,
        val accountRef: String,
        val runtimeGeneration: Int,
    ) : ShellNavEvent

    /** The active account became null. Nothing is kept and nothing comes back if the same account returns. */
    data class OwnerLost(
        val runtimeGeneration: Int,
    ) : ShellNavEvent

    /** The Android task was removed while the process stays, which drops only the conversation. */
    data object TaskRemoved : ShellNavEvent

    /** The shell's process state was released: onboarding, a failed phase or an isolated test holder. */
    data object ShellReleased : ShellNavEvent
}

/** The two panes a Back can be delivered to. On a phone everything is in [Content] except the chat list itself. */
internal enum class ShellPane {
    /** The chat list and the Settings section that replaces it. */
    List,

    /** The conversation and every screen opened above it. */
    Content,
}

/**
 * The conversation someone asked to see with this event, or null. A restored or refreshed one is not asked for and
 * keeps the panes as they are.
 */
internal val ShellNavEvent.requestedConversation: ShellRoute.Conversation?
    get() =
        when (this) {
            is ShellNavEvent.OpenConversation -> conversation
            is ShellNavEvent.JumpToConversation -> conversation
            is ShellNavEvent.CommitNotificationRoute -> conversation
            else -> null
        }

/** The event's stable name for shadow records and debug logs, with no field values. */
internal val ShellNavEvent.eventName: String
    get() = javaClass.simpleName

/**
 * The shell's single route owner. It is process-retained through [MainShellProcessState], so like the selected
 * conversation on master it survives Activity recreation and app lock, and process death starts it empty. Only
 * [dispatch] changes the stack. Every other view of the route, the selected chat, its open context and the saved
 * section fields, is read from it.
 */
internal class ShellNavigator {
    private val stackState = mutableStateOf(CHATS_ROOT)
    private var stackListener: ((List<ShellRoute>) -> Unit)? = null

    /** The current route stack, read-only. Never empty, rooted at [ShellRoute.Chats]. */
    val stack: List<ShellRoute>
        get() = stackState.value

    /** The open conversation's chat-list row, or null while no conversation is open. */
    val selectedChat: State<ChatListItem?> = derivedStateOf { conversationRoot(stackState.value)?.item }

    /** The open conversation's open context, or the empty context while no conversation is open. */
    val selectedChatOpenContext: State<ConversationOpenContext> =
        derivedStateOf { conversationRoot(stackState.value)?.open ?: ConversationOpenContext() }

    /** Advances on every applied event, so a caller can tell whether its call path sent one. */
    var revision: Int = 0
        private set

    /** Advances on navigation events while a refreshed row keeps the existing destination owner. */
    var destinationRevision: Int = 0
        private set

    /** The name of the most recently applied event, for the route audit. */
    var lastEventName: String = "none"
        private set

    /** Applies [event] through the pure reducer, then hands the new stack to the attached persistence. */
    fun dispatch(event: ShellNavEvent) {
        stackState.value = reduceShellRoute(stackState.value, event)
        revision += 1
        if (event !is ShellNavEvent.ConversationRowReconciled) destinationRevision += 1
        lastEventName = event.eventName
        stackListener?.invoke(stackState.value)
    }

    /**
     * Makes [listener] the one persistence that sees every new stack. The newest Activity's section state replaces
     * the previous one, because only the live Activity's saved state can outlive this process.
     */
    fun attachPersistence(listener: (List<ShellRoute>) -> Unit) {
        stackListener = listener
    }

    /**
     * Detaches [listener] when it is still the attached persistence, as when its Activity's holder is cleared. A
     * newer holder's persistence is left in place, so a cleared holder can never take the stack's saving with it.
     */
    fun detachPersistence(listener: (List<ShellRoute>) -> Unit) {
        if (stackListener === listener) stackListener = null
    }
}
