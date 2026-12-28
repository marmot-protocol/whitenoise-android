package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The account and runtime whose chats a round of folder counts covers. */
internal data class LoadedFolderOwner(
    val accountRef: String,
    val runtimeGeneration: Int,
)

/** The most rows matched, and the most counted, on the caller's thread: an account's first page of chats. */
private const val FIRST_PAGE_ROWS = 100

/**
 * One round of folder counts to have ready: [owner]'s folders by ID, and how that account shows a chat's title.
 * [onCounted] runs on the caller's thread once the round is published.
 */
internal class LoadedFolderRequest(
    val owner: LoadedFolderOwner,
    val folders: Map<String, LoadedFolderInput>,
    val onCounted: () -> Unit = {},
    val displayTitle: (ChatListItem) -> String,
) {
    private val pages = HashMap<LoadedFolderRows, LoadedFolderRows>()
    private val pageCounts = HashMap<String, LoadedFolderCount>()

    /**
     * Counts one folder over the first page of chats on the caller's thread, once, so a frame that shows chats has
     * their folder chips too instead of adding them a moment later. Only a worker counts the rows after that page.
     * The count of a folder that reads more rows is a lower bound that does not prove it empty. The default unread
     * folder is the exception: unread chats are nearly always among the newest, so without any it waits instead of
     * flashing. A folder that also asks for more, such as certain people, is not.
     */
    fun firstPageCount(folderId: String): LoadedFolderCount? {
        val input = folders[folderId] ?: return null
        return pageCounts.getOrPut(folderId) {
            val page = pages.getOrPut(input.rows) { input.rows.firstPage(FIRST_PAGE_ROWS) }
            val count = input.copy(rows = page).count(displayTitle)
            when {
                input.native != null || input.rows.sameSource(page, input.rule) -> count
                else -> count.copy(lowerBound = true, firstPageOnly = !input.isDefaultUnread(folderId))
            }
        }
    }
}

/** Whether this is [folderId] Unread as it comes, without another rule or a chat added by hand. */
private fun LoadedFolderInput.isDefaultUnread(folderId: String): Boolean =
    folderId == ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID &&
        rule == ChatFolderPreferences.defaultRuleFor(SystemFolderKind.UNREAD) &&
        manualChatIds.isEmpty()

/** A folder's count with the inputs it was evaluated from. */
internal class EvaluatedFolder(
    val input: LoadedFolderInput,
    val count: LoadedFolderCount,
)

/**
 * The folder counts last evaluated for one chat list, shared by its chips and Settings → Chat folders and kept while
 * neither is shown. [update] evaluates on [dispatcher], one round at a time, and only the folders whose inputs
 * changed. Readers keep the previous counts until a round ends, and only ever get counts of the [LoadedFolderOwner]
 * they ask for, so another account's or an earlier runtime's counts are never shown.
 */
@Stable
internal class LoadedFolderCounts(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val round = Mutex()

    // Written only by the round that holds the lock.
    private var published by mutableStateOf<Pair<LoadedFolderOwner, Map<String, EvaluatedFolder>>?>(null)

    /** The latest evaluations of [owner]'s folders by ID, without the folders no round has counted yet. */
    fun latest(owner: LoadedFolderOwner): Map<String, EvaluatedFolder> {
        val latest = published?.takeIf { it.first == owner }
        return latest?.second.orEmpty()
    }

    /** Keeps the newest of [requests] counted. [currentRequest] reads what the caller is showing at publication. */
    suspend fun follow(
        requests: Flow<LoadedFolderRequest>,
        currentRequest: () -> LoadedFolderRequest?,
    ) = requests.conflate().collect { update(it, currentRequest) }

    /** Counts [request]'s folders off the caller's thread and publishes them for the current owner. */
    suspend fun update(
        request: LoadedFolderRequest,
        currentRequest: () -> LoadedFolderRequest? = { request },
    ) {
        round.withLock {
            val known = latest(request.owner)
            val folders =
                withContext(dispatcher) {
                    request.folders.mapValues { (id, input) ->
                        ensureActive()
                        known[id]?.takeIf { it.input.sameCountInputs(input) }
                            ?: EvaluatedFolder(input, input.count(request.displayTitle))
                    }
                }
            val current = currentRequest()?.takeIf { it.owner == request.owner } ?: return
            val publishable = if (current === request) folders else countsForPublication(folders, known, current)
            published = request.owner to publishable
        }
        request.onCounted()
    }

    private fun countsForPublication(
        evaluated: Map<String, EvaluatedFolder>,
        known: Map<String, EvaluatedFolder>,
        current: LoadedFolderRequest,
    ): Map<String, EvaluatedFolder> =
        buildMap {
            for ((id, result) in evaluated) {
                val previous = known[id]
                // Until a positive count is cached, a stale round must leave the current first page visible.
                val latestInput = current.folders[id]
                val ready =
                    (previous?.count?.chats ?: 0) > 0 ||
                        (latestInput != null && result.input.sameCountInputs(latestInput))
                (if (ready) result else previous)?.let { put(id, it) }
            }
        }
}
