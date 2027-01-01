package dev.ipf.whitenoise.android.ui.chats

import android.content.Intent
import android.content.res.Resources
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateSet
import androidx.compose.ui.focus.FocusRequester
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatListSelectAllScope
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.account.RetainedAccountAvatarPixels
import kotlinx.coroutines.CoroutineScope

/** The chat screen's own operations that its rows and bars call. */
internal interface ChatsScreenActions {
    fun pinnedIndexOf(item: ChatListItem): Int?

    fun clearChatSelection()

    fun recordOpenedSearch(entry: GlobalSearchRecent)

    fun presentVisibleListProfile(npub: String)
}

/** The id a row of [item] uses while the list shows it. Search compares ids across sources, so it folds them. */
internal fun chatListRowId(
    item: ChatListItem,
    searchActive: Boolean,
): String = if (searchActive) canonicalChatListGroupId(item.id) else item.id

/** Only Back and folder taps claim navigation. Dropping a deleted folder just reconciles the list. */
@Composable
internal fun rememberFolderChoice(
    folders: List<ChatFolder>,
    selected: String?,
    onNavigation: () -> Unit,
    select: (String?) -> Unit,
): (String?) -> Unit {
    LaunchedEffect(folders, selected) {
        if (selected != null && folders.none { it.id == selected }) select(null)
    }
    return { id ->
        onNavigation()
        select(id)
    }
}

/** Preserve the visible picker while routing selection and activation to the latest callbacks. */
@Composable
internal fun rememberChatListAccountSheets(
    runtime: Int,
    onAccepted: () -> Unit,
    onActivated: () -> Unit,
): ChatListAccountSheets {
    val accepted = rememberUpdatedState(onAccepted)
    val activated = rememberUpdatedState(onActivated)
    return remember(runtime) { ChatListAccountSheets({ accepted.value() }, { activated.value() }) }
}

/**
 * Returns one instance for the life of the screen that forwards each call to [latest].
 *
 * The screen builds [latest] on every composition. Passing a reference to each local function
 * instead would make the compiler memoize every one against everything it captures, all inside
 * the screen's single composable method.
 */
@Composable
internal fun rememberLatestChatsScreenActions(latest: ChatsScreenActions): ChatsScreenActions {
    val current = rememberUpdatedState(latest)
    return remember(current) { LatestChatsScreenActions(current) }
}

private class LatestChatsScreenActions(
    private val current: State<ChatsScreenActions>,
) : ChatsScreenActions {
    override fun pinnedIndexOf(item: ChatListItem): Int? = current.value.pinnedIndexOf(item)

    override fun clearChatSelection() = current.value.clearChatSelection()

    override fun recordOpenedSearch(entry: GlobalSearchRecent) = current.value.recordOpenedSearch(entry)

    override fun presentVisibleListProfile(npub: String) = current.value.presentVisibleListProfile(npub)
}

// The chat screen owns every value and state below; these holders only carry them into its rows and bars. A
// `MutableState` is read or written where the row or bar uses it, never when the holder is built.

/** The screen's owners and the chats it lists now, as its rows and bars see them. */
@Stable
internal data class ChatListScreenInputs(
    val appState: WhiteNoiseAppState,
    val controller: ChatsController,
    val stateBatch: ChatListStateBatch,
    val chatListActions: ChatListActions,
    val visibleChatIds: Set<String>,
    val selectedFolder: ChatFolder?,
    val groupTitleCopy: GroupTitleCopy,
)

/** The selection and the confirmations it opens. */
@Stable
internal data class ChatListSelectionInputs(
    val selectionMode: Boolean,
    val selectedChatIds: SnapshotStateSet<String>,
    val completeSelection: MutableState<ChatListCompleteSelection?>,
    val leavingAndDeleting: SnapshotStateSet<String>,
    val pendingBulkDelete: MutableState<PendingLocalChatDelete?>,
    val pendingLeaveAndDelete: MutableState<PendingChatDeparture?>,
    val pendingAbandonment: MutableState<PendingChatAbandonment?>,
)

/** What each chat row reads beyond the screen and selection: the context menu and drag selection. */
@Stable
internal data class ChatListRowInputs(
    val screen: ChatListScreenInputs,
    val selection: ChatListSelectionInputs,
    val searchActive: Boolean,
    /** Whether the list takes taps, holds and swipes now. Asked when one lands, so no row runs when it changes. */
    val acceptsInput: () -> Boolean,
    val actionMenuOwner: ChatContextMenuOwner,
    val actionSheetChatId: MutableState<String?>,
    val chatDragSelection: ChatListDragSelection,
    val chatNavigation: ChatListNavigation,
    val searchViewport: GlobalSearchViewport?,
)

/** The selected chats as the selection bar's actions see them. */
@Stable
internal data class ChatListSelectionBarInputs(
    val screen: ChatListScreenInputs,
    val selection: ChatListSelectionInputs,
    val selectedVisibleItems: List<ChatListItem>,
    val selectionBeyondLoaded: Boolean,
    val selectionResolving: Boolean,
    val resolvedCompleteSelection: ChatListCompleteSelection?,
    val selectionActions: ChatListSelectionActions,
    val bulkArchiveAction: ChatListBulkArchiveAction,
    val completeSelectAllScope: ChatListSelectAllScope?,
    val scope: CoroutineScope,
    val resources: Resources,
)

/** The account, search and filter header's inputs. */
@Stable
internal data class ChatListTopBarInputs(
    val appState: WhiteNoiseAppState,
    val controller: ChatsController,
    val stateBatch: ChatListStateBatch,
    val selectionMode: Boolean,
    val accountSheets: ChatListAccountSheets,
    val retainedAccountAvatars: RetainedAccountAvatarPixels?,
    val searchOpen: Boolean,
    val searchQuery: String,
    val searchFocusRequester: FocusRequester,
    val globalSearchState: GlobalSearchState,
    val onGlobalSearchStateChange: ((GlobalSearchState) -> GlobalSearchState) -> Unit,
    val switchAccount: (String) -> Unit,
    val onQuickSwitchToAccount: ((String) -> Unit)?,
    val voiceSearchLauncher: ActivityResultLauncher<Intent>,
    val onOpenSettings: () -> Unit,
    val selfLabel: String,
)
