package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Closing in-chat search returns the reader to where search opened (#4224). */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationSearchSessionTest {
    /** A second close while the return waits for paging keeps it, and the original position is restored once. */
    @Test
    fun repeatedCloseKeepsThePendingReturn() =
        runTest {
            val harness = Harness(this)
            val beforeSearch = harness.openAt(anchor("reader", listIndex = 12, pixelOffset = 48))
            harness.coordinator.settleReadingAt(anchor("match", listIndex = 40, pixelOffset = 120))

            harness.close()
            runCurrent()
            harness.close()
            runCurrent()
            harness.paging.complete(Unit)
            runCurrent()

            assertEquals(listOf(beforeSearch), harness.returnedTo)
            assertEquals(listOf(ScrollWrite(12, 48)), harness.writer.writes)
            assertFalse(harness.navigation.searchOpen)
            assertNull(harness.navigation.preSearchScrollAnchor)
        }

    /** A newer search session started while the first return still pages supersedes that return. */
    @Test
    fun newerSearchSessionSupersedesThePendingReturn() =
        runTest {
            val harness = Harness(this)
            harness.openAt(anchor("reader", listIndex = 12))
            harness.close()
            runCurrent()

            val secondSession = harness.openAt(anchor("later", listIndex = 30))
            assertEquals(
                30,
                harness.navigation.preSearchScrollAnchor
                    ?.bookmark
                    ?.anchor
                    ?.listIndex,
            )
            harness.close()
            runCurrent()
            harness.paging.complete(Unit)
            runCurrent()

            assertEquals(listOf(secondSession), harness.returnedTo)
            assertEquals(listOf(ScrollWrite(30, 0)), harness.writer.writes)
        }

    /** The next jump stays behind the cancelled return until its cleanup finishes. */
    @Test
    fun searchJumpWaitsForTheCancelledReturnToFinish() =
        runTest {
            val harness = Harness(this)
            val finishReturn = CompletableDeferred<Unit>()
            val reads = mutableListOf<String>()
            harness.openAt(anchor("reader", listIndex = 12))
            harness.navigation.closeSearchSession(scope = this, clearSearch = {}) { _, _ ->
                reads += "return"
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { finishReturn.await() }
                }
            }
            runCurrent()

            harness.navigation.launchSearchTarget(this) { reads += "target" }
            runCurrent()
            val readsBeforeReturnFinished = reads.toList()
            finishReturn.complete(Unit)
            runCurrent()

            assertEquals(listOf("return"), readsBeforeReturnFinished)
            assertEquals(listOf("return", "target"), reads)
        }

    /** A reader scroll during the return's page wait ends the return, so no further page is requested. */
    @Test
    fun readerScrollWhileTheReturnWaitsRequestsNoPage() =
        runTest {
            val harness = Harness(this)
            harness.openAt(anchor("reader", listIndex = 12))
            var loading by mutableStateOf(true)
            var pages = 0
            harness.navigation.closeSearchSession(scope = this, clearSearch = {}) { _, isCurrent ->
                pageBackForSearchReturn({ loading }, isCurrent) {
                    pages += 1
                    true
                }
            }
            runCurrent()

            harness.navigation.targetNavigation.cancel()
            loading = false
            Snapshot.sendApplyNotifications()
            runCurrent()

            assertEquals(0, pages)
        }

    /** A send during the return's page load stops the return; the sent message stays where its reveal put it. */
    @Test
    fun sendWhileAReturnPageLoadsStopsTheReturn() =
        runTest {
            val harness = Harness(this)
            harness.openAt(anchor("reader", listIndex = 12))
            harness.coordinator.settleReadingAt(anchor("match", listIndex = 40))
            harness.close()
            runCurrent()

            harness.navigation.cancelForSend()
            harness.paging.complete(Unit)
            runCurrent()

            assertTrue(harness.returnedTo.isEmpty())
            assertTrue(harness.writer.writes.isEmpty())
        }

    /** Opening a new search while the previous close still pages back leaves the transcript under the new search. */
    @Test
    fun reopeningSearchRetiresThePendingReturn() =
        runTest {
            val harness = Harness(this)
            harness.openAt(anchor("reader", listIndex = 12))
            harness.close()
            runCurrent()

            harness.openAt(anchor("match", listIndex = 40))
            harness.paging.complete(Unit)
            runCurrent()

            assertTrue(harness.returnedTo.isEmpty())
            assertTrue(harness.writer.writes.isEmpty())
            assertTrue(harness.navigation.searchOpen)
        }

    /** The search shortcut while search is open keeps the position the session opened at. */
    @Test
    fun reopeningAnOpenSessionKeepsItsFirstPosition() =
        runTest {
            val harness = Harness(this)
            val beforeSearch = harness.openAt(anchor("reader", listIndex = 12))
            harness.openAt(anchor("match", listIndex = 40))

            assertEquals(beforeSearch, harness.navigation.preSearchScrollAnchor?.bookmark)
        }

    /** The return lands immediately when nothing holds it at a paging boundary. */
    @Test
    fun closeWithoutPagingReturnsToTheSavedPosition() =
        runTest {
            val harness = Harness(this)
            harness.paging.complete(Unit)
            harness.openAt(anchor("reader", listIndex = 7, pixelOffset = 3))

            harness.close()
            runCurrent()

            assertEquals(listOf(ScrollWrite(7, 3)), harness.writer.writes)
        }

    /** A loaded bookmark returns immediately, even when the automatic page will later evict it. */
    @Test
    fun loadedBookmarkReturnsBeforePrefetchAndRecoversIfItIsEvicted() =
        runTest {
            var loading by mutableStateOf(true)
            var retainedIndex: Int? = 12
            val writes = mutableListOf<Int>()
            val result =
                async {
                    returnToSearchBookmark(
                        isAnchorLoaded = { retainedIndex != null },
                        isLoadingPage = { loading },
                        stillWanted = { true },
                        loadMatch = {
                            assertFalse(loading)
                            retainedIndex = 51
                            true
                        },
                        restore = { writes.add(checkNotNull(retainedIndex)) },
                    )
                }
            runCurrent()

            assertEquals(listOf(12), writes)
            assertTrue(loading)

            retainedIndex = null
            loading = false
            Snapshot.sendApplyNotifications()
            runCurrent()

            assertEquals(listOf(12, 51), writes)
            assertTrue(result.isCompleted)
        }

    /** A page can evict the row while the first return waits for its list measurement. */
    @Test
    fun recoversBookmarkEvictedBeforeTheFirstPlacement() =
        runTest {
            var anchorLoaded = true
            var placements = 0
            returnToSearchBookmark(
                isAnchorLoaded = { anchorLoaded },
                isLoadingPage = { false },
                stillWanted = { true },
                loadMatch = { true.also { anchorLoaded = true } },
                restore = {
                    placements += 1
                    (placements > 1).also { anchorLoaded = it }
                },
            )

            assertEquals(2, placements)
            assertTrue(anchorLoaded)
        }

    /** A prefetch that installs the saved row needs no second request. */
    @Test
    fun prefetchCanRestoreTheMissingBookmark() =
        runTest {
            var loading by mutableStateOf(true)
            var anchorLoaded = false
            var restored = false
            val result =
                async {
                    returnToSearchBookmark(
                        isAnchorLoaded = { anchorLoaded },
                        isLoadingPage = { loading },
                        stillWanted = { true },
                        loadMatch = { error("The prefetch already brought back the bookmark") },
                        restore = { true.also { restored = it } },
                    )
                }
            runCurrent()
            assertFalse(result.isCompleted)

            anchorLoaded = true
            loading = false
            Snapshot.sendApplyNotifications()
            runCurrent()

            assertTrue(result.isCompleted)
            assertTrue(restored)
        }

    /** A page already in flight at close holds the return, which pages back once that page ends. */
    @Test
    fun returnWaitsForAPageAlreadyInFlight() =
        runTest {
            var loading by mutableStateOf(true)
            var attempts = 0
            val result =
                async {
                    pageBackForSearchReturn({ loading }, { true }) {
                        attempts += 1
                        true
                    }
                }
            runCurrent()
            assertEquals(0, attempts)

            loading = false
            Snapshot.sendApplyNotifications()
            runCurrent()

            assertTrue(result.await())
            assertEquals(1, attempts)
        }

    /** A prefetch that starts before the return pages makes it report no progress, so it retries after that page. */
    @Test
    fun returnRetriesAfterAPrefetchTookThePager() =
        runTest {
            var loading by mutableStateOf(false)
            var attempts = 0
            val result =
                async {
                    pageBackForSearchReturn({ loading }, { true }) {
                        attempts += 1
                        if (attempts == 1) loading = true
                        attempts > 1
                    }
                }
            runCurrent()
            assertEquals(1, attempts)

            loading = false
            Snapshot.sendApplyNotifications()
            runCurrent()

            assertTrue(result.await())
            assertEquals(2, attempts)
        }

    /** A saved message that is really gone fails once, without waiting, when no page is loading. */
    @Test
    fun missingMessageFailsAfterOneAttempt() =
        runTest {
            var attempts = 0

            val available =
                pageBackForSearchReturn({ false }, { true }) {
                    attempts += 1
                    false
                }

            assertFalse(available)
            assertEquals(1, attempts)
        }

    /** Wires the session functions to a real scroll coordinator with a return held at a paging boundary. */
    private class Harness(
        private val scope: CoroutineScope,
    ) {
        val writer = RecordingWriter()
        val coordinator =
            ConversationScrollCoordinator(
                writer = writer,
                initialMode = ConversationScrollMode.ReadingHistory("reader", 0),
            )
        val navigation =
            ConversationNavigationState(
                initialFollowedLatestId = null,
                initialSeedTailAwaitingAuthoritative = false,
                surfaceState = ConversationSurfaceState(),
            )
        val paging = CompletableDeferred<Unit>()
        val returnedTo = mutableListOf<ConversationScrollBookmark>()

        /** Settles the reader at [at], opens search there and returns the bookmark the session saved. */
        fun openAt(at: ConversationScrollAnchor): ConversationScrollBookmark {
            coordinator.settleReadingAt(at)
            val bookmark = coordinator.bookmark(at)
            navigation.openSearchSession(bookmark, loadedTimeline = emptyList())
            return bookmark
        }

        /** Closes search the way the conversation screen does, capturing the intent at close time. */
        fun close() {
            val expectedIntent = coordinator.intentToken
            navigation.closeSearchSession(scope = scope, clearSearch = {}) { saved, _ ->
                paging.await()
                returnedTo += saved.bookmark
                coordinator.restoreBookmark(saved.bookmark, expectedIntent) { it.listIndex }
            }
        }
    }

    private data class ScrollWrite(
        val index: Int,
        val offset: Int,
    )

    /** Records every scroll the coordinator writes. */
    private class RecordingWriter : ConversationScrollWriter {
        val writes = mutableListOf<ScrollWrite>()
        override var firstVisibleItemIndex = 0

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writes += ScrollWrite(index, scrollOffset)
            firstVisibleItemIndex = index
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) = scrollToItem(index, scrollOffset)
    }

    private companion object {
        /** A transcript anchor for the message [messageId] at [listIndex]. */
        fun anchor(
            messageId: String,
            listIndex: Int,
            pixelOffset: Int = 0,
        ) = ConversationScrollAnchor(
            listIndex = listIndex,
            pixelOffset = pixelOffset,
            itemId = "msg:$messageId",
            messageId = messageId,
        )
    }
}
