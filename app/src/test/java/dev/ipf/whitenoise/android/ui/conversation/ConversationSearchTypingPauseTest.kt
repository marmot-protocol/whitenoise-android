package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.answeringTimelineReads
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterOptions
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** In-chat search scans the history sooner while its reads are quick. */
@RunWith(RobolectricTestRunner::class)
class ConversationSearchTypingPauseTest {
    @get:Rule val composeRule = createComposeRule()

    private val needles = CopyOnWriteArrayList<String>()
    private var release = CountDownLatch(0)
    private val group = conversationTimelineTestGroup()
    private val runtime =
        AppMarmotRuntime(
            "in-chat-search-test",
            (
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, _ -> error("unexpected ${method.name}") } as MarmotInterface
            ).answeringTimelineReads { _, query ->
                // A scan also asks for attachments, without a text.
                query.search?.let {
                    needles += it
                    check(release.await(TIMEOUT_NANOS, TimeUnit.NANOSECONDS))
                }
                TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
            },
        )
    private val appState =
        conversationTimelineTestAppState(
            ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
            marmotRuntime = runtime,
        )
    private val controls = ConversationSearchControls(GlobalSearchFilterOptions(), emptyMap(), true)
    private var chat by mutableStateOf(OpenChat())
    private var status = ConversationSearchScanStatus.IDLE

    /** The first letter scans at once and the next one before the longest pause. */
    @Test fun quickReadsShortenTheWait() {
        show()
        type("n")
        awaitScan("n")
        type("ne")
        assertEquals("the letter waits first", listOf("n"), needles.distinct())
        advance(SOONER_MILLIS)
        awaitScan("n", "ne")
    }

    /** The message search gate never overlaps a read that cannot be stopped; afterwards only the last text is read. */
    @Test fun aSlowReadIsNeverOverlapped() {
        release = CountDownLatch(1)
        show()
        type("n")
        awaitUntil { needles.isNotEmpty() }
        for (text in listOf("ne", "nee")) {
            type(text)
            advance(HISTORY_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        }
        assertEquals(listOf("n"), needles)
        release.countDown()
        awaitScan("n", "nee")
    }

    /** Closing the search while a letter waits drops its scan. */
    @Test fun closingDropsAWaitingScan() {
        show()
        type("n")
        awaitScan("n")
        typeAndHoldTime("ne")
        composeRule.runOnIdle {
            val navigation = chat.navigation
            navigation.closeSearchSession(chat.controller.controllerScope, { navigation.searchQuery = "" }) { _, _ -> }
        }
        composeRule.waitForIdle()
        advance(HISTORY_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        assertEquals(listOf("n"), needles.distinct())
    }

    /** Opening another chat while a letter waits drops its scan. */
    @Test fun leavingTheChatDropsAWaitingScan() {
        show()
        type("n")
        awaitScan("n")
        typeAndHoldTime("ne")
        composeRule.runOnIdle { chat = OpenChat() }
        composeRule.waitForIdle()
        advance(HISTORY_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        assertEquals(listOf("n"), needles.distinct())
    }

    /** A page counts, not the whole scan, because a newer letter stops the scan between pages. */
    @Test fun aLongScanCountsOnePageNotAll() =
        runTest {
            val clock = TestTimeSource()
            val pause = SearchTypingPause(clock)
            var pages = 0
            searchConversationHistoryMatches(
                appState = appState,
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = group.groupIdHex,
                query = "needle",
                typingPause = pause,
            ) { _, pageQuery ->
                if (pageQuery.search == null) {
                    return@searchConversationHistoryMatches TimelinePageFfi(emptyList(), false, false)
                }
                clock += PAGE_MILLIS.milliseconds
                pages++
                val row = timelineRecord("m$pages", (PAGES - pages).toULong(), "needle")
                TimelinePageFfi(listOf(row), hasMoreBefore = pages < PAGES, hasMoreAfter = false)
            }
            pause.millisBefore("needle", HISTORY_SEARCH_LONGEST_PAUSE_MILLIS)
            assertEquals(PAGES, pages)
            assertEquals(PAGE_MILLIS, pause.millisBefore("needles", HISTORY_SEARCH_LONGEST_PAUSE_MILLIS))
        }

    /** A letter with more matches than one page stops there; only the word that stands pages through the history. */
    @Test fun lettersOnTheWayToAWordReadOnePageEach() =
        runTest {
            val clock = TestTimeSource()
            val pause = SearchTypingPause(clock, firstTextSettles = false)
            val reads = CopyOnWriteArrayList<String?>()
            for (length in 1 until WORD.length) {
                pause.millisBefore(WORD.take(length), NEVER_MILLIS)
                val scan = launch { scanPages(WORD.take(length), pause, reads, PAGES) }
                withContext(Dispatchers.Default) {
                    while (reads.size < length) delay(POLL_MILLIS)
                    // Time for the further pages a scan without the wait would read.
                    delay(FURTHER_PAGES_MILLIS)
                }
                scan.cancelAndJoin()
            }
            assertEquals((1 until WORD.length).map { WORD.take(it) }, reads)
            reads.clear()
            pause.millisBefore(WORD, NEVER_MILLIS)
            clock += NEVER_MILLIS.milliseconds
            assertEquals(PAGES, scanPages(WORD, pause, reads, PAGES)?.size)
            assertEquals("one attachment page", PAGES + 1, reads.size)
        }

    /** Matches that fit one page complete the scan without waiting for the text to settle. */
    @Test fun aScanOfOnePageDoesNotWaitForTheTextToSettle() =
        runTest {
            val pause = SearchTypingPause(TestTimeSource(), firstTextSettles = false)
            val reads = CopyOnWriteArrayList<String?>()
            pause.millisBefore(WORD, NEVER_MILLIS)
            assertEquals(1, scanPages(WORD, pause, reads, pages = 1)?.size)
            assertEquals(listOf(WORD, null), reads)
        }

    /** Scans a history whose text matches fill [pages] pages, noting the text of each read; attachments have none. */
    private suspend fun scanPages(
        text: String,
        pause: SearchTypingPause,
        reads: MutableList<String?>,
        pages: Int,
    ) = searchConversationHistoryMatches(
        appState = appState,
        accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        groupIdHex = group.groupIdHex,
        query = text,
        typingPause = pause,
    ) { _, pageQuery ->
        reads += pageQuery.search
        // Rows run from the newest second down to 1, one on each page.
        val at = (pageQuery.before ?: (pages + 1).toULong()) - 1uL
        val rows = if (pageQuery.search == null) emptyList() else listOf(timelineRecord("m$at", at, WORD))
        TimelinePageFfi(rows, hasMoreBefore = rows.isNotEmpty() && at > 1uL, hasMoreAfter = false)
    }

    /** A link scan reads pages without a text, and they count as well. */
    @Test fun aLinkScanCountsItsPages() =
        runTest {
            val clock = TestTimeSource()
            val pause = SearchTypingPause(clock)
            searchConversationHistoryMatches(
                appState = appState,
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = group.groupIdHex,
                query = "www.needle",
                typingPause = pause,
            ) { _, _ ->
                clock += PAGE_MILLIS.milliseconds
                TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
            }
            pause.millisBefore("www.needle", HISTORY_SEARCH_LONGEST_PAUSE_MILLIS)
            assertEquals(PAGE_MILLIS, pause.millisBefore("www.needles", HISTORY_SEARCH_LONGEST_PAUSE_MILLIS))
        }

    /** One open chat: its controller and its search. */
    private inner class OpenChat {
        val controller = ConversationController(appState, group, startOnConstruction = false)
        val navigation = ConversationNavigationState(null, ConversationSurfaceState())
    }

    /** Opens the search of the current chat and keeps its scan status. */
    private fun show() {
        composeRule.setContent {
            val current = chat
            val found =
                rememberConversationSearchMatches(
                    appState,
                    current.controller,
                    current.navigation,
                    current.navigation.searchState.value,
                    controls,
                    emptyList(),
                )
            SideEffect { status = found.scanStatus }
        }
        val top = ConversationScrollAnchor(listIndex = 0, pixelOffset = 0, itemId = null, messageId = null)
        val bookmark = ConversationScrollBookmark(top, ConversationScrollMode.FollowingTail, intentRevision = 0L)
        composeRule.runOnIdle { chat.navigation.openSearchSession(bookmark, emptyList()) }
        composeRule.waitForIdle()
    }

    /** Replaces the typed text without letting time pass. */
    private fun type(text: String) {
        composeRule.runOnIdle { chat.navigation.searchQuery = text }
        composeRule.waitForIdle()
    }

    /** Types [text] and shows it, then lets time pass only on request, so its read is still waiting. */
    private fun typeAndHoldTime(text: String) {
        composeRule.mainClock.autoAdvance = false
        type(text)
        advance(FRAMES_MILLIS)
    }

    /** Lets [millis] of typing time pass. */
    private fun advance(millis: Long) {
        composeRule.mainClock.advanceTimeBy(millis)
        composeRule.waitForIdle()
    }

    /** Waits in real time, with typing time standing still, until exactly [expected] were scanned to the end. */
    private fun awaitScan(vararg expected: String) {
        awaitUntil { status == ConversationSearchScanStatus.COMPLETE && needles.distinct() == expected.toList() }
    }

    /** Waits in real time until [reached]. */
    private fun awaitUntil(reached: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!reached()) {
            assertTrue("scanned $needles, $status", System.nanoTime() < deadline)
            Thread.sleep(POLL_MILLIS)
            composeRule.waitForIdle()
        }
    }

    private companion object {
        const val TIMEOUT_NANOS = 10_000_000_000L
        const val POLL_MILLIS = 5L
        const val FRAMES_MILLIS = 32L
        const val PAGE_MILLIS = 120L
        const val PAGES = 5
        const val WORD = "needle"
        const val NEVER_MILLIS = 3_600_000L
        const val FURTHER_PAGES_MILLIS = 100L

        // Leaves room for a slow test machine, whose real read time decides the pause.
        const val SOONER_MILLIS = HISTORY_SEARCH_LONGEST_PAUSE_MILLIS - 40L
    }
}
