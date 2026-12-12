package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import dev.ipf.whitenoise.android.media.GIPHY_MAX_PAGES
import dev.ipf.whitenoise.android.media.GIPHY_MAX_TOTAL_RESULTS
import dev.ipf.whitenoise.android.media.GiphySearchPage
import dev.ipf.whitenoise.android.media.GiphySearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal const val GIPHY_SEARCH_DEBOUNCE_MS = 300L

internal sealed interface GiphySearchState {
    data object Idle : GiphySearchState

    data object Loading : GiphySearchState

    data object Failed : GiphySearchState

    data class Results(
        val items: List<GiphySearchResult>,
        val hasMore: Boolean = false,
        val loadingMore: Boolean = false,
        val loadMoreFailed: Boolean = false,
    ) : GiphySearchState
}

/** Identifies the active feed source: idle (zero network), explicit trending, or debounced search. */
internal sealed interface GiphyFeedSource {
    data object Idle : GiphyFeedSource

    data object Trending : GiphyFeedSource

    data class Search(
        val query: String,
    ) : GiphyFeedSource
}

/** Cancels requests and removes stale results as soon as the search text changes. */
@Composable
internal fun rememberGiphySearchState(
    query: String,
    retryAttempt: Int,
    search: suspend (String) -> List<GiphySearchResult>?,
): GiphySearchState {
    val state =
        remember(query, retryAttempt, search) {
            mutableStateOf<GiphySearchState>(if (query.isEmpty()) GiphySearchState.Idle else GiphySearchState.Loading)
        }
    LaunchedEffect(query, retryAttempt, search) {
        if (query.isNotEmpty()) {
            delay(GIPHY_SEARCH_DEBOUNCE_MS)
            val results = search(query)
            currentCoroutineContext().ensureActive()
            state.value = results?.let { GiphySearchState.Results(it) } ?: GiphySearchState.Failed
        }
    }
    return state.value
}

/**
 * Owns one feed's debounced initial load and single-flight bounded pagination (at most
 * [GIPHY_MAX_PAGES] pages and [GIPHY_MAX_TOTAL_RESULTS] unique items). Duplicate [loadMore]
 * taps while a page is in flight are ignored instead of cancelling the active append.
 */
internal class GiphyPagedFeed(
    private val source: GiphyFeedSource,
    private val scope: CoroutineScope,
    private val fetchPage: suspend (GiphyFeedSource, Int) -> GiphySearchPage?,
) {
    private data class AppendTarget(
        val current: GiphySearchState.Results,
        val offset: Int,
    )

    private val stateHolder =
        mutableStateOf<GiphySearchState>(
            if (source == GiphyFeedSource.Idle) GiphySearchState.Idle else GiphySearchState.Loading,
        )
    val state: GiphySearchState get() = stateHolder.value

    private var nextOffset: Int? = null
    private var pagesFetched = 0
    private var appendJob: Job? = null
    private var disposed = false

    suspend fun loadInitial() {
        if (source == GiphyFeedSource.Idle || disposed) return
        if (source is GiphyFeedSource.Search) delay(GIPHY_SEARCH_DEBOUNCE_MS)
        val page = fetchPage(source, 0)
        currentCoroutineContext().ensureActive()
        if (disposed) return
        if (page == null) {
            nextOffset = null
            pagesFetched = 0
            stateHolder.value = GiphySearchState.Failed
        } else {
            pagesFetched = 1
            val items = page.results.take(GIPHY_MAX_TOTAL_RESULTS)
            val canContinue =
                page.hasMore &&
                    page.nextOffset != null &&
                    pagesFetched < GIPHY_MAX_PAGES &&
                    items.size < GIPHY_MAX_TOTAL_RESULTS
            nextOffset = if (canContinue) page.nextOffset else null
            stateHolder.value = GiphySearchState.Results(items = items, hasMore = canContinue)
        }
    }

    fun loadMore() {
        val target = nextAppendTarget() ?: return
        stateHolder.value = target.current.copy(loadingMore = true, loadMoreFailed = false)
        appendJob =
            scope.launch {
                val page = fetchPage(source, target.offset)
                currentCoroutineContext().ensureActive()
                if (!disposed) applyAppendedPage(target.current, page)
            }
    }

    fun dispose() {
        disposed = true
        appendJob?.cancel()
        appendJob = null
    }

    private fun nextAppendTarget(): AppendTarget? {
        val current = stateHolder.value as? GiphySearchState.Results
        val offset = nextOffset
        val ready = !disposed && source != GiphyFeedSource.Idle && appendJob?.isActive != true
        return if (ready && current != null && offset != null) {
            AppendTarget(current, offset).takeIf { canContinue(current) }
        } else {
            null
        }
    }

    private fun canContinue(current: GiphySearchState.Results): Boolean =
        current.hasMore && pagesFetched < GIPHY_MAX_PAGES && current.items.size < GIPHY_MAX_TOTAL_RESULTS

    private fun applyAppendedPage(
        current: GiphySearchState.Results,
        page: GiphySearchPage?,
    ) {
        if (page == null) {
            stateHolder.value = current.copy(loadingMore = false, loadMoreFailed = true)
        } else {
            pagesFetched += 1
            val seen = current.items.mapTo(HashSet()) { it.media.url }
            val uniqueNew = page.results.filter { seen.add(it.media.url) }
            val merged = (current.items + uniqueNew).take(GIPHY_MAX_TOTAL_RESULTS)
            val canContinue =
                page.hasMore &&
                    page.nextOffset != null &&
                    pagesFetched < GIPHY_MAX_PAGES &&
                    merged.size < GIPHY_MAX_TOTAL_RESULTS
            nextOffset = if (canContinue) page.nextOffset else null
            stateHolder.value =
                GiphySearchState.Results(
                    items = merged,
                    hasMore = canContinue,
                    loadingMore = false,
                    loadMoreFailed = false,
                )
        }
    }
}

/** Remembers one [GiphyPagedFeed] per ([source], [retryAttempt]) and cancels its work on change or dispose. */
@Composable
internal fun rememberGiphyPagedFeed(
    source: GiphyFeedSource,
    retryAttempt: Int,
    fetchPage: suspend (GiphyFeedSource, Int) -> GiphySearchPage?,
): GiphyPagedFeed {
    val scope = rememberCoroutineScope()
    val feed = remember(source, retryAttempt, fetchPage) { GiphyPagedFeed(source, scope, fetchPage) }
    DisposableEffect(feed) { onDispose { feed.dispose() } }
    LaunchedEffect(feed) { feed.loadInitial() }
    return feed
}
