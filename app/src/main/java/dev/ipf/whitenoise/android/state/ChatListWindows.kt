package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListViewQueryFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PresentedChatRowFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** The window handle opened for each rendered window. */
private typealias OpenedWindows = Map<ChatListWindowKey, ChatListWindowHandle>

/** Each window's first complete replacement, consumed once when the set opens. */
private typealias InitialReplacements = Map<ChatListWindowKey, ChatListWindowSnapshotFfi>

/** One window in a set: a plain view, or the selected folder's native query over that view (#3652). */
internal data class ChatListWindowKey(
    val view: ChatListViewFfi,
    val folder: Boolean = false,
)

/** The selected folder's native query and the opener for its windows, one per view the folder covers. */
internal class ChatFolderWindows(
    val query: ChatFolderQuery,
    val open: suspend (account: String, query: ChatListViewQueryFfi) -> ChatListWindowHandle,
)

/** The MDK chat-list views whose rows the app renders: active chats, archived chats and departed groups. */
internal val CHAT_LIST_WINDOW_VIEWS = listOf(ChatListViewFfi.CHATS, ChatListViewFfi.ARCHIVED, ChatListViewFfi.LEFT)

/** Ends the current window set so the controller's bounded reconnect path obtains a new authoritative frame. */
internal class IncompleteChatListReplacement : IllegalStateException("incomplete active chat-list replacement")

internal fun requireCompleteChatListWindowRows(complete: Boolean) {
    if (!complete) throw IncompleteChatListReplacement()
}

/** One window set's frame revision, naming which bounded window a published projection came from (#3555). */
internal data class ChatListFrameMark(
    val windows: ChatListWindowSet,
    val revision: Long,
    val observedSequence: ULong? = null,
)

internal enum class ChatListHeadReadiness { Presented, Retry, Retired }

internal data class ChatListWindowPosition(
    val sequence: ULong,
    val revision: Long,
    val headSinceRevision: Long?,
)

internal data class ChatListHeadTarget(
    val mark: ChatListFrameMark,
    val needsReturn: Boolean,
)

/** A merged row snapshot bound to the replacement that produced it. */
internal data class ChatListFrame(
    val rows: List<PresentedChatRowFfi>,
    val revision: Long,
) {
    /**
     * These rows, then any row of the selected folder's [folder] windows they do not already hold, so a folder chat
     * beyond the plain windows still reaches every screen that reads the merged list. The revision stays this
     * frame's, since the plain set's guard decides what may publish.
     */
    fun withFolder(folder: ChatListWindowSet?): ChatListFrame {
        val extra = folder?.takeUnless { it.closed }?.frame()?.rows ?: return this
        val held = rows.mapTo(HashSet()) { it.row.groupIdHex }
        return copy(rows = rows + extra.filter { held.add(it.row.groupIdHex) })
    }
}

/**
 * One account's bounded live chat-list windows, merged into the single row set [ChatsController] renders.
 * The window owns the frame-revision guard as well as native handles and paging.
 *
 * Each view owns a native handle, a [ChatListWindowCursor] and its newest installed replacement. A
 * command result and its stream echo are deduplicated by sequence, a foreign generation ends the
 * receive loop so the controller reopens every window, and a stale or outside-anchor command is
 * dropped in favour of the newest installed state instead of being repeated.
 */
@Suppress("TooManyFunctions") // Native window operations and their atomic frame guard share one lifecycle.
internal class ChatListWindowSet private constructor(
    private val handles: OpenedWindows,
    initial: InitialReplacements,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val cursors = initial.mapValues { (_, snapshot) -> ChatListWindowCursor(snapshot) }
    private val installed = initial.toMutableMap()
    private val lifetime = ChatListWindowLifetime(handles, ioDispatcher)
    private val frameLock = lifetime.lock
    private var revision = 0L
    private val positions =
        initial.mapValuesTo(mutableMapOf()) { (_, snapshot) ->
            ChatListWindowPosition(snapshot.sequence, 0L, 0L.takeUnless { snapshot.hasMoreBefore })
        }
    private val commands = Mutex()
    private val forwardStalled = mutableSetOf<ChatListWindowKey>()

    val closed: Boolean get() = lifetime.closed

    /** Every retained row across the merged views, in view order. */
    val rows: List<PresentedChatRowFfi>
        get() = frame().rows

    /** Advances whenever this set installs a newer replacement, so a captured frame can tell it is stale. */
    val currentRevision: Long get() = synchronized(frameLock) { revision }

    /** Cursor and revision of [view]'s latest replacement, independent of updates to other views. */
    fun position(view: ChatListViewFfi): ChatListWindowPosition? = synchronized(frameLock) { positions[ChatListWindowKey(view)]?.takeUnless { closed } }

    /** Every installed window's rows in view order, the plain views' or, for a folder set, the folder's. */
    fun frame(): ChatListFrame =
        synchronized(frameLock) {
            val keys = CHAT_LIST_WINDOW_VIEWS.flatMap { listOf(ChatListWindowKey(it), ChatListWindowKey(it, true)) }
            ChatListFrame(keys.flatMap { installed[it]?.rows.orEmpty() }, revision)
        }

    /** Prevents a callback suspended during validation from publishing over a newer view's frame. */
    fun publishIfCurrent(
        frame: ChatListFrame,
        publish: (List<PresentedChatRowFfi>) -> Unit,
    ): Boolean =
        synchronized(frameLock) {
            if (closed || frame.revision != revision) return@synchronized false
            publish(frame.rows)
            true
        }

    fun isCurrent(frame: ChatListFrame): Boolean = synchronized(frameLock) { !closed && frame.revision == revision }

    /** Whether MDK retains rows beyond this view's window that a forward page can load. */
    fun hasMoreAfter(
        view: ChatListViewFfi,
        folder: Boolean = false,
    ): Boolean = installed(view, folder)?.hasMoreAfter == true

    /** Newest installed replacement for [view], or the folder's window over it, or null when it is not open. */
    fun installed(
        view: ChatListViewFfi,
        folder: Boolean = false,
    ): ChatListWindowSnapshotFfi? = synchronized(frameLock) { installed[ChatListWindowKey(view, folder)] }

    /**
     * Runs one receive loop per view until any stream ends or reports a foreign generation, then
     * cancels the siblings and rethrows the first failure. [onReplacement] runs on the caller's
     * dispatcher after each newer replacement has been installed. Mirrors runUntilFirstLiveSubscriptionEnds:
     * any sibling failure is recorded and rethrown once.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun receive(onReplacement: suspend (ChatListViewFfi, ChatListWindowSnapshotFfi) -> Unit) {
        supervisorScope {
            val ended = CompletableDeferred<Unit>()
            val failure = AtomicReference<Throwable?>(null)
            val jobs =
                handles.keys.map { key ->
                    val job =
                        launch(start = CoroutineStart.LAZY) {
                            try {
                                receiveView(key, onReplacement)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (throwable: Throwable) {
                                failure.compareAndSet(null, throwable)
                            }
                        }
                    job.invokeOnCompletion {
                        lifetime.unregisterReceiver(job)
                        ended.complete(Unit)
                    }
                    if (lifetime.registerReceiver(job)) job.start() else job.cancel()
                    job
                }
            ended.await()
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            failure.get()?.let { throw it }
        }
    }

    /**
     * Loads the next page of [view] when MDK retains more rows; null when nothing newer was installed.
     *
     * A capped window can only move forward past the row it is anchored on, so a page issued before the
     * reader's settled row has been reported may come back with the same rows (#2926). Such a no-progress
     * page parks forward demand for [view]: the missing input is the anchor, so the next anchor report
     * completes the parked page itself (see [setVisibleAnchor]), while a backward page or a return to top
     * moves the window instead. Replacements that merely refresh the retained rows leave the park in
     * place, because they cannot make a forward page progress either.
     */
    suspend fun pageForward(
        view: ChatListViewFfi,
        folder: Boolean = false,
    ): ChatListWindowSnapshotFfi? {
        val key = ChatListWindowKey(view, folder)
        val before = installed(view, folder)?.takeIf { it.hasMoreAfter && !isForwardStalled(key) } ?: return null
        val result =
            command(key) { handle, sequence ->
                if (!hasMoreAfter(view, folder)) return@command null
                handle.page(sequence, ChatListPageDirectionFfi.FORWARD, CHAT_LIST_WINDOW_PAGE_ROWS)
            }
        val after = installed(view, folder)
        val noProgress = after != null && after.sequence != before.sequence && after.sameRowsAs(before)
        if (result != null && noProgress) markForwardStalled(key)
        return result
    }

    /** Whether a no-progress forward page has parked [view]'s edge demand until an anchor report arrives. */
    fun isForwardStalled(view: ChatListViewFfi): Boolean = isForwardStalled(ChatListWindowKey(view))

    /** Whether a no-progress forward page has parked [key]'s edge demand. */
    private fun isForwardStalled(key: ChatListWindowKey): Boolean = synchronized(frameLock) { key in forwardStalled }

    /** Parks [key]'s forward demand until a viewport command supplies the anchor it lacked. */
    private fun markForwardStalled(key: ChatListWindowKey) {
        synchronized(frameLock) { forwardStalled += key }
        chatsDebug { "chat window forward page made no progress window=$key, waiting for an anchor report" }
    }

    /** Lifts the park after a viewport command moved [key]; true when demand had been parked. */
    private fun unparkForward(key: ChatListWindowKey): Boolean = synchronized(frameLock) { forwardStalled.remove(key) }

    /** Loads the preceding page of [view] when the retained window is no longer at the true top. */
    suspend fun pageBackward(
        view: ChatListViewFfi,
        folder: Boolean = false,
    ): ChatListWindowSnapshotFfi? {
        val key = ChatListWindowKey(view, folder)
        return command(key) { handle, sequence ->
            if (installed(view, folder)?.hasMoreBefore != true) return@command null
            handle.page(sequence, ChatListPageDirectionFfi.BACKWARD, CHAT_LIST_WINDOW_PAGE_ROWS)
        }?.also { unparkForward(key) }
    }

    /**
     * Reports the row the user sees so the window keeps it across replacements; null when unchanged.
     *
     * When a forward page had parked for want of this anchor, the same report completes that page: the
     * reader was at the retained end when the page made no progress, and only an anchored position lets
     * a capped window move forward. One page follows one report, so a second no-progress answer parks
     * demand again instead of looping.
     */
    suspend fun setVisibleAnchor(
        view: ChatListViewFfi,
        groupIdHex: String,
        folder: Boolean = false,
    ): ChatListWindowSnapshotFfi? {
        val key = ChatListWindowKey(view, folder)
        val anchored =
            command(key) { handle, sequence -> handle.setVisibleAnchor(sequence, groupIdHex) } ?: return null
        val completed = if (unparkForward(key)) pageForward(view, folder) else null
        return completed ?: anchored
    }

    /** Returns [view] to the top of the list and resumes following new activity. */
    suspend fun returnToTop(
        view: ChatListViewFfi,
        folder: Boolean = false,
        onDispatch: (ULong) -> Unit = {},
    ): ChatListWindowSnapshotFfi? {
        val key = ChatListWindowKey(view, folder)
        return command(key) { handle, sequence ->
            onDispatch(sequence)
            handle.returnToTop(sequence)
        }?.also { unparkForward(key) }
    }

    /** Retires immediately and cancels receive workers, including any callback running in one. */
    fun close() = lifetime.close()

    /** Waits for the finite native cleanup without delaying logical retirement. */
    suspend fun awaitReleased() = lifetime.awaitReleased()

    private suspend fun receiveView(
        key: ChatListWindowKey,
        onReplacement: suspend (ChatListViewFfi, ChatListWindowSnapshotFfi) -> Unit,
    ) {
        val cursor = cursors.getValue(key)
        while (!closed && currentCoroutineContextIsActive()) {
            val update = withContext(ioDispatcher) { lifetime.withHandle(key) { it.next() } } ?: return
            if (closed || cursor.requiresReopen(update)) return
            if (install(key, update)) onReplacement(key.view, update)
        }
    }

    // A stale sequence or an anchor outside the retained rows carries no detail worth surfacing: the
    // contract is to reassess from the newest installed replacement, which the receive loop delivers.
    // Native shutdown may precede Kotlin retirement. The receive loop owns reopening a closed
    // window; viewport commands have no result to publish and must not escape into UI effects.
    // Null therefore means the command was refused or issued nothing, never that it was answered.
    @Suppress("SwallowedException")
    private suspend fun command(
        key: ChatListWindowKey,
        block: suspend (ChatListWindowHandle, ULong) -> ChatListWindowSnapshotFfi?,
    ): ChatListWindowSnapshotFfi? =
        commands.withLock {
            val result =
                try {
                    withContext(ioDispatcher) {
                        lifetime.withHandle(key) { handle ->
                            val sequence = synchronized(frameLock) { cursors.getValue(key).sequence }
                            block(handle, sequence)
                        }
                    }
                } catch (stale: MarmotKitException.ChatWindowStale) {
                    null
                } catch (outside: MarmotKitException.ChatWindowAnchorOutside) {
                    null
                } catch (ended: MarmotKitException.ChatWindowClosed) {
                    null
                }
            // MDK publishes the answered frame to the stream before it replies, so the receive loop may
            // have installed this very frame already. The command still succeeded: callers re-apply the
            // installed rows, which is idempotent, and a parked forward page must not lose its anchor to it.
            // A result that arrives after retirement, or one older than the installed frame, is still dropped.
            result?.takeIf { install(key, it) || alreadyInstalled(key, it) }
        }

    /** Installs a newer same-generation replacement for [key] and bumps the frame revision; false for a duplicate. */
    private fun install(
        key: ChatListWindowKey,
        update: ChatListWindowSnapshotFfi,
    ): Boolean {
        val accepted =
            synchronized(frameLock) {
                if (closed || !cursors.getValue(key).accept(update)) return@synchronized false
                installed[key] = update
                revision++
                val headSince = (positions[key]?.headSinceRevision ?: revision).takeUnless { update.hasMoreBefore }
                positions[key] = ChatListWindowPosition(update.sequence, revision, headSince)
                true
            }
        if (!accepted) return false
        update.logWindowFrame(key.view, if (key.folder) "folder replace" else "replace")
        return true
    }

    /** Whether [update] is the very frame the receive loop already installed for a live [key]. */
    private fun alreadyInstalled(
        key: ChatListWindowKey,
        update: ChatListWindowSnapshotFfi,
    ): Boolean =
        synchronized(frameLock) {
            val current = installed[key]?.takeUnless { closed } ?: return@synchronized false
            current.sequence == update.sequence && current.subscriptionGeneration == update.subscriptionGeneration
        }

    companion object {
        /**
         * Opens every rendered view and consumes each initial replacement; closes all handles off-Main if any open
         * fails or cancels. When MarmotKit refuses the windows and [openFallback] is given, the set is built from
         * that single whole-list handle instead, so the account still gets a live chat list. The refusal is
         * logged as a release-safe marker because it is exactly the evidence a field report needs.
         * [ioDispatcher] runs the native window calls and cleanup; tests may pass one they drive.
         */
        @Suppress("SuspendFunInFinallySection") // closeHandlesOffMain runs cleanup under NonCancellable + ioDispatcher.
        suspend fun open(
            account: String,
            openFallback: (suspend (account: String) -> ChatListWindowHandle)? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            openWindow: suspend (account: String, view: ChatListViewFfi) -> ChatListWindowHandle,
        ): ChatListWindowSet {
            val handles = LinkedHashMap<ChatListWindowKey, ChatListWindowHandle>()
            var opened: ChatListWindowSet? = null
            var refusal: MarmotKitException? = null
            try {
                for (view in CHAT_LIST_WINDOW_VIEWS) handles[ChatListWindowKey(view)] = openWindow(account, view)
                opened = ChatListWindowSet(handles, initialReplacements(handles, ioDispatcher), ioDispatcher)
            } catch (refused: MarmotKitException) {
                refusal = refused
            } finally {
                if (opened == null) closeHandlesOffMain(handles.values, ioDispatcher)
            }
            if (opened != null) return opened
            val refused = checkNotNull(refusal)
            val fallback = openFallback ?: throw refused
            val marker = releaseFailureMarker("CHAT_LIST_WINDOW_OPEN", refused)
            Log.e("DMChats", "$marker fallback=presented_list")
            val whole = LinkedHashMap<ChatListWindowKey, ChatListWindowHandle>()
            return openOrClose(whole, ioDispatcher) {
                whole[ChatListWindowKey(ChatListViewFfi.CHATS)] = fallback(account)
                ChatListWindowSet(whole, initialReplacements(whole, ioDispatcher), ioDispatcher)
            }
        }

        /**
         * Opens the selected folder's own windows, one per view it covers, with their first replacements. The set
         * lives beside the plain one, so opening, failing or closing it never touches the plain windows. Any failure
         * or cancellation closes the handles opened so far off-Main and propagates, the caller decides whether to
         * retry.
         */
        suspend fun openFolder(
            account: String,
            folder: ChatFolderWindows,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ChatListWindowSet {
            val handles = LinkedHashMap<ChatListWindowKey, ChatListWindowHandle>()
            return openOrClose(handles, ioDispatcher) {
                for (view in folder.query.views) {
                    handles[ChatListWindowKey(view, folder = true)] = folder.open(account, folder.query.forView(view))
                }
                ChatListWindowSet(handles, initialReplacements(handles, ioDispatcher), ioDispatcher)
            }
        }

        /** One complete native stream replaces all bounded handles for an explicitly sorted folder. */
        suspend fun openComplete(
            account: String,
            open: suspend (String) -> ChatListWindowHandle,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ChatListWindowSet {
            val handles = LinkedHashMap<ChatListWindowKey, ChatListWindowHandle>()
            return openOrClose(handles, ioDispatcher) {
                handles[ChatListWindowKey(ChatListViewFfi.CHATS)] = open(account)
                ChatListWindowSet(handles, initialReplacements(handles, ioDispatcher), ioDispatcher)
            }
        }

        /** Runs [build] and closes every handle in [handles] off-Main if it fails or cancels. */
        @Suppress("SuspendFunInFinallySection") // closeHandlesOffMain runs cleanup under NonCancellable + ioDispatcher.
        private suspend inline fun openOrClose(
            handles: OpenedWindows,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            build: () -> ChatListWindowSet,
        ): ChatListWindowSet {
            var opened: ChatListWindowSet? = null
            try {
                return build().also { opened = it }
            } finally {
                if (opened == null) closeHandlesOffMain(handles.values, ioDispatcher)
            }
        }

        /** Releases [handles] under [NonCancellable] on [ioDispatcher] so cancellation never closes handles on Main. */
        private suspend fun closeHandlesOffMain(
            handles: Collection<ChatListWindowHandle>,
            ioDispatcher: CoroutineDispatcher,
        ) {
            if (handles.isEmpty()) return
            withContext(NonCancellable + ioDispatcher) {
                handles.forEach { handle -> runCatching { handle.close() } }
            }
        }

        private suspend fun initialReplacements(
            handles: OpenedWindows,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): InitialReplacements =
            handles.mapValues { (key, handle) ->
                withContext(ioDispatcher) { handle.snapshot() }.requireChatListWindowSnapshot().also { snapshot ->
                    snapshot.logWindowFrame(key.view, if (key.folder) "folder initial" else "initial")
                }
            }
    }
}

private suspend fun currentCoroutineContextIsActive(): Boolean = kotlinx.coroutines.currentCoroutineContext().isActive

/** Whether two replacements retain the same rows in the same order, ignoring per-row presentation. */
private fun ChatListWindowSnapshotFfi.sameRowsAs(other: ChatListWindowSnapshotFfi): Boolean =
    rows.size == other.rows.size &&
        rows.indices.all { index -> rows[index].row.groupIdHex == other.rows[index].row.groupIdHex }

internal const val CHAT_LIST_LOG_HASH_RADIX = 16

internal fun chatListLogHash(value: String): String = value.hashCode().toUInt().toString(CHAT_LIST_LOG_HASH_RADIX)

/** Debug-only numeric window diagnostics; no group IDs, titles, or message content. */
private fun ChatListWindowSnapshotFfi.logWindowFrame(
    view: ChatListViewFfi,
    phase: String,
) {
    chatsDebug {
        "chat window $phase view=$view generation=${chatListLogHash(subscriptionGeneration)} " +
            "sequence=$sequence rows=${rows.size} before=$hasMoreBefore after=$hasMoreAfter"
    }
}

/**
 * Loads the next page of active chats when the list reaches its end; false when no page was issued or
 * nothing newer was installed, so the viewport need not wait for rows that are not coming.
 */
suspend fun ChatsController.loadMoreChats(view: ChatListViewFfi = ChatListViewFfi.CHATS): Boolean {
    val windows = chatListWindows
    val account = accountRef
    if (windows == null || account == null || windows.pageForward(view) == null) return false
    applyChatListWindowRows(account, windows)
    return true
}

/** Loads rows before the retained active window when the reader approaches its shifted front. */
suspend fun ChatsController.loadEarlierChats(view: ChatListViewFfi = ChatListViewFfi.CHATS) {
    val windows = chatListWindows ?: return
    val account = accountRef ?: return
    if (windows.pageBackward(view) != null) applyChatListWindowRows(account, windows)
}

/** Reports the chat the user actually sees so window replacements keep it in place. */
suspend fun ChatsController.reportVisibleChat(
    groupIdHex: String,
    view: ChatListViewFfi = ChatListViewFfi.CHATS,
) {
    val windows = chatListWindows ?: return
    val account = accountRef ?: return
    if (windows.setVisibleAnchor(view, groupIdHex) != null) applyChatListWindowRows(account, windows)
}

/** Returns the active list to its top after a scroll-to-top gesture. */
suspend fun ChatsController.returnChatListToTop(view: ChatListViewFfi = ChatListViewFfi.CHATS) {
    returnChatListToTopFrame(view)
}

/** Returns the installed head frame or the current live frame if the native command lost a race. */
internal suspend fun ChatsController.returnChatListToTopFrame(view: ChatListViewFfi): ChatListFrameMark? {
    val windows = chatListWindows
    val account = accountRef
    if (windows == null || account == null) return null
    var observedSequence: ULong? = null
    val returned = windows.returnToTop(view) { sequence -> observedSequence = sequence }
    val mark = ChatListFrameMark(windows, windows.currentRevision, observedSequence)
    return if (returned == null) {
        mark.takeIf { !windows.closed && chatListWindows === windows }
    } else {
        mark.takeIf { applyChatListWindowRows(account, windows) }
    }
}

/** A shifted or not-yet-presented head must reach the list before a jump can land on it. */
@Suppress("ReturnCount")
internal fun ChatsController.chatListHeadTarget(view: ChatListViewFfi): ChatListHeadTarget? {
    val windows = chatListWindows ?: return null
    val position = windows.position(view) ?: return null
    val presentedRevision = presentedChatListFrame?.takeIf { it.windows === windows }?.revision
    val headSince = position.headSinceRevision
    if (headSince != null && presentedRevision != null && presentedRevision >= headSince) return null
    val mark = ChatListFrameMark(windows, position.revision, position.sequence)
    return ChatListHeadTarget(mark, needsReturn = headSince == null)
}

internal fun ChatsController.chatListHeadReadiness(
    view: ChatListViewFfi,
    mark: ChatListFrameMark,
): ChatListHeadReadiness? {
    val presented = presentedChatListFrame
    val position = mark.windows.position(view)
    val observedSequence = mark.observedSequence
    return when {
        chatListWindows !== mark.windows || position == null -> ChatListHeadReadiness.Retired
        position.headSinceRevision != null ->
            ChatListHeadReadiness.Presented.takeIf {
                presented?.windows === mark.windows && presented.revision >= position.revision
            }
        observedSequence != null && position.sequence > observedSequence -> ChatListHeadReadiness.Retry
        else -> null
    }
}

/** Whether MDK retains active chats before the front of the currently rendered window. */
fun ChatsController.hasEarlierChats(view: ChatListViewFfi = ChatListViewFfi.CHATS): Boolean {
    val windows = chatListWindows ?: return false
    return windows.installed(view)?.hasMoreBefore == true
}
