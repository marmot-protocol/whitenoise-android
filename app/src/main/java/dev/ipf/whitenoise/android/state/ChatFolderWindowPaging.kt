package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** Retry spacing while MarmotKit is still preparing the presentation a folder window's query reads. */
private const val FOLDER_WINDOW_RETRY_INITIAL_MS = 500L
private const val FOLDER_WINDOW_RETRY_MAX_MS = 5_000L

/** How long a folder stream must stay open before its next reopen starts again from the shortest retry delay. */
private const val FOLDER_WINDOW_STABLE_MS = 10_000L

/**
 * Keeps the selected folder's own windows open beside [plain] until cancelled (#3652). Each folder change closes the
 * previous folder windows and opens the new ones without touching the plain windows. A folder whose presentation is
 * not ready yet retries with backoff, an ended folder stream reopens, and a refused query leaves the folder on the
 * loaded rows its members match. Every change republishes the merged rows through [plain]'s frame guard.
 */
internal suspend fun ChatsController.runFolderWindows(
    account: String,
    plain: ChatListWindowSet,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val open = liveSubscriptions.openChatListQueryWindow ?: return
    var owned: ChatListWindowSet? = null
    var ownedQuery: ChatFolderQuery? = null
    try {
        folderSource.folder.collectLatest { query ->
            val keepUntilReplaced = query != null && query.sameLogicalFolder(ownedQuery)
            if (!keepUntilReplaced) {
                clearOwnedFolderWindows(owned)
                owned = null
                ownedQuery = null
                if (ownsPlain(plain)) applyChatListWindowRows(account, plain)
            }
            if (query != null) {
                keepFolderWindowsOpen(
                    account = account,
                    plain = plain,
                    folder = ChatFolderWindows(query, open),
                    ioDispatcher = ioDispatcher,
                    onInstalled = { installed ->
                        val previous = owned
                        owned = installed
                        ownedQuery = query
                        if (previous != null && previous !== installed && folderWindows !== previous) {
                            previous.close()
                        }
                    },
                    onCleared = { cleared ->
                        clearOwnedFolderWindows(cleared)
                        if (owned === cleared) {
                            owned = null
                            ownedQuery = null
                        }
                    },
                )
                // If opening a same-folder replacement was refused, drop the now-unwatched previous windows.
                if (owned != null && ownedQuery != query) {
                    clearOwnedFolderWindows(owned)
                    owned = null
                    ownedQuery = null
                    if (ownsPlain(plain)) applyChatListWindowRows(account, plain)
                }
            }
        }
    } finally {
        clearOwnedFolderWindows(owned)
    }
}

/**
 * Opens [folder]'s windows, retrying while MarmotKit is not ready, and reopens them whenever their stream ends. No
 * folder failure escapes, so it can never end the plain windows' receive loop.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught") // A folder window failure falls back to loaded rows.
private suspend fun ChatsController.keepFolderWindowsOpen(
    account: String,
    plain: ChatListWindowSet,
    folder: ChatFolderWindows,
    ioDispatcher: CoroutineDispatcher,
    onInstalled: (ChatListWindowSet) -> Unit,
    onCleared: (ChatListWindowSet) -> Unit,
) {
    var backoff = FOLDER_WINDOW_RETRY_INITIAL_MS
    while (ownsPlain(plain)) {
        val windows =
            try {
                ChatListWindowSet.openFolder(account, folder, ioDispatcher)
            } catch (_: MarmotKitException.ChatPresentationNotReady) {
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: Exception) {
                Log.w("DMChats", "${releaseFailureMarker("CHAT_FOLDER_WINDOW_OPEN", refused)} fallback=loaded_rows")
                return
            }
        if (windows != null) {
            if (!ownsPlain(plain)) {
                windows.close()
                return
            }
            val opened = SystemClock.elapsedRealtime()
            replaceFolderWindows(windows)
            onInstalled(windows)
            applyChatListWindowRows(account, plain)
            runCatchingCancellable { windows.receive { _, _ -> applyChatListWindowRows(account, plain) } }
                .exceptionOrNull()
                ?.let { Log.w("DMChats", "${releaseFailureMarker("CHAT_FOLDER_WINDOW_RECEIVE", it)} reopening=true") }
            onCleared(windows)
            if (ownsPlain(plain)) applyChatListWindowRows(account, plain)
            // A stream that ended quickly, or with an error, keeps backing off instead of reopening twice a second.
            val stable = SystemClock.elapsedRealtime() - opened >= FOLDER_WINDOW_STABLE_MS
            if (stable) backoff = FOLDER_WINDOW_RETRY_INITIAL_MS
        }
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(FOLDER_WINDOW_RETRY_MAX_MS)
    }
}

/** Whether [plain] is still open and installed as the controller's active plain window set. */
private fun ChatsController.ownsPlain(plain: ChatListWindowSet): Boolean = !plain.closed && chatListWindows === plain

/** Clears [owned] from [ChatsController.folderWindows] only when still installed; otherwise closes [owned] directly. */
private fun ChatsController.clearOwnedFolderWindows(owned: ChatListWindowSet?) {
    if (owned == null) return
    if (folderWindows === owned) {
        replaceFolderWindows(null)
    } else {
        owned.close()
    }
}

/**
 * Loads the next page of the selected folder's own windows, in every view it covers that has more; false when the
 * folder has no windows open or nothing newer was installed.
 */
suspend fun ChatsController.loadMoreFolderChats(): Boolean {
    val windows = folderWindows?.takeUnless { it.closed } ?: return false
    val paged =
        CHAT_LIST_WINDOW_VIEWS
            .filter { windows.hasMoreAfter(it, folder = true) }
            .count { windows.pageForward(it, folder = true) != null }
    if (paged > 0) republishWithFolderRows()
    return paged > 0
}

/** Reports the folder chat the user sees to the folder window holding it, so a capped window can page past it. */
suspend fun ChatsController.reportVisibleFolderChat(groupIdHex: String) {
    val windows = folderWindows?.takeUnless { it.closed } ?: return
    val view =
        CHAT_LIST_WINDOW_VIEWS.firstOrNull { view ->
            windows.installed(view, folder = true)?.rows?.any { it.row.groupIdHex == groupIdHex } == true
        }
    if (view != null && windows.setVisibleAnchor(view, groupIdHex, folder = true) != null) republishWithFolderRows()
}

/** Republishes the plain rows with the folder's, through the plain set's frame guard. */
private suspend fun ChatsController.republishWithFolderRows() {
    val plain = chatListWindows
    val account = accountRef
    if (plain != null && account != null) applyChatListWindowRows(account, plain)
}

/** Whether the selected folder's rows load through its own native windows rather than the plain ones. */
fun ChatsController.hasFolderWindows(): Boolean = folderWindowsOpen
