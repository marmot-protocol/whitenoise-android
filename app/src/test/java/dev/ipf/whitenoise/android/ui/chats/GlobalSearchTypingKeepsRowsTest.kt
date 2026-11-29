package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.NOW_MILLIS
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Typing into global search keeps the message rows on screen between batches: no frame between one query's rows
 * and the next query's first batch shows an empty list or the progress row, and clearing the field clears them.
 * The harness wires the session the way the chat list does: enabled while text is typed, searched with the typing
 * debounce, and rendered from [shownState] with the loading boundary for a query not adopted yet.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class GlobalSearchTypingKeepsRowsTest {
    @get:Rule val composeRule = createComposeRule()

    private val store =
        StoreReader(
            listOf(
                record("g1", "m1", at = 9uL, text = "hello there"),
                record("g1", "m2", at = 8uL, text = "help me"),
            ),
        )
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val reader =
        GlobalSearchTimelineReader { query ->
            val needle = query.search.orEmpty()
            asked += needle
            gates.computeIfAbsent(needle) { CompletableDeferred() }.await()
            store.page(query)
        }
    private val frames = mutableListOf<GlobalSearchResultsState?>()
    private var text by mutableStateOf("")

    @Test
    fun typingKeepsRowsBetweenBatchesAndClearingClearsThem() {
        composeRule.setContent { SearchHarness(text) }
        type("h")
        land("h")
        assertEquals(listOf("g1:m1", "g1:m2"), frames.last()?.results?.map { it.key })

        frames.clear()
        type("he")
        land("he")
        type("hel")
        type("hell")
        land("hell")
        type("hello")
        land("hello")

        assertTrue(frames.isNotEmpty())
        frames.forEachIndexed { index, state ->
            val where = "frame $index of ${frames.size}: $state"
            assertTrue(where, state != null && state.results.isNotEmpty())
            assertTrue(where, state!!.showsCarried || state.batches > 0)
        }
        assertEquals(listOf("g1:m1"), frames.last()?.results?.map { it.key })

        type("")
        assertNull(frames.last())
        composeRule.onNodeWithTag(ROW_TAG).assertDoesNotExist()

        // A new search after clearing starts empty: the cleared query's rows never return.
        type("x")
        composeRule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
        assertTrue(frames.last()?.results.orEmpty().isEmpty())
    }

    /** Types [next], then checks the screen shows no progress row unless nothing was searched yet. */
    private fun type(next: String) {
        text = next
        composeRule.waitForIdle()
        if (next.length > 1) composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
    }

    /** Lets [needle]'s debounced first read reach the store and land. */
    private fun land(needle: String) {
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_SEARCH_DEBOUNCE_MS + FRAME_MILLIS)
        composeRule.waitUntil(WAIT_MILLIS) { needle in asked }
        if (needle.length > 1) composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
        gates.computeIfAbsent(needle) { CompletableDeferred() }.complete(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
    }

    @Composable
    private fun SearchHarness(text: String) {
        val query = GlobalSearchResultsQuery(needle = text)
        val enabled = text.isNotBlank()
        val scope = rememberCoroutineScope()
        val controller =
            if (enabled) {
                remember {
                    GlobalSearchResultsController(
                        reader = reader,
                        scope = scope,
                        environment =
                            GlobalSearchResultsEnvironment(
                                nowMillis = { NOW_MILLIS },
                                ioDispatcher = Dispatchers.Unconfined,
                            ),
                    )
                }
            } else {
                null
            }
        if (controller != null) {
            DisposableEffect(controller) { onDispose { controller.close() } }
            LaunchedEffect(controller, query) { controller.search(query, CHAT_LIST_SEARCH_DEBOUNCE_MS) }
        }
        val state = controller?.shownState(query)
        SideEffect { frames += state }
        WhiteNoiseTheme {
            LazyColumn {
                if (enabled) {
                    // A query the session has not adopted yet shows the loading boundary, as on the chat list.
                    val shown = state ?: GlobalSearchResultsState()
                    globalSearchResultItems(GlobalSearchResultsContent(shown, shown.results.map(::presentation)))
                }
            }
        }
    }

    private fun presentation(result: GlobalSearchResult) =
        GlobalSearchResultPresentation(result = result, senderLabel = "Alice", chatTitle = "Hiking crew")

    private companion object {
        const val ROW_TAG = "global.search.result.g1:m1"
        const val FRAME_MILLIS = 16L
        const val WAIT_MILLIS = 5_000L
    }
}
