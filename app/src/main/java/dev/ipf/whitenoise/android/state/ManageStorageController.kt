package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable

/** Usage polling while attachments move between storage layouts, and while freed space is returned. */
private const val MIGRATION_POLL_MILLIS = 15_000L
private const val COMPACTION_POLL_MILLIS = 2_000L

/** One user action that changes what is stored. */
internal sealed interface StorageAction {
    /** Saves a Keep media window, removing what it no longer keeps. */
    data class SetKeepMedia(
        val period: KeepMediaPeriod,
    ) : StorageAction

    /** Removes attachments received before [cutoffSeconds], in one chat or across the account. */
    data class RemoveOlder(
        val cutoffSeconds: Long,
        val groupIdHex: String?,
    ) : StorageAction

    /** Removes every attachment in one chat. */
    data class RemoveChat(
        val groupIdHex: String,
    ) : StorageAction

    /** Removes the attachments the user selected. */
    data class RemoveAttachments(
        val items: List<StoredAttachment>,
    ) : StorageAction

    /** Clears the picture cache and Android's temporary copies. */
    data object ClearCaches : StorageAction
}

/**
 * What the last action did, announced once. [freedBytes] is measured from usage before and after, and is null when
 * either reading failed, so a stale figure is never announced as freed space.
 */
internal sealed interface StorageOutcome {
    /** [count] attachments were removed. */
    data class Removed(
        val count: Long,
        val freedBytes: Long?,
    ) : StorageOutcome

    /** The action ran but nothing matched it. */
    data object NothingRemoved : StorageOutcome

    /** Keep media was saved without removing anything. */
    data object KeepMediaSaved : StorageOutcome

    /** Caches were cleared. */
    data class CacheCleared(
        val freedBytes: Long?,
    ) : StorageOutcome

    /** The action could not finish. */
    data object Failed : StorageOutcome
}

/** The Manage Storage overview: usage, Keep media, chats by size and the action in progress. */
internal data class ManageStorageUiState(
    val available: Boolean = true,
    val usage: StorageUsage? = null,
    val usageLoading: Boolean = false,
    val usageFailed: Boolean = false,
    val keepMedia: KeepMediaPeriod? = null,
    val keepMediaFailed: Boolean = false,
    val chats: List<ChatStorageEntry> = emptyList(),
    val chatsComplete: Boolean = false,
    val chatsLoading: Boolean = false,
    val chatsFailed: Boolean = false,
    val action: StorageAction? = null,
    val outcome: StorageOutcome? = null,
    /** Advances after every finished action so open attachment lists reload. */
    val revision: Long = 0,
) {
    /** True while an action runs, every control is disabled meanwhile. */
    val busy: Boolean get() = action != null
}

/**
 * One screen's transient storage presentation, called only on the Main dispatcher. Results that arrive after an
 * account or runtime change are dropped, an admitted removal still finishes in MarmotKit.
 */
internal class ManageStorageController(
    private val access: ManageStorageAccess?,
    private val scope: CoroutineScope,
) : Closeable {
    private val mutable = MutableStateFlow(ManageStorageUiState(available = access != null))
    val state = mutable.asStateFlow()
    private val shown = MutableStateFlow(false)
    private var closed = false
    private var chatCursor: StorageCursor? = null
    private var loadJob: Job? = null
    private var pageJob: Job? = null
    private var pollJob: Job? = null

    /** Whether the page is on screen. Hiding it pauses only the polling, a load or an action still finishes. */
    var visible: Boolean
        get() = shown.value
        set(value) {
            shown.value = value
        }

    private val current: Boolean get() = !closed && access?.isCurrent() == true

    /**
     * Reads Keep media and the first page of chats again, and usage too unless disabled by [readUsage],
     * [readKeepMedia], or [readChats] for focused attachment-list routes.
     */
    fun refresh(
        readUsage: Boolean = true,
        readKeepMedia: Boolean = true,
        readChats: Boolean = true,
    ) {
        if (!current) return retire()
        if (!readUsage && !readKeepMedia && !readChats) return
        loadJob?.cancel()
        pageJob?.cancel()
        if (readChats) replaceChatCursor(null)
        // A cancelled load never clears its own loading flags, so the replacement starts from idle.
        mutable.value =
            state.value.copy(
                chats = if (readChats) emptyList() else state.value.chats,
                chatsComplete = if (readChats) false else state.value.chatsComplete,
                chatsFailed = if (readChats) false else state.value.chatsFailed,
                chatsLoading = false,
                usageLoading = false,
            )
        loadJob =
            scope.launch {
                // The three reads are independent and each applies its own slice of state on this dispatcher,
                // so they overlap; a replaced refresh cancels all of them together.
                coroutineScope {
                    if (readUsage) launch { reloadUsage() }
                    if (readKeepMedia) launch { reloadKeepMedia() }
                    if (readChats) launch { loadChatPage() }
                }
            }
    }

    /** Loads the next page of chats when one exists and none is loading. */
    fun loadMoreChats() {
        val value = state.value
        val idle = !value.chatsLoading && !value.chatsComplete
        if (!current || !idle || chatCursor == null) return
        // Its own job, so it never replaces a refresh still reading usage; a refresh or close cancels both.
        pageJob = scope.launch { loadChatPage() }
    }

    /**
     * Runs [action] when nothing else is running, then reports what it did and refreshes the requested slices
     * ([readKeepMedia], [readChats]). When entry skipped the initial usage scan, reads a baseline usage right
     * before executing [action] so the first removal still reports freed space accurately.
     */
    fun perform(
        action: StorageAction,
        readKeepMedia: Boolean = true,
        readChats: Boolean = true,
    ) {
        if (!current || state.value.busy) return
        // A figure kept after a failed or unfinished read is stale, so it never anchors the freed space.
        val cachedBefore = state.value.takeUnless { it.usageFailed || it.usageLoading }?.usage
        val needsBaselineUsage = cachedBefore == null && !state.value.usageFailed && !state.value.usageLoading
        mutable.value = state.value.copy(action = action, outcome = null)
        scope.launch {
            val before = if (needsBaselineUsage) runCatchingAction { requireNotNull(access).usage() } else cachedBefore
            if (!current) return@launch retire()
            val outcome = runCatchingAction { requireNotNull(access).execute(action) }
            if (!current) return@launch retire()
            val after = reloadUsage()
            mutable.value =
                state.value.copy(
                    action = null,
                    outcome = outcome?.let { describe(action, it, before, after) } ?: StorageOutcome.Failed,
                    revision = state.value.revision + 1,
                )
            refresh(readUsage = false, readKeepMedia = readKeepMedia, readChats = readChats)
        }
    }

    /** Forgets the announced outcome once the screen has shown it. */
    fun outcomeShown() {
        mutable.value = state.value.copy(outcome = null)
    }

    /**
     * Reads usage again, keeping the last figures on failure, and schedules a poll while a migration runs. Returns
     * the fresh reading, or null when it failed.
     */
    private suspend fun reloadUsage(): StorageUsage? {
        if (!current) return null
        mutable.value = state.value.copy(usageLoading = true)
        val usage = runCatchingAction { requireNotNull(access).usage() }?.takeIf { current }
        if (current) {
            mutable.value =
                state.value.copy(
                    usage = usage ?: state.value.usage,
                    usageLoading = false,
                    usageFailed = usage == null,
                )
            schedulePoll(usage?.migration)
        }
        return usage
    }

    /** Reads the account's Keep media window. */
    private suspend fun reloadKeepMedia() {
        if (!current) return
        val keep = runCatchingAction { requireNotNull(access).keepMedia() }
        if (current) mutable.value = state.value.copy(keepMedia = keep, keepMediaFailed = keep == null)
    }

    /** Loads the page after the current cursor and appends chats not already listed. */
    private suspend fun loadChatPage() {
        if (!current) return
        mutable.value = state.value.copy(chatsLoading = true)
        val page = runCatchingAction { requireNotNull(access).chats(chatCursor) }
        if (!current) {
            page?.next?.close()
            return
        }
        // A failed page keeps its cursor, so Try again resumes from the same place.
        if (page != null) replaceChatCursor(page.next)
        val known = state.value.chats.mapTo(HashSet()) { it.groupIdHex }
        mutable.value =
            state.value.copy(
                chats = state.value.chats + page?.items.orEmpty().filter { known.add(it.groupIdHex) },
                chatsComplete = page != null && page.next == null,
                chatsLoading = false,
                chatsFailed = page == null,
            )
    }

    /**
     * Polls usage while a storage migration runs, so its progress and the freed space stay current. A hidden page
     * reads nothing, and showing it again reads at once.
     */
    private fun schedulePoll(migration: StorageMigration?) {
        pollJob?.cancel()
        val wait =
            when (migration) {
                null -> return
                StorageMigration.Compacting -> COMPACTION_POLL_MILLIS
                StorageMigration.Moving, StorageMigration.Paused -> MIGRATION_POLL_MILLIS
            }
        pollJob =
            scope.launch {
                withTimeoutOrNull(wait) { shown.first { !it } }
                shown.first { it }
                reloadUsage()
            }
    }

    /** Closes the held chat cursor and keeps [next] in its place. */
    private fun replaceChatCursor(next: StorageCursor?) {
        chatCursor?.close()
        chatCursor = next
    }

    /** Losing the owner retires this controller's presentation, MarmotKit keeps any admitted change. */
    private fun retire() {
        if (!closed) mutable.value = ManageStorageUiState(available = false)
    }

    /** Releases the chat cursor and stops loading and polling. */
    override fun close() {
        closed = true
        loadJob?.cancel()
        pageJob?.cancel()
        pollJob?.cancel()
        replaceChatCursor(null)
    }
}

/** Runs one action against MarmotKit and returns how many attachments it removed. */
internal suspend fun ManageStorageAccess.execute(action: StorageAction): Long =
    when (action) {
        is StorageAction.SetKeepMedia -> setKeepMedia(action.period)
        is StorageAction.RemoveOlder -> removeOlderThan(action.cutoffSeconds, action.groupIdHex)
        is StorageAction.RemoveChat -> removeChat(action.groupIdHex)
        is StorageAction.RemoveAttachments -> removeAttachments(action.items)
        StorageAction.ClearCaches -> clearCaches().let { 0L }
    }

/** Turns a finished action's count into what the screen announces. */
internal fun describe(
    action: StorageAction,
    removed: Long,
    before: StorageUsage?,
    after: StorageUsage?,
): StorageOutcome {
    // A removal reports the attachment space it returned, matching its "up to" confirmation, even though it also
    // drops temporary playback copies, while clearing caches reports the cache space.
    val clearing = action == StorageAction.ClearCaches
    val measure: (StorageUsage) -> Long = { if (clearing) it.clearableCacheBytes else it.attachmentBytes }
    val freed = if (before == null || after == null) null else (measure(before) - measure(after)).coerceAtLeast(0)
    return when {
        action == StorageAction.ClearCaches -> StorageOutcome.CacheCleared(freed)
        removed > 0 -> StorageOutcome.Removed(removed, freed)
        action is StorageAction.SetKeepMedia -> StorageOutcome.KeepMediaSaved
        else -> StorageOutcome.NothingRemoved
    }
}

/** Runs [block], turning a failure into null while letting this coroutine's own cancellation through. */
internal suspend fun <T> runCatchingAction(block: suspend () -> T): T? =
    try {
        block()
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }
