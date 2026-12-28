package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemTitle
import dev.ipf.whitenoise.android.core.referencesDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.LoadedFolderCount
import dev.ipf.whitenoise.android.state.LoadedFolderCounts
import dev.ipf.whitenoise.android.state.LoadedFolderInput
import dev.ipf.whitenoise.android.state.LoadedFolderOwner
import dev.ipf.whitenoise.android.state.LoadedFolderRequest
import dev.ipf.whitenoise.android.state.LoadedFolderRows
import dev.ipf.whitenoise.android.state.LoadedFolderTitles
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedUnnamedTitle
import dev.ipf.whitenoise.android.state.heldRowsMayMissChats
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import kotlinx.coroutines.flow.filterNotNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Folder counts as a screen may read them: MarmotKit's exact count at once, otherwise the latest evaluation of the
 * loaded rows. Reading one observes only the published counts, so rows that change no count recompose no reader.
 */
@Stable
internal class ChatFolderCountReader(
    private val request: LoadedFolderRequest?,
    private val counts: LoadedFolderCounts,
) {
    /** [folderId]'s count, or null without such a folder. Rows that may miss chats prove no exact count. */
    fun count(folderId: String): LoadedFolderCount? {
        val input = request?.folders?.get(folderId) ?: return null
        val latest = input.native ?: loadedCount(request, folderId, input)
        return latest?.let { if (input.rowsMayMissChats) it.copy(lowerBound = true) else it }
    }

    /**
     * The latest evaluation, which stays while a newer one runs. One that found no chat in other rows than the current
     * ones hides no folder that they fill: the first page of the current rows decides, also about rows that arrive
     * while the list still loads, and when the folder now asks for other chats. A chat that joins a complete list later
     * shows no empty folder until the worker finds that it belongs there.
     */
    private fun loadedCount(
        request: LoadedFolderRequest,
        folderId: String,
        input: LoadedFolderInput,
    ): LoadedFolderCount? {
        val latest = counts.latest(request.owner)[folderId] ?: return request.firstPageCount(folderId)
        if (latest.count.chats > 0 || latest.input.sameCountInputs(input)) return latest.count
        val page = request.firstPageCount(folderId)
        val earlier = latest.input
        val loadedMore = earlier.listLoading && input.rows.grewSince(earlier.rows, input.rule)
        val stillEmpty = page?.chats == 0 && !loadedMore && input.asksForSameChats(earlier)
        return if (stillEmpty) latest.count else page
    }
}

/**
 * Keeps [folders]' counts over [rows] current while composed. The inputs are captured here and evaluated on a worker,
 * where inputs that change during a round fold into one more round with the newest ones. Every surface of
 * [controller]'s list shares its counts, so reopening one shows them on its first frame. Rows the unread filter
 * narrowed are counted apart, and neither scope's counts stand in for the other's. Only the first page of an account's
 * chats is counted here, for a folder without counted chats, so the list's first frame already has its chips.
 */
@Composable
internal fun rememberChatFolderCounts(
    appState: WhiteNoiseAppState,
    controller: ChatsController?,
    accountRef: String?,
    folders: List<ChatFolder>,
    storeState: Any,
    rows: LoadedFolderRows,
    loadedRowFolderIds: Set<String>,
    titles: LoadedFolderTitles,
): ChatFolderCountReader {
    val generation = appState.runtimeGeneration
    val owner = remember(accountRef, generation) { accountRef?.let { LoadedFolderOwner(it, generation) } }
    val boundAccount = controller?.boundAccountRef
    // Another account's rows, still held while a switch settles, never count for this one.
    val countable = owner?.takeIf { boundAccount == null || boundAccount == accountRef }
    val accountFacts = appState.smartFolderAccountFacts(accountRef)
    val rowsMayMissChats = controller?.heldRowsMayMissChats() == true
    val request =
        remember(
            countable,
            folders,
            storeState,
            rows,
            loadedRowFolderIds,
            titles,
            accountFacts,
            rowsMayMissChats,
            appState.chatFolderMembership?.folders,
        ) {
            countable?.let { counted ->
                val account = counted.accountRef
                val chatTitles = AccountChatTitles(appState, counted, titles.copy)
                val every =
                    LoadedFolderInput(
                        rows = rows,
                        rule = null,
                        manualChatIds = emptySet(),
                        excludedChatIds = emptySet(),
                        accountFacts = accountFacts,
                        listLoading = rowsMayMissChats,
                        titles = titles,
                    )
                LoadedFolderRequest(
                    owner = counted,
                    folders =
                        folders.associate { folder ->
                            val loadedRowsOnly = folder.id in loadedRowFolderIds
                            val input = every.copy(loadedRowsOnly = loadedRowsOnly, rowsMayMissChats = rowsMayMissChats)
                            folder.id to appState.folderInput(account, folder.id, input)
                        },
                    onCounted = chatTitles::requestMissingNames,
                    displayTitle = chatTitles::title,
                )
            }
        }
    val shared = controller?.folderMembership?.loadedCounts ?: remember { LoadedFolderCounts() }
    // Starts empty each time the filter is turned on, so its first frame counts the chats that are unread now.
    val narrowed = remember(shared, rows.filtered) { LoadedFolderCounts() }
    val counts = if (rows.filtered) narrowed else shared
    val current by rememberUpdatedState(request)
    LaunchedEffect(counts, request?.owner) { counts.follow(snapshotFlow { current }.filterNotNull()) { current } }
    return remember(request, counts) { ChatFolderCountReader(request, counts) }
}

/** Fills [input] with [folderId]'s stored rule, manual chats and exclusions, and MarmotKit's count when it has one. */
private fun WhiteNoiseAppState.folderInput(
    accountRef: String,
    folderId: String,
    input: LoadedFolderInput,
): LoadedFolderInput {
    val rule = chatFolderPreferences.folderRule(accountRef, folderId)
    return input.copy(
        rule = rule,
        manualChatIds = chatFolderPreferences.membershipFor(accountRef, folderId),
        excludedChatIds = chatFolderPreferences.excludedChats(accountRef, folderId),
        rowsMayMissChats = input.loadedRowsOnly && input.rowsMayMissChats,
        titles = input.titles.takeIf { rule.referencesDisplayTitle() },
        native = nativeFolderMembership(accountRef, folderId)?.let { LoadedFolderCount(it.ids.size, it.unreadCount) },
    )
}

/**
 * Chat titles as [owner]'s list shows them, for a worker. They use that account's own nicknames, so a switch during a
 * round cannot mix in another account's. Reading one requests nothing: the names a round misses are requested after it,
 * while its account and runtime are still the current ones, and that request then stays with them.
 */
private class AccountChatTitles(
    private val appState: WhiteNoiseAppState,
    private val owner: LoadedFolderOwner,
    private val copy: GroupTitleCopy,
) {
    private val accountRef = owner.accountRef
    private val missingNames = ConcurrentHashMap.newKeySet<String>()

    /** The title of [item], from cached names only. */
    fun title(item: ChatListItem): String =
        chatListItemTitle(
            item = item,
            contactNickname = { appState.contactNicknameFor(accountRef, it) },
            memberTitle = { member ->
                appState.contactDisplayNameCachedOrNull(accountRef, member) ?: run {
                    missingNames += member
                    appState.profiles.cachedUnnamedTitle(member)
                }
            },
            copy = copy,
        )

    /** Requests the names that were missing, unless [owner] is no longer the current one. Called on the main thread. */
    fun requestMissingNames() {
        val missing = missingNames.toList()
        missingNames.clear()
        val current = appState.activeAccountRef == accountRef && appState.runtimeGeneration == owner.runtimeGeneration
        if (current) appState.requestProfiles(missing)
    }
}
