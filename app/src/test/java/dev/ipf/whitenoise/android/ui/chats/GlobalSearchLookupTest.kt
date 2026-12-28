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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Real lookup effects finish failures and reject late results from obsolete view owners. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlobalSearchLookupTest {
    @get:Rule val composeRule = createComposeRule()

    /** A failed request completes with a redacted error; a fresh Retry request can publish success. */
    @Test fun failedLookupOffersRetryAndFreshRequestCanSucceed() {
        val request = mutableStateOf(Any())
        val calls = AtomicInteger()
        var visible: GlobalSearchLookupResult<String>? = null
        composeRule.setContent {
            val result =
                rememberGlobalSearchLookup(request.value, true, "GLOBAL_BODY_SEARCH") {
                    if (calls.incrementAndGet() == 1) error("private query text")
                    "recovered"
                }
            SideEffect { visible = result }
        }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { visible?.error != null }
        composeRule.runOnIdle {
            assertSame(request.value, visible?.request)
            assertNull(visible?.value)
            assertTrue(requireNotNull(visible?.error).retryable)
            assertFalse(requireNotNull(visible?.error).report.contains("private query text"))
            request.value = Any()
        }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { visible?.value == "recovered" }
        composeRule.runOnIdle {
            assertEquals(2, calls.get())
            assertNull(visible?.error)
            assertSame(request.value, visible?.request)
        }
    }

    /** Even cancellation-insensitive work cannot publish over the replacement request's result. */
    @Test fun obsoleteNonCooperativeLookupCannotOverwriteReplacementResult() {
        val request = mutableStateOf(Any())
        val firstOwner = request.value
        val started = AtomicInteger()
        val finishOld = CompletableDeferred<Unit>()
        var visible: GlobalSearchLookupResult<String>? = null
        composeRule.setContent {
            val owner = request.value
            val result =
                rememberGlobalSearchLookup(owner, true, "GLOBAL_BODY_SEARCH") {
                    if (owner === firstOwner) {
                        started.incrementAndGet()
                        withContext(NonCancellable) { finishOld.await() }
                        "old-account-result"
                    } else {
                        "new-account-result"
                    }
                }
            SideEffect { visible = result }
        }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { started.get() == 1 }
        composeRule.runOnIdle { request.value = Any() }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { visible?.value == "new-account-result" }
        finishOld.complete(Unit)
        composeRule.runOnIdle {
            assertEquals("new-account-result", visible?.value)
            assertSame(request.value, visible?.request)
        }
    }

    /** Closing a surface drops completed results and prevents its cancelled lookup from publishing. */
    @Test fun disablingLookupDropsCompletedResultsAndDoesNotPublishCancelledFailure() {
        val enabled = mutableStateOf(true)
        val finish = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val request = Any()
        var visible: GlobalSearchLookupResult<String>? = null
        composeRule.setContent {
            val result =
                rememberGlobalSearchLookup<String>(request, enabled.value, "GLOBAL_ATTACHMENT_SEARCH") {
                    started.incrementAndGet()
                    finish.await()
                    "attachment"
                }
            SideEffect { visible = result }
        }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { started.get() == 1 }
        composeRule.runOnIdle { enabled.value = false }
        finish.complete(Unit)
        composeRule.runOnIdle { assertNull(visible) }
        composeRule.runOnIdle { enabled.value = true }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { visible?.value == "attachment" }
        composeRule.runOnIdle { enabled.value = false }
        composeRule.runOnIdle { assertNull(visible) }
    }

    /** An attachment read failure remains distinguishable from a successfully empty library. */
    @Test fun attachmentLookupFailureCompletesWithoutFabricatingAnEmptyLibrary() {
        val request = Any()
        var visible: GlobalSearchLookupResult<List<String>>? = null
        composeRule.setContent {
            val result =
                rememberGlobalSearchLookup<List<String>>(request, true, "GLOBAL_ATTACHMENT_SEARCH") {
                    throw IllegalStateException("lookup failed")
                }
            SideEffect { visible = result }
        }
        advanceLookup()
        composeRule.waitUntil(TIMEOUT_MILLIS) { visible?.error != null }
        composeRule.runOnIdle {
            assertSame(request, visible?.request)
            assertNull(visible?.value)
            assertTrue(requireNotNull(visible?.error).retryable)
        }
    }

    /** Starts the replacement effect and advances its real debounce on Compose's virtual clock. */
    private fun advanceLookup() {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
        composeRule.waitForIdle()
    }

    private companion object {
        const val TIMEOUT_MILLIS = 20_000L
        const val ROW_TAG = "global.search.result.g1:m1"
        const val FRAME_MILLIS = 16L
        const val WAIT_MILLIS = 5_000L
    }

    private val store =
        StoreReader(
            listOf(record("g1", "m1", at = 9uL, text = "hello there"), record("g1", "m2", at = 8uL, text = "help me")),
        )
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val reader =
        GlobalSearchTimelineReader { query ->
            if (query.search != null) {
                val needle = requireNotNull(query.search)
                asked += needle
                gates.computeIfAbsent(needle) { CompletableDeferred() }.await()
            }
            store.page(query)
        }
    private val frames = mutableListOf<GlobalSearchResultsState?>()
    private var text by mutableStateOf("")

    @Test fun typingKeepsRowsBetweenBatchesAndClearingClearsThem() {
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
            assertTrue(where, state!!.showsCarried || state.firstBodyMatches.isNotEmpty() || state.batches > 0)
        }
        assertEquals(listOf("g1:m1"), frames.last()?.results?.map { it.key })
        type("")
        assertNull(frames.last())
        composeRule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
        // A new search after clearing starts empty: the cleared query's rows never return.
        type("x")
        composeRule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
        assertTrue(frames.last()?.results.isNullOrEmpty())
    }

    /** Types [next], then checks the screen shows no progress row unless nothing was searched yet. */
    private fun type(next: String) {
        text = next
        composeRule.waitForIdle()
        if (next.length > 1) composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
    }

    /** Lets [needle]'s debounced first read reach the store and land. */
    private fun land(needle: String) {
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_SEARCH_LONGEST_PAUSE_MS + FRAME_MILLIS)
        composeRule.waitUntil(WAIT_MILLIS) { needle in asked }
        if (needle.length > 1) composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
        gates.computeIfAbsent(needle) { CompletableDeferred() }.complete(Unit)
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
            LaunchedEffect(controller, query) { controller.search(query, CHAT_LIST_SEARCH_LONGEST_PAUSE_MS) }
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

    private fun presentation(result: GlobalSearchResult) = GlobalSearchResultPresentation(result, "Alice", "Hikers")
}
