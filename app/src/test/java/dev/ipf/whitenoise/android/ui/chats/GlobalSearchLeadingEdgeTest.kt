package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.controller
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

/** The first character after a blank needle reads at once; later keystrokes wait as long as reads take. */
class GlobalSearchLeadingEdgeTest {
    private fun store() = StoreReader(listOf(record("g1", "m1", at = 9uL, text = "hello there")))

    /** No wait for the first keystroke, and the rows land without advancing time. */
    @Test fun firstKeystrokeReadsAtOnce() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = ""), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            val blankReads = store.queries.size
            val first = GlobalSearchResultsQuery(needle = "h")
            controller.search(first, CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            assertEquals(blankReads + 1, store.queries.size)
            assertEquals(listOf("g1:m1"), controller.shownState(first)?.results?.map { it.key })
        }

    /** Once a read has finished quickly, the next letter waits the short pause; letters inside it are skipped. */
    @Test fun laterKeystrokesWaitTheShortPauseWhileReadsAreQuick() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "h"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            val reads = store.queries.size
            controller.search(GlobalSearchResultsQuery(needle = "he"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            advanceTimeBy(SHORT_PAUSE - 1)
            runCurrent()
            controller.search(GlobalSearchResultsQuery(needle = "hel"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            advanceTimeBy(SHORT_PAUSE - 1)
            runCurrent()
            assertEquals(reads, store.queries.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(reads + 1, store.queries.size)
            assertEquals("hel", store.queries.last().search)
        }

    /**
     * Each letter paused on costs one read and shows its rows; attachment names are read for the first letter, as
     * ever, and once the word has stood for the longest pause.
     */
    @Test fun lettersOnTheWayToAWordCostOneReadEach() =
        runTest {
            val store = store()
            val controller = controller(store)
            for (length in 1..WORD.length) {
                val query = GlobalSearchResultsQuery(needle = WORD.take(length))
                controller.search(query, CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                advanceTimeBy(TYPING_GAP)
                assertEquals(listOf("g1:m1"), controller.shownState(query)?.results?.map { it.key })
            }
            assertEquals((1..WORD.length).map { WORD.take(it) }, store.queries.map { it.search })
            assertEquals(1, store.filenameCandidateQueries.size)
            advanceTimeBy(CHAT_LIST_SEARCH_LONGEST_PAUSE_MS - TYPING_GAP + 1)
            assertEquals(2, store.filenameCandidateQueries.size)
            advanceUntilIdle()
            assertEquals(WORD.length + 2, store.queries.size + store.filenameCandidateQueries.size)
        }

    /** A link search reads pages without a text, and its next letter waits the short pause too. */
    @Test fun linkSearchWaitsTheShortPauseWhileReadsAreQuick() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "www.h"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            val reads = store.queries.size
            controller.search(GlobalSearchResultsQuery(needle = "www.he"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            advanceTimeBy(SHORT_PAUSE)
            runCurrent()
            assertEquals(listOf(null, null), store.queries.map { it.search })
            assertEquals(reads + 1, store.queries.size)
        }

    /** On a slow store a typed word costs the reads it always did: the first letter's and the last one's. */
    @Test fun aSlowStoreGetsNoExtraReads() =
        runTest {
            val store = store()
            val controller =
                controller({ query ->
                    store.page(query).also { delay(SLOW_READ) }
                })
            for (length in 1..WORD.length) {
                val needle = WORD.take(length)
                controller.search(GlobalSearchResultsQuery(needle = needle), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                advanceTimeBy(TYPING_GAP)
            }
            advanceUntilIdle()
            assertEquals(listOf("h", WORD), store.queries.map { it.search })
            // The finished read was slow, so the next letter waits the longest pause again.
            controller.search(GlobalSearchResultsQuery(needle = "hell"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            advanceTimeBy(CHAT_LIST_SEARCH_LONGEST_PAUSE_MS - 1)
            runCurrent()
            assertEquals(2, store.queries.size)
            advanceUntilIdle()
            assertEquals(3, store.queries.size)
        }

    /** Scoped chats are read one by one, and a quick one never hides a slow one, whichever is read first. */
    @Test fun aQuickChatDoesNotHideASlowOne() =
        runTest {
            for (slow in listOf("g1", "g2")) {
                val store = store()
                val controller =
                    controller({ query ->
                        store.page(query).also { delay(if (query.groupIdHex == slow) SLOW_READ else QUICK_READ) }
                    })
                val slowReads = { store.queries.filter { it.groupIdHex == slow }.map { it.search } }
                val scope = setOf("g1", "g2")
                for (length in 1..WORD.length) {
                    val query = GlobalSearchResultsQuery(WORD.take(length), scope)
                    controller.search(query, CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                    advanceTimeBy(TYPING_GAP)
                }
                advanceUntilIdle()
                assertEquals(listOf("h", WORD), slowReads())
                controller.search(GlobalSearchResultsQuery("hell", scope), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                advanceTimeBy(CHAT_LIST_SEARCH_LONGEST_PAUSE_MS - 1)
                runCurrent()
                assertEquals(listOf("h", WORD), slowReads())
                advanceUntilIdle()
                assertEquals(listOf("h", WORD, "hell"), slowReads())
            }
        }

    /**
     * A common first letter fills its page quickly and says little about a rarer word. That costs one slow read that
     * nobody needs, whether it ends after the last letter or before it; then the search waits as long as it always did.
     */
    @Test fun aMisleadingFirstLetterCostsOneSlowRead() =
        runTest {
            for ((word, slowRead) in listOf(WORD to VERY_SLOW_READ, LONG_WORD to SLOW_READ)) {
                val store = StoreReader((1..COMMON_ROWS).map { record("g1", "m$it", at = it.toULong(), text = "h$it") })
                val connection = Mutex()
                val controller =
                    controller({ query ->
                        connection.withLock {
                            // A native read cannot be stopped.
                            withContext(NonCancellable) {
                                store.page(query).also { delay(if (query.search == "h") QUICK_READ else slowRead) }
                            }
                        }
                    })
                val texts = { store.queries.mapNotNull { it.search }.distinct() }
                for (length in 1..word.length) {
                    controller.search(GlobalSearchResultsQuery(word.take(length)), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                    advanceTimeBy(if (length == 1) SETTLED_GAP else TYPING_GAP)
                }
                advanceUntilIdle()
                assertEquals(listOf("h", "he", word), texts())
                for (next in listOf("${word}s", "${word}st")) {
                    controller.search(GlobalSearchResultsQuery(next), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                    advanceTimeBy(TYPING_GAP)
                }
                advanceUntilIdle()
                assertEquals(listOf("h", "he", word, "${word}st"), texts())
            }
        }

    /** A full page stopped early, so a common letter's quick read does not make a slow store look quick. */
    @Test fun aFullPageOnlyLengthensTheWait() =
        runTest {
            val pause = SearchTypingPause(testScheduler.timeSource)
            val searched = GlobalSearchResultsQuery("hello")
            pause.millisBefore("h", CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            for ((read, full, wait) in listOf(
                Triple(90L, true, 90L),
                Triple(200L, false, 200L),
                Triple(QUICK_READ, true, 200L),
                Triple(QUICK_READ, false, SHORT_PAUSE),
            )) {
                GlobalSearchTimelineReader {
                    delay(read)
                    TimelinePageFfi(emptyList(), hasMoreBefore = full, hasMoreAfter = false)
                }.pacedBy(pause, searched, showsTextMatchesFirst = true)
                    .page(searched.toFfi(null, 1u, null, false))
                assertEquals(wait, pause.millisBefore("hello", CHAT_LIST_SEARCH_LONGEST_PAUSE_MS))
            }
        }

    /**
     * A filtered or chat-scoped read can be quick while the store is slow without that narrowing, so after a slow
     * scan it does not shorten the wait. The one chat of Find in chat narrows nothing there, so it still does.
     */
    @Test fun aNarrowedReadOnlyLengthensTheWait() =
        runTest {
            val senders = MessageSearchConstraints(senderIds = setOf("aa"))
            val unfiltered = GlobalSearchResultsQuery("hello")
            val filtered = unfiltered.copy(constraints = senders)
            val oneChat = unfiltered.copy(groups = setOf("g1"))
            for ((narrowed, fixedScope, wait) in listOf(
                Triple(filtered, false, SLOW_WAIT),
                Triple(oneChat, false, SLOW_WAIT),
                Triple(oneChat.copy(constraints = senders), true, SLOW_WAIT),
                Triple(oneChat, true, SHORT_PAUSE),
            )) {
                val pause = SearchTypingPause(testScheduler.timeSource)
                pause.millisBefore("h", CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
                for ((searched, read) in listOf(unfiltered to SLOW_WAIT, narrowed to QUICK_READ)) {
                    GlobalSearchTimelineReader {
                        delay(read)
                        TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
                    }.pacedBy(pause, searched, showsTextMatchesFirst = true, fixedScope = fixedScope)
                        .page(searched.toFfi(null, 1u))
                }
                assertEquals("$narrowed", wait, pause.millisBefore("hello", CHAT_LIST_SEARCH_LONGEST_PAUSE_MS))
            }
        }

    /** Closing the search while a letter waits drops its read. */
    @Test fun closingDropsAWaitingRead() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "h"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            val reads = store.queries.size
            controller.search(GlobalSearchResultsQuery(needle = "he"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            advanceTimeBy(SHORT_PAUSE - 1)
            controller.close()
            advanceUntilIdle()
            assertEquals(reads, store.queries.size)
        }

    /** Clearing the field and typing again is a new first keystroke. */
    @Test fun typingAgainAfterClearingReadsAtOnce() =
        runTest {
            val store = store()
            val controller = controller(store)
            controller.search(GlobalSearchResultsQuery(needle = "he"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            controller.search(GlobalSearchResultsQuery(needle = ""), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            val reads = store.queries.size
            controller.search(GlobalSearchResultsQuery(needle = "x"), CHAT_LIST_SEARCH_LONGEST_PAUSE_MS)
            runCurrent()
            assertEquals(reads + 1, store.queries.size)
        }

    private companion object {
        const val SHORT_PAUSE = 80L
        const val SLOW_WAIT = 200L
        const val SLOW_READ = 600L
        const val QUICK_READ = 10L
        const val VERY_SLOW_READ = 2_000L

        // More rows than any first page holds.
        const val COMMON_ROWS = 500

        // Long enough for the first letter's text and attachment names.
        const val SETTLED_GAP = 5_000L
        const val TYPING_GAP = 150L
        const val WORD = "hello"
        const val LONG_WORD = "helloworld"
    }
}
