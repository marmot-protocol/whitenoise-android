package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

internal const val UNREAD_VIEWPORT_END = 500
internal const val SHORT_UNREAD_HEIGHT = 80

/** A short unread row's beginning meets the top of the clear viewport at its height less the viewport end. */
internal const val SHORT_UNREAD_READING_START = SHORT_UNREAD_HEIGHT - UNREAD_VIEWPORT_END

/** Shared writers and builders for the scroll coordinator test classes. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ConversationScrollCoordinatorTestSupport {
    internal fun assertSearchAfterFastForegroundRestore(userTookOver: Boolean) =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val before = anchor(messageId = "paused", listIndex = 18)
            val originalIntent = coordinator.intentToken.revision
            var attempts = 0

            fun ownsSearch() = coordinator.intentToken.revision == originalIntent

            val search =
                async {
                    coordinator.placeSearchResultAcrossForegroundRestore(::ownsSearch) {
                        val completed =
                            coordinator.programmaticJump("hit", ConversationScrollReason.FocusMessage) {
                                if (++attempts == 1) CompletableDeferred<Unit>().await()
                                scrollToItem(30, 0)
                            }
                        if (completed) SearchResultPlacementOutcome.PLACED else SearchResultPlacementOutcome.SUPERSEDED
                    }
                }
            runCurrent()
            assertEquals(1, attempts)

            val token = coordinator.beginRestoreAt(before, structure = timelineStructure())
            assertTrue(coordinator.completeRestore(token, restoreGeometry, anchorIndex = 18, tailIndex = 0))
            assertFalse(coordinator.foregroundRestorePending)
            assertFalse(search.isCompleted)
            if (userTookOver) coordinator.onUserGestureStarted(before)

            if (userTookOver) {
                assertEquals(SearchResultPlacementOutcome.SUPERSEDED, search.await())
                assertEquals(1, attempts)
                assertTrue(writer.writes.isEmpty())
            } else {
                assertEquals(SearchResultPlacementOutcome.PLACED, search.await())
                assertEquals(2, attempts)
                assertEquals(listOf(ScrollWrite.Snap(30, 0)), writer.writes)
            }
        }

    /** Appends [ids], oldest first, as a burst whose rows sit at list indices newest-first from zero. */
    internal suspend fun appendBurst(
        coordinator: ConversationScrollCoordinator,
        list: IncomingAppendTestList,
        ids: List<String>,
    ) = coordinator.followAppendOrRevealIncomingStart(
        candidates = ids.map(::incoming),
        probeFor = { candidate -> list.probe { ids.lastIndex - ids.indexOf(candidate.messageId) } },
        resolveTailIndex = { 0 },
        awaitFrame = list::frame,
    )

    /** Appends a two-row burst (first at index 1, second at index 0) and asserts it lands on the first row. */
    internal suspend fun assertBurstLandsOnFirstRow(
        heightsPx: List<Int>,
        expectedWrites: List<Pair<Int, Int>>,
    ) {
        val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = heightsPx)
        list.settle(index = 2)
        val coordinator = ConversationScrollCoordinator(list)
        val outcome =
            coordinator.followAppendOrRevealIncomingStart(
                candidates = listOf(incoming("first"), incoming("second")),
                probeFor = { candidate -> list.probe { if (candidate.messageId == "first") 1 else 0 } },
                resolveTailIndex = { 0 },
                awaitFrame = list::frame,
            )
        val revealed = outcome as ConversationIncomingAppendOutcome.RevealedReadingStart
        assertEquals("first", revealed.anchor.messageId)
        assertEquals(expectedWrites, list.writes)
        assertEquals(ConversationScrollMode.ReadingHistory("first", expectedWrites.last().second), coordinator.mode)
    }

    /** A measured unread row shorter than the 500 px clear viewport, so its reading start is a negative offset. */
    internal val shortUnreadRowLayout: (Int) -> ConversationMentionJumpLayout = {
        ConversationMentionJumpLayout(viewportEndOffsetPx = UNREAD_VIEWPORT_END, itemHeightPx = SHORT_UNREAD_HEIGHT)
    }

    /** Builds an incoming landing candidate with its presentation identity. */
    internal fun incoming(messageId: String) = ConversationIncomingAppendCandidate(messageId, "msg:$messageId")

    internal fun anchor(
        messageId: String?,
        itemId: String? = messageId?.let { "msg:$it" },
        listIndex: Int,
        pixelOffset: Int = 0,
    ) = ConversationScrollAnchor(
        listIndex = listIndex,
        pixelOffset = pixelOffset,
        itemId = itemId,
        messageId = messageId,
    )

    internal fun readingCoordinator(
        writer: ConversationScrollWriter,
        messageId: String,
        pixelOffset: Int,
    ) = ConversationScrollCoordinator(writer, ConversationScrollMode.ReadingHistory(messageId, pixelOffset))

    internal fun timelineStructure(vararg messageIds: String) =
        ConversationTimelineStructure(
            rowKeys = messageIds.map { messageId -> "msg:$messageId" to messageId },
            olderHeaderCount = 0,
        )

    internal val restoreGeometry = ConversationForegroundGeometry(720, 0, 96)

    /** Pauses at [at]; the snapshot structure defaults to the anchor's own row. */
    internal fun ConversationScrollCoordinator.beginRestoreAt(
        at: ConversationScrollAnchor,
        geometry: ConversationForegroundGeometry = restoreGeometry,
        structure: ConversationTimelineStructure = at.messageId?.let { timelineStructure(it) } ?: timelineStructure(),
    ) = beginForegroundRestore(ConversationForegroundSnapshot(bookmark(at), geometry, structure))

    /** Resumes [token]; a null [structure] keeps the paused snapshot's structure. */
    internal suspend fun ConversationScrollCoordinator.completeRestore(
        token: ConversationForegroundRestoreToken,
        geometry: ConversationForegroundGeometry,
        anchorIndex: Int?,
        tailIndex: Int,
        structure: ConversationTimelineStructure? = null,
    ): Boolean {
        val resolveAnchor: (ConversationScrollAnchor) -> Int? = { anchorIndex }
        return if (structure == null) {
            completeForegroundRestore(token, geometry, resolveAnchorIndex = resolveAnchor) { tailIndex }
        } else {
            completeForegroundRestore(token, geometry, structure, null, resolveAnchor) { tailIndex }
        }
    }

    internal data class SentTailGeometry(
        val tailOffset: Int,
        val viewportEnd: Int,
        val padding: Int,
        val viewportSize: Int,
        val tailSize: Int = 64,
    ) {
        fun asTailLayout() =
            ConversationTailLayout(
                lastRowHeightPx = tailSize,
                tailOffsetPx = tailOffset,
                tailSizePx = tailSize,
                viewportStartOffsetPx = -padding,
                viewportEndOffsetPx = viewportEnd,
                beforeContentPaddingPx = padding,
                viewportSizePx = viewportSize,
            )
    }

    internal sealed interface ScrollWrite {
        data class Snap(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite

        data class Animate(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite
    }

    internal class RecordingScrollWriter : ConversationScrollWriter {
        val writes = mutableListOf<ScrollWrite>()
        val nextMeasureRequests = mutableListOf<Int>()
        override var firstVisibleItemIndex = 0

        override fun requestTailOnNextMeasure(index: Int) {
            nextMeasureRequests += index
        }

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writes += ScrollWrite.Snap(index, scrollOffset)
            firstVisibleItemIndex = index
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writes += ScrollWrite.Animate(index, scrollOffset)
            firstVisibleItemIndex = index
        }
    }

    internal class BlockingScrollWriter : ConversationScrollWriter {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        override var firstVisibleItemIndex = 0

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }
    }
}
