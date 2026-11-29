package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #4373: an unread-mention jump whose lookup loaded another window and then found nothing to show puts the reader
 * back on their row and offset, unless a drag, a newer jump or an account switch took navigation first. The
 * behavioural cases drive the production lookup, mention search, navigation owner and scroll coordinator over a
 * paged transcript; the source checks pin how the jump and the navigator wire them.
 */
class ConversationMentionJumpReturnCoverageTest {
    @Test
    fun aLookupThatPagedAwayAndFailedReturnsTheReaderToTheirRowAndOffset() =
        runTest {
            val jump = MentionJumpHarness(boundary = "m30", newerPagesFail = true)

            val search = jump.lookUp()

            assertEquals(ConversationMentionSearch.Unavailable, search)
            assertEquals(1, jump.unavailableNotices)
            assertEquals("the reader's window is loaded back", 0, jump.transcript.start)
            assertEquals(listOf(ScrollWrite.Snap(jump.readerListIndex, READER_OFFSET)), jump.writer.writes)
        }

    @Test
    fun aLookupThatRanOutOfHistoryAfterMovingTheWindowAlsoReturnsTheReader() =
        runTest {
            val jump = MentionJumpHarness(boundary = "m55")

            val search = jump.lookUp()

            assertEquals(ConversationMentionSearch.Exhausted, search)
            assertEquals(1, jump.unavailableNotices)
            assertEquals(0, jump.transcript.start)
            assertEquals(listOf(ScrollWrite.Snap(jump.readerListIndex, READER_OFFSET)), jump.writer.writes)
        }

    @Test
    fun aLookupThatLoadedNoWindowLeavesTheReaderAlone() =
        runTest {
            // The read boundary is already in the reader's window and no newer history exists.
            val jump = MentionJumpHarness(boundary = "m8", historySize = WINDOW)

            val search = jump.lookUp()

            assertEquals(ConversationMentionSearch.Exhausted, search)
            assertEquals(1, jump.unavailableNotices)
            assertTrue(jump.writer.writes.isEmpty())
        }

    @Test
    fun aDragDuringTheLookupWinsOverTheReturn() =
        runTest {
            val jump = MentionJumpHarness(boundary = "m30", onNewerPage = { it.navigation.cancel() })

            jump.lookUp()

            assertEquals("a superseded jump reports nothing", 0, jump.unavailableNotices)
            assertTrue(jump.writer.writes.isEmpty())
            assertEquals("the window the reader scrolled is not reloaded", 25, jump.transcript.start)
        }

    @Test
    fun aNewerJumpDuringTheReturnWinsOverIt() =
        runTest {
            val jump =
                MentionJumpHarness(boundary = "m30", newerPagesFail = true, onReload = { it.navigation.begin() })

            jump.lookUp()

            assertEquals(1, jump.unavailableNotices)
            assertTrue("nothing scrolls over the newer jump", jump.writer.writes.isEmpty())
        }

    @Test
    fun aDragDuringTheReturnStopsItsReloadBeforeItReplacesTheWindow() =
        runTest {
            val reloading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val jump =
                MentionJumpHarness(
                    boundary = "m30",
                    newerPagesFail = true,
                    reloadPause = {
                        reloading.complete(Unit)
                        release.await()
                    },
                )
            val state = jump.navigationState
            state.navigateReplyJob = launch { jump.lookUp() }

            reloading.await()
            state.cancelForReaderScroll()
            release.complete(Unit)
            state.navigateReplyJob?.join()

            assertEquals(1, jump.unavailableNotices)
            assertEquals("the reload stops before it replaces the dragged window", 25, jump.transcript.start)
            assertTrue(jump.writer.writes.isEmpty())
        }

    @Test
    fun aLookupThatOnlyPagedNewerAlsoReturnsTheReader() =
        runTest {
            // The read boundary is in the reader's window, so only newer pages move it before history runs out.
            val jump = MentionJumpHarness(boundary = "m8")

            val search = jump.lookUp()

            assertEquals(ConversationMentionSearch.Exhausted, search)
            assertEquals(1, jump.unavailableNotices)
            assertEquals(0, jump.transcript.start)
            assertEquals(listOf(ScrollWrite.Snap(jump.readerListIndex, READER_OFFSET)), jump.writer.writes)
        }

    @Test
    fun aRepeatTapAfterTheWindowMovedStillReturnsTheReaderToTheFirstTapsRow() =
        runTest {
            var carried: ConversationScrollBookmark? = null
            val jump =
                MentionJumpHarness(
                    boundary = "m30",
                    onNewerPage = {
                        // The repeat tap reads the first jump's position before it supersedes it.
                        if (carried == null) {
                            carried = it.lastLookup?.unreturnedBookmark()
                            it.navigation.begin()
                            it.newerPagesFail = true
                        }
                    },
                )

            jump.lookUp()
            assertEquals("the superseded first tap reports nothing", 0, jump.unavailableNotices)
            assertEquals(25, jump.transcript.start)
            val search = jump.lookUp(unreturned = requireNotNull(carried))

            assertEquals(ConversationMentionSearch.Unavailable, search)
            assertEquals(1, jump.unavailableNotices)
            assertEquals("the first tap's window is loaded back", 0, jump.transcript.start)
            assertEquals(listOf(ScrollWrite.Snap(jump.readerListIndex, READER_OFFSET)), jump.writer.writes)
        }

    @Test
    fun onlyAnUnsettledJumpThatStillOwnsNavigationHandsItsPositionOn() =
        runTest {
            val navigation = MessageTargetNavigationOwner()
            val saved =
                ConversationScrollBookmark(
                    anchor =
                        ConversationScrollAnchor(
                            listIndex = 3,
                            pixelOffset = 0,
                            itemId = "msg:m4",
                            messageId = "m4",
                        ),
                    settledMode = ConversationScrollMode.ReadingHistory("m4", 0),
                    intentRevision = 0,
                )

            suspend fun lookup(request: MessageTargetNavigationOwner.Request) =
                ConversationMentionLookup(request::isCurrent, { saved }, {}, {}).also { it.load { true } }

            assertEquals(saved, lookup(navigation.begin()).unreturnedBookmark())
            val unloaded = ConversationMentionLookup({ true }, { saved }, {}, {})
            assertEquals("a jump that loaded nothing has nothing to hand on", null, unloaded.unreturnedBookmark())
            val dragged = lookup(navigation.begin())
            navigation.cancel()
            assertEquals("a drag drops it", null, dragged.unreturnedBookmark())
            val landed = lookup(navigation.begin()).apply { landed() }
            assertEquals("a landed jump has nothing to return", null, landed.unreturnedBookmark())
            val returned = lookup(navigation.begin()).apply { failed() }
            assertEquals("a jump that put the reader back is done", null, returned.unreturnedBookmark())
        }

    @Test
    fun theMentionJumpRoutesEveryWindowLoadAndFailureThroughTheLookup() {
        val jump =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationUnreadMentionJump.kt")
        val search = jump.functionBody("nextUnreadMentionTarget")
        val visit = jump.functionBody("jumpToNextUnreadMention")
        val lookup = jump.substringAfter("private fun mentionLookup(").substringBefore("\n\n")

        assertTrue(
            "the read-boundary load is a lookup load",
            "loadMessage = { lookup.load { controller.loadUntilMessageAvailable(it) } }" in search,
        )
        assertTrue(
            "every newer page is a lookup load",
            "isCurrent() && lookup.load { controller.loadNewerTimelinePage() }" in search,
        )
        assertTrue("the target load is a lookup load", "lookup.load { controller.loadUntilMessageAvailable(" in visit)
        assertTrue("a failed search goes through the lookup", "lookup.failed()" in search)
        assertEquals(
            "each failed visit step goes through the lookup",
            2,
            Regex("""lookup\.failed\(\)""").findAll(visit).count(),
        )
        assertTrue(
            "no failure path reports without the lookup",
            "toast_original_message_unavailable" !in search &&
                "toast_original_message_unavailable" !in visit &&
                "toast_original_message_unavailable" in lookup &&
                jump.split("toast_original_message_unavailable").size == 2,
        )
    }

    @Test
    fun eachJumpOwnsItsLookupAndReturnsThroughTheSharedRestore() {
        val jump =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationUnreadMentionJump.kt")
        val visit = jump.functionBody("jumpToNextUnreadMention")
        val lookup = jump.substringAfter("private fun mentionLookup(").substringBefore("\n\n")

        assertTrue(
            "the lookup is owned by this jump's request",
            "ownsNavigation = navigationRequest::isCurrent" in lookup,
        )
        assertTrue(
            "the reader returns through the shared landing restore, under the same request",
            "inputs.messageNavigator.restoreReader(before, navigationRequest::isCurrent)" in lookup,
        )
        assertTrue(
            "the position is the coordinator's bookmark of the current anchor",
            "bookmark = { scrollCoordinator.bookmark(currentScrollAnchor()) }" in lookup,
        )
        val unreturned = visit.indexOf("val unreturned = activeLookup?.unreturnedBookmark()")
        assertTrue(
            "a repeat tap takes over the previous jump's position before superseding it",
            unreturned >= 0 && unreturned < visit.indexOf("navigationState.targetNavigation.begin()"),
        )
        assertTrue(
            "the new jump starts from it and becomes the one a later tap reads",
            "mentionLookup(inputs, navigationRequest, unreturned).also { activeLookup = it }" in visit,
        )
        val landed = visit.indexOf("lookup.landed()")
        assertTrue(
            "only a jump that reached its mention hands nothing on",
            landed > visit.indexOf("if (!reached || !navigationRequest.isCurrent()) return@launch"),
        )

        val navigator =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMessageNavigator.kt")
        val marker = "suspend fun restoreReader("
        assertTrue("the navigator owns the shared restore", marker in navigator)
        val restore = navigator.substringAfter(marker).substringBefore("\n    /**")
        assertTrue(
            "the shared restore is the search-result landing restore",
            "scrollCoordinator.restoreReaderAfterLanding(" in restore,
        )
    }

    @Test
    fun aDragStopsTheJobAndAKeptMessageJumpSupersedesAnUnfinishedMentionJump() {
        val dir = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        val started = appModuleSource("$dir/ConversationScreen.kt").functionBody("onReaderScrollStarted")
        assertTrue("a reader scroll stops the navigation job", "navigationState.cancelForReaderScroll()" in started)
        val visit = appModuleSource("$dir/ConversationUnreadMentionJump.kt").functionBody("jumpToNextUnreadMention")
        assertTrue("the mention jump runs as that job", "navigationState.navigateReplyJob =" in visit)
        val kept = appModuleSource("$dir/ConversationMessageNavigator.kt").functionBody("jumpToKeptMessage")
        val claim = kept.indexOf("navigationState.targetNavigation.begin()")
        assertTrue(
            "a kept-message jump cancels the earlier job and claims navigation first",
            kept.indexOf("navigationState.navigateReplyJob?.cancel()") in 0 until claim,
        )
        assertTrue("it runs as the navigation job", kept.indexOf("navigationState.navigateReplyJob =") > claim)
        assertTrue(
            "it centers and highlights only while it still owns navigation",
            "if (centered && navigationRequest.isCurrent()) showTransientMessageHighlight(messageIdHex)" in kept,
        )
    }

    /**
     * A reader in the oldest window of a [historySize]-row transcript, reading [READER] at [READER_OFFSET], taps the
     * jump. The read [boundary] sits in a later window and no row mentions them.
     */
    private class MentionJumpHarness(
        private val boundary: String,
        historySize: Int = HISTORY,
        var newerPagesFail: Boolean = false,
        private val onNewerPage: (MentionJumpHarness) -> Unit = {},
        private val onReload: (MentionJumpHarness) -> Unit = {},
        private val reloadPause: suspend () -> Unit = {},
    ) {
        val transcript = PagedTranscript(List(historySize) { "m$it" })
        val writer = RecordingScrollWriter()
        val navigationState = ConversationNavigationState(null, false, ConversationSurfaceState())
        val navigation = navigationState.targetNavigation
        var unavailableNotices = 0
        private val coordinator =
            ConversationScrollCoordinator(
                writer = writer,
                initialMode = ConversationScrollMode.ReadingHistory(READER, READER_OFFSET),
            )
        val readerListIndex: Int get() = requireNotNull(transcript.listIndexOf(READER))

        var lastLookup: ConversationMentionLookup? = null
            private set

        suspend fun lookUp(unreturned: ConversationScrollBookmark? = null): ConversationMentionSearch {
            val request = navigation.begin()
            val lookup =
                ConversationMentionLookup(
                    ownsNavigation = request::isCurrent,
                    bookmark = { coordinator.bookmark(readerAnchor()) },
                    unavailable = { unavailableNotices++ },
                    restoreReader = { before ->
                        coordinator.restoreReaderAfterLanding(
                            bookmark = before,
                            ownsNavigation = request::isCurrent,
                            resolveAnchorIndex = { saved -> saved.messageId?.let(transcript::listIndexOf) },
                            rematerialize = { id ->
                                onReload(this)
                                reloadPause()
                                transcript.loadAround(id)
                            },
                            returnToNewest = { error("the reader was reading history") },
                        )
                    },
                    unreturned = unreturned,
                ).also { lastLookup = it }
            val search =
                resolveFirstUnreadMention(
                    readAnchorMessageId = boundary,
                    firstUnreadMessageId = null,
                    timeline = transcript::rows,
                    mentionsActiveAccount = { false },
                    loadMessage = { id -> lookup.load { transcript.loadAround(id) } },
                    hasMoreAfter = transcript::hasMoreAfter,
                    loadNewer = {
                        onNewerPage(this)
                        request.isCurrent() && lookup.load { !newerPagesFail && transcript.pageNewer() }
                    },
                    isCurrent = request::isCurrent,
                )
            if (request.isCurrent() && search !is ConversationMentionSearch.Found) lookup.failed()
            return search
        }

        private fun readerAnchor() =
            ConversationScrollAnchor(
                listIndex = readerListIndex,
                pixelOffset = READER_OFFSET,
                itemId = "msg:$READER",
                messageId = READER,
            )
    }

    /** A bounded window of [WINDOW] rows over [ids], starting at [start]. */
    private class PagedTranscript(
        private val ids: List<String>,
    ) {
        var start = 0
            private set

        fun rows(): List<TimelineMessage> = ids.drop(start).take(WINDOW).map(::message)

        fun hasMoreAfter(): Boolean = start + WINDOW < ids.size

        /** The reversed list index of a loaded row, or null when the window does not hold it. */
        fun listIndexOf(id: String): Int? {
            val position = ids.indexOf(id) - start
            return if (position in 0 until WINDOW && start + position < ids.size) WINDOW - 1 - position else null
        }

        /** A window jump that recenters on [id]. */
        fun loadAround(id: String): Boolean {
            val index = ids.indexOf(id)
            if (index < 0) return false
            start = (index - WINDOW / 2).coerceIn(0, (ids.size - WINDOW).coerceAtLeast(0))
            return true
        }

        fun pageNewer(): Boolean {
            if (!hasMoreAfter()) return false
            start = (start + WINDOW / 2).coerceAtMost(ids.size - WINDOW)
            return true
        }
    }

    private sealed interface ScrollWrite {
        data class Snap(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite

        data class Animate(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite
    }

    private class RecordingScrollWriter : ConversationScrollWriter {
        val writes = mutableListOf<ScrollWrite>()
        override var firstVisibleItemIndex = 0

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

    private companion object {
        const val HISTORY = 60
        const val WINDOW = 10
        const val READER = "m4"
        const val READER_OFFSET = 48

        fun message(id: String): TimelineMessage =
            TimelineMessage(
                id = "msg:$id",
                record =
                    AppMessageRecordFfi(
                        invalidated = false,
                        messageIdHex = id,
                        direction = "received",
                        groupIdHex = "group",
                        sender = "peer",
                        plaintext = "body-$id",
                        contentTokens =
                            MarkdownDocumentFfi(
                                truncated = false,
                                blocks = emptyList(),
                                blankLinesBefore = ByteArray(0),
                            ),
                        kind = 9uL,
                        tags = emptyList(),
                        sourceEpoch = null,
                        retentionSeconds = null,
                        retentionExpiresAt = null,
                        recordedAt = 1uL,
                        receivedAt = 1uL,
                        sticker = null,
                    ),
                status = MessageStatus.Received,
            )
    }
}
