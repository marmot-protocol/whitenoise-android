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

/** One round of folder counts to have ready: [owner]'s folders by ID, and how that account shows a chat's title. */
internal class LoadedFolderRequest(
    val owner: LoadedFolderOwner,
    val folders: Map<String, LoadedFolderInput>,
    val displayTitle: (ChatListItem) -> String,
) {
    /** Whether there is any chat to count. */
    val hasRows: Boolean get() = folders.values.any { it.rows.hasRows }

    /**
     * Counts the first page of chats on the caller's thread, so the first frame that shows them has their folder
     * chips too instead of adding them a moment later. Only a worker counts the rows after that page, so until it has,
     * these counts are lower bounds that prove no folder empty.
     */
    fun firstPageCounts(): Map<String, LoadedFolderCount> {
        val pages = HashMap<LoadedFolderRows, LoadedFolderRows>()
        return folders.mapValues { (_, input) ->
            val page = pages.getOrPut(input.rows) { input.rows.firstPage(FIRST_PAGE_ROWS) }
            val count = input.copy(rows = page).count(displayTitle)
            if (page === input.rows || input.native != null) count else count.copy(lowerBound = true, firstPageOnly = true)
        }
    }
}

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

    // Only read and written by the round that holds the lock.
    private var evaluated: Pair<LoadedFolderOwner, Map<String, EvaluatedFolder>>? = null

    // Equal counts compare equal, so a round that changes no count recomposes no reader.
    private var published by mutableStateOf<PublishedFolderCounts?>(null)

    /** Whether a round has counted any chat of [owner] yet. Until then an empty result only means nothing is loaded. */
    fun hasCountedRows(owner: LoadedFolderOwner): Boolean = published?.let { it.owner == owner && it.hasRows } == true

    /** The latest counts of [owner]'s folders by ID, without the folders no round has counted yet. */
    fun latest(owner: LoadedFolderOwner): Map<String, LoadedFolderCount> {
        val latest = published?.takeIf { it.owner == owner }
        return latest?.counts.orEmpty()
    }

    /** Keeps the newest of [requests] counted. Those that arrive during a round fold into one more round. */
    suspend fun follow(requests: Flow<LoadedFolderRequest>) = requests.conflate().collect { update(it) }

    /** Counts [request]'s folders off the caller's thread and publishes them, unless the caller is cancelled first. */
    suspend fun update(request: LoadedFolderRequest) {
        round.withLock {
            val known = evaluated?.takeIf { it.first == request.owner }?.second.orEmpty()
            val folders =
                withContext(dispatcher) {
                    request.folders.mapValues { (id, input) ->
                        ensureActive()
                        known[id]?.takeIf { it.input == input }
                            ?: EvaluatedFolder(input, input.count(request.displayTitle))
                    }
                }
            evaluated = request.owner to folders
            published =
                PublishedFolderCounts(request.owner, request.hasRows, folders.mapValues { it.value.count })
        }
    }

    /** The counts of one finished round, and whether it had any chat to count. */
    private data class PublishedFolderCounts(
        val owner: LoadedFolderOwner,
        val hasRows: Boolean,
        val counts: Map<String, LoadedFolderCount>,
    )

    /** A folder's count with the inputs it was evaluated from. */
    private class EvaluatedFolder(
        val input: LoadedFolderInput,
        val count: LoadedFolderCount,
    )
}
