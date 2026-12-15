package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/** Presentation-only scheduling; native rows and published lists remain owned by ChatsController. */
internal class ChatListPresentationLifetime(
    private val scope: CoroutineScope,
    private val publish: () -> Unit,
) {
    private var visible = true
    private var hostStarted = true
    private var pending = false
    private var scheduled: Job? = null
    private var cleared = false

    /** Coalesces folded updates without taking ownership of the controller's other scope jobs. */
    fun schedule() {
        if (cleared || scheduled != null) return
        scheduled =
            scope.launch {
                delay(RECOMPUTE_DEBOUNCE_MS)
                scheduled = null
                publish()
            }
    }

    /** Returning must publish synchronously before navigation compares its head snapshot. */
    fun setVisible(value: Boolean) {
        if (cleared || visible == value) return
        visible = value
        flushIfShown()
    }

    /**
     * A stopped or destroyed host Activity hides the list like navigation does, so background updates skip
     * visible publication and enrichment. Starting again publishes before the first resumed frame.
     */
    fun setHostStarted(value: Boolean) {
        if (cleared || hostStarted == value) return
        hostStarted = value
        flushIfShown()
    }

    /** Called after account unread publication, which must continue while the list is hidden. */
    fun beginVisiblePublication(): Boolean {
        if (cleared) return false
        scheduled?.cancel()
        scheduled = null
        pending = !shown
        return shown
    }

    /** Retires queued work from an old binding while preserving whether the screen is visible. */
    fun reset() {
        scheduled?.cancel()
        scheduled = null
        pending = false
    }

    /** Cancels only this lifetime's job; the controller separately disposes its shared scope. */
    fun clear() {
        cleared = true
        reset()
    }

    internal val isHostStarted: Boolean
        get() = hostStarted

    internal val isShown: Boolean
        get() = shown

    private val shown: Boolean
        get() = visible && hostStarted

    /** Publishes once on becoming shown when updates were folded or queued while hidden. */
    private fun flushIfShown() {
        if (shown && (pending || scheduled != null)) publish()
    }

    private companion object {
        const val RECOMPUTE_DEBOUNCE_MS = 16L
    }
}

/** Folder presentation switches sources without retiring account-owned mutations or reconnecting the account. */
internal class ChatFolderLiveSource {
    val complete = MutableStateFlow(false)

    /**
     * The selected folder's native query. Its windows open and close beside the plain ones without reopening them,
     * so its chats load beyond the plain windows (#3652).
     */
    val folder = MutableStateFlow<ChatFolderQuery?>(null)

    /** Retires the current receive pair promptly, awaiting cancellation before the owner closes its handles. */
    suspend fun receiveUntilChanged(
        expected: Boolean,
        receive: suspend () -> Unit,
    ): Boolean =
        coroutineScope {
            val stream =
                async {
                    receive()
                    false
                }
            val changed =
                async {
                    complete.first { it != expected }
                    true
                }
            try {
                select {
                    changed.onAwait { it }
                    stream.onAwait { it }
                }
            } finally {
                stream.cancel()
                changed.cancel()
            }
        }
}

/** Alternate folder ordering needs every native row; bounded recent windows remain the default. */
internal suspend fun ChatListLiveSubscriptions.openFolderSource(
    account: String,
    complete: Boolean,
): ChatListWindowSet =
    if (complete) {
        ChatListWindowSet.openComplete(account, requireNotNull(openPresentedChatList))
    } else {
        ChatListWindowSet.open(account, openPresentedChatList, openWindow = openChatListWindow)
    }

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
) {
    val open = liveSubscriptions.openChatListQueryWindow ?: return
    try {
        folderSource.folder.collectLatest { query ->
            replaceFolderWindows(null)
            applyChatListWindowRows(account, plain)
            if (query != null) keepFolderWindowsOpen(account, plain, ChatFolderWindows(query, open))
        }
    } finally {
        withContext(NonCancellable) { replaceFolderWindows(null) }
    }
}

/**
 * Opens [folder]'s windows, retrying while MarmotKit is not ready, and reopens them whenever their stream ends. No
 * folder failure escapes, so it can never end the plain windows' receive loop.
 */
@Suppress("TooGenericExceptionCaught") // A folder window failure of any kind falls back to the loaded rows.
private suspend fun ChatsController.keepFolderWindowsOpen(
    account: String,
    plain: ChatListWindowSet,
    folder: ChatFolderWindows,
) {
    var backoff = FOLDER_WINDOW_RETRY_INITIAL_MS
    while (!plain.closed) {
        val windows =
            try {
                ChatListWindowSet.openFolder(account, folder)
            } catch (_: MarmotKitException.ChatPresentationNotReady) {
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: Exception) {
                Log.w("DMChats", "${releaseFailureMarker("CHAT_FOLDER_WINDOW_OPEN", refused)} fallback=loaded_rows")
                return
            }
        if (windows != null) {
            val opened = SystemClock.elapsedRealtime()
            replaceFolderWindows(windows)
            applyChatListWindowRows(account, plain)
            runCatchingCancellable { windows.receive { _, _ -> applyChatListWindowRows(account, plain) } }
                .exceptionOrNull()
                ?.let { Log.w("DMChats", "${releaseFailureMarker("CHAT_FOLDER_WINDOW_RECEIVE", it)} reopening=true") }
            replaceFolderWindows(null)
            applyChatListWindowRows(account, plain)
            // A stream that ended quickly, or with an error, keeps backing off instead of reopening twice a second.
            val stable = SystemClock.elapsedRealtime() - opened >= FOLDER_WINDOW_STABLE_MS
            if (stable) backoff = FOLDER_WINDOW_RETRY_INITIAL_MS
        }
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(FOLDER_WINDOW_RETRY_MAX_MS)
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
