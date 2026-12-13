package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchPage
import dev.ipf.whitenoise.android.media.GiphySearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class GiphySearchDebounceTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val composeRule = createComposeRule(effectContext = StandardTestDispatcher(scheduler))

    /** Only settled text is sent. A replaced request is cancelled before its result can appear. */
    @Test
    fun debouncesTypingAndCancelsAnInFlightQuery() {
        val query = mutableStateOf("")
        val requested = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val fetchPage: suspend (GiphyFeedSource, Int) -> GiphySearchPage? = { source, _ ->
            val text = (source as GiphyFeedSource.Search).query
            requested += text
            if (text == "cat") {
                try {
                    awaitCancellation()
                } finally {
                    cancelled += text
                }
            }
            GiphySearchPage(emptyList(), nextOffset = null, hasMore = false)
        }

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val source = if (query.value.isEmpty()) GiphyFeedSource.Idle else GiphyFeedSource.Search(query.value)
            val feed = rememberGiphyPagedFeed(source, 0, fetchPage)
            Text(if (feed.state is GiphySearchState.Results) "Results ready" else "Waiting")
        }
        type(query, "c")
        composeRule.mainClock.advanceTimeBy(150)
        type(query, "cat")
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.runOnIdle { assertEquals(emptyList<String>(), requested) }
        composeRule.mainClock.advanceTimeBy(60)
        composeRule.runOnIdle { assertEquals(listOf("cat"), requested) }

        type(query, "cats")
        composeRule.mainClock.advanceTimeBy(GIPHY_SEARCH_DEBOUNCE_MS + 50)
        composeRule.runOnIdle {
            assertEquals(listOf("cat"), cancelled)
            assertEquals(listOf("cat", "cats"), requested)
        }
        composeRule.onNodeWithText("Results ready").assertIsDisplayed()
    }

    /** Idle triggers zero network traffic; trending loads on opt-in and pagination ignores duplicate activations. */
    @Test
    fun pagedFeedKeepsIdleQuietIgnoresDuplicateLoadMoreAndEnforcesPageCap() {
        val source = mutableStateOf<GiphyFeedSource>(GiphyFeedSource.Idle)
        val calls = mutableListOf<Pair<GiphyFeedSource, Int>>()
        val page2Gate = CompletableDeferred<GiphySearchPage>()
        val gif1 = GiphySearchResult("One", RemoteGiphyMedia("https://media.giphy.com/media/one/giphy.gif", null))
        val gif2 = GiphySearchResult("Two", RemoteGiphyMedia("https://media.giphy.com/media/two/giphy.gif", null))
        val gif3 = GiphySearchResult("Three", RemoteGiphyMedia("https://media.giphy.com/media/three/giphy.gif", null))
        val fetchPage: suspend (GiphyFeedSource, Int) -> GiphySearchPage? = { target, offset ->
            calls += target to offset
            when (offset) {
                0 -> GiphySearchPage(listOf(gif1), nextOffset = 24, hasMore = true)
                24 -> page2Gate.await()
                // Third page still advertises more, but the 3-page budget stops pagination cleanly.
                else -> GiphySearchPage(listOf(gif3), nextOffset = 60, hasMore = true)
            }
        }
        lateinit var feed: GiphyPagedFeed

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            feed = rememberGiphyPagedFeed(source.value, 0, fetchPage)
            Text(
                when (val s = feed.state) {
                    is GiphySearchState.Results -> "count=${s.items.size},more=${s.hasMore},loading=${s.loadingMore}"
                    else -> s::class.simpleName.orEmpty()
                },
            )
        }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.runOnIdle { assertEquals(emptyList<Pair<GiphyFeedSource, Int>>(), calls) }

        composeRule.runOnIdle {
            source.value = GiphyFeedSource.Trending
            Snapshot.sendApplyNotifications()
        }
        advanceFrame()
        composeRule.onNodeWithText("count=1,more=true,loading=false").assertIsDisplayed()
        assertEquals(listOf(GiphyFeedSource.Trending to 0), calls)

        // Two rapid loadMore calls before recomposition must launch only one append and never stall.
        composeRule.runOnIdle {
            feed.loadMore()
            feed.loadMore()
        }
        advanceFrame()
        composeRule.onNodeWithText("count=1,more=true,loading=true").assertIsDisplayed()
        assertEquals(listOf(GiphyFeedSource.Trending to 0, GiphyFeedSource.Trending to 24), calls)

        page2Gate.complete(GiphySearchPage(listOf(gif1, gif2), nextOffset = 36, hasMore = true))
        advanceFrame()
        composeRule.onNodeWithText("count=2,more=true,loading=false").assertIsDisplayed()

        // Third page reaches GIPHY_MAX_PAGES (3) and disables further pagination even if cursor < 72.
        composeRule.runOnIdle { feed.loadMore() }
        advanceFrame()
        composeRule.onNodeWithText("count=3,more=false,loading=false").assertIsDisplayed()
        assertEquals(
            listOf(GiphyFeedSource.Trending to 0, GiphyFeedSource.Trending to 24, GiphyFeedSource.Trending to 36),
            calls,
        )
    }

    /** Runs pending coroutines and advances two Compose frames so state changes settle. */
    private fun advanceFrame() {
        scheduler.runCurrent()
        composeRule.mainClock.advanceTimeByFrame()
        scheduler.runCurrent()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Applies a text edit and commits the recomposition before advancing the debounce clock. */
    private fun type(
        query: MutableState<String>,
        text: String,
    ) {
        composeRule.runOnIdle {
            query.value = text
            Snapshot.sendApplyNotifications()
        }
        scheduler.runCurrent()
        composeRule.mainClock.advanceTimeByFrame()
        scheduler.runCurrent()
        composeRule.waitForIdle()
    }
}
