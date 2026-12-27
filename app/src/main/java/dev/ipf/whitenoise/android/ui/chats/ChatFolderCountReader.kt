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
import dev.ipf.whitenoise.android.state.chatMemberTitleForAccount
import dev.ipf.whitenoise.android.state.heldRowsMayMissChats
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import kotlinx.coroutines.flow.filterNotNull

/**
 * Folder counts as a screen may read them: MarmotKit's exact count at once, otherwise the latest evaluation of the
 * loaded rows. Reading one observes only the published counts, so rows that change no count recompose no reader.
 */
@Stable
internal class ChatFolderCountReader(
    private val request: LoadedFolderRequest?,
    private val counts: List<LoadedFolderCounts>,
    private val firstPage: Map<String, LoadedFolderCount>,
) {
    /** [folderId]'s count, or null until its first evaluation ends. Rows that may miss chats prove no exact count. */
    fun count(folderId: String): LoadedFolderCount? {
        val input = request?.folders?.get(folderId) ?: return null
        val latest =
            input.native ?: firstPage[folderId]
                ?: counts.firstNotNullOfOrNull { it.latest(request.owner)[folderId] }
        return latest?.let { if (input.rowsMayMissChats) it.copy(lowerBound = true) else it }
    }
}

/**
 * Keeps [folders]' counts over [rows] current while composed. The inputs are captured here and evaluated on a worker,
 * where inputs that change during a round fold into one more round with the newest ones. Every surface of
 * [controller]'s list shares its counts, so reopening one shows them on its first frame. Rows the unread filter
 * narrowed are counted apart, and never reach a surface that counts every row. Only the first page of an account's
 * chats is counted here, until the first round over them ends, so the list's first frame already has its chips.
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
                val every = LoadedFolderInput(rows, null, emptySet(), emptySet(), accountFacts, titles = titles)
                LoadedFolderRequest(
                    owner = counted,
                    folders =
                        folders.associate { folder ->
                            val loadedRowsOnly = folder.id in loadedRowFolderIds
                            val input = every.copy(loadedRowsOnly = loadedRowsOnly, rowsMayMissChats = rowsMayMissChats)
                            folder.id to appState.folderInput(account, folder.id, input)
                        },
                    displayTitle = appState.accountChatTitle(account, titles.copy),
                )
            }
        }
    val shared = controller?.folderMembership?.loadedCounts ?: remember { LoadedFolderCounts() }
    val narrowed = remember(shared) { LoadedFolderCounts() }
    val counts = if (rows.filtered) narrowed else shared
    val current by rememberUpdatedState(request)
    LaunchedEffect(counts, request?.owner) { counts.follow(snapshotFlow { current }.filterNotNull()) }
    val sources = remember(counts, shared) { listOf(counts, shared).distinct() }
    val counted = request?.let { current -> sources.any { it.hasCountedRows(current.owner) } } == true
    val firstPage = remember(request, counted) { request?.takeUnless { counted }?.firstPageCounts().orEmpty() }
    return remember(request, sources, firstPage) { ChatFolderCountReader(request, sources, firstPage) }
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
 * A chat's title as [accountRef]'s list shows it, for a worker. It names that account's own nicknames, so a switch
 * during a round cannot mix in another account's.
 */
private fun WhiteNoiseAppState.accountChatTitle(
    accountRef: String,
    copy: GroupTitleCopy,
): (ChatListItem) -> String =
    { item ->
        chatListItemTitle(
            item = item,
            contactNickname = { contactNicknameFor(accountRef, it) },
            memberTitle = { chatMemberTitleForAccount(accountRef, it) },
            copy = copy,
        )
    }
