package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationHeaderFfi
import dev.ipf.marmotkit.ConversationMessageFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.ConversationReactionFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscriptionInterface
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationWindowHandleTest {
    /** The initial replacement becomes the seam's page and its sidecar carries references and header. */
    @Test
    fun snapshotBecomesPageAndFrame() {
        val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1", "m2")))
        val handle = FfiConversationWindowHandle(fake, release = fake::release)
        val page = handle.snapshot()
        assertEquals(listOf("m1", "m2"), page?.messages?.map { it.messageIdHex })
        assertTrue(page?.hasMoreBefore == true)
        val frame = handle.latestWindowFrame()
        assertEquals(setOf("m1", "m2"), frame?.references?.keys)
        assertTrue(frame?.header?.capabilities?.canSend == true)
    }

    /** Authoritative `mentionsViewer` flags follow the frame, survive retained extensions and clear on reset. */
    @Test
    fun windowStateRetainsMentionsViewerAcrossContiguousExtensionsAndClears() {
        val state = ConversationWindowState()
        assertNull(state.mentionsViewer("m1"))

        val firstFrame =
            snapshot(sequence = 1uL, messageIds = listOf("m1", "m2")).toFrame().let { frame ->
                frame.copy(
                    references =
                        frame.references.mapValues { (id, ref) ->
                            ref.copy(mentionsViewer = id == "m1")
                        },
                )
            }
        state.install(firstFrame, retainedMessageIds = setOf("m1", "m2"))
        assertEquals(true, state.mentionsViewer("m1"))
        assertEquals(false, state.mentionsViewer("m2"))

        // Window slides newer: m1 is retained in timelineRecords, m2 is evicted, m3 enters as a mention.
        val secondFrame =
            snapshot(sequence = 2uL, messageIds = listOf("m3")).toFrame().let { frame ->
                frame.copy(
                    references = frame.references.mapValues { (_, ref) -> ref.copy(mentionsViewer = true) },
                )
            }
        state.install(secondFrame, retainedMessageIds = setOf("m1", "m3"))
        assertEquals(true, state.mentionsViewer("m1"))
        assertNull(state.mentionsViewer("m2"))
        assertEquals(true, state.mentionsViewer("m3"))

        state.clear()
        assertNull(state.mentionsViewer("m1"))
        assertNull(state.mentionsViewer("m3"))
    }

    /** Older or duplicate replacements are skipped by the receive loop; a newer one is delivered. */
    @Test
    fun nextWindowSkipsStaleReplacements() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 5uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.emit(snapshot(sequence = 5uL, messageIds = listOf("dup")))
            fake.emit(snapshot(sequence = 4uL, messageIds = listOf("old")))
            fake.emit(snapshot(sequence = 6uL, messageIds = listOf("m1", "m2")))
            val next = handle.nextWindow()
            assertEquals(listOf("m1", "m2"), next?.messages?.map { it.messageIdHex })
            assertEquals(6uL, handle.latestWindowFrame()?.revision?.sequence)
        }

    /** Paging quotes the installed revision, and a stale command falls back to the newest installed page. */
    @Test
    fun pagingQuotesRevisionAndStaleFallsBack() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            val initial = handle.snapshot()
            val paged = handle.paginateBackwards(50u).pageOrCurrent()
            assertEquals(listOf(1uL to ConversationPageDirectionFfi.OLDER), fake.pageCalls)
            assertEquals(listOf("m1", "m1-older"), paged.messages.map { it.messageIdHex })
            fake.failNextCommandWith = MarmotKitException.ConversationWindowStale()
            val fallback = handle.paginateForwards(50u).pageOrCurrent()
            assertSame(paged, fallback)
            assertEquals(2uL, handle.latestWindowFrame()?.revision?.sequence)
            assertFalse(initial === fallback)
        }

    /** Stream-first delivery acknowledges one successful page without moving history twice. */
    @Test
    fun streamFirstPageAcknowledgesTheExactInstalledRevision() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.beforeCommandReply = { replacement ->
                fake.emit(replacement)
                handle.nextWindow()
            }
            val outcome = handle.paginateBackwards(50u)
            assertTrue(outcome is TimelinePageOutcome.Advanced)
            assertSame(handle.latestInstalledWindow()?.page, outcome.pageOrCurrent())
            assertEquals(1, fake.pageCalls.size)
            assertEquals(2uL, handle.latestWindowFrame()?.revision?.sequence)
        }

    /** A command-first echo is dropped once; the next real update remains deliverable. */
    @Test
    fun commandFirstPageDoesNotDeliverItsStreamEchoAgain() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.beforeCommandReply = { fake.emit(it) }
            assertTrue(handle.paginateBackwards(50u) is TimelinePageOutcome.Advanced)
            fake.emit(snapshot(sequence = 3uL, messageIds = listOf("next")))
            assertEquals(listOf("next"), handle.nextWindow()?.messages?.map { it.messageIdHex })
            assertEquals(1, fake.pageCalls.size)
        }

    /** A later viewport wins presentation without repeating the already completed relative page. */
    @Test
    fun newerViewportKeepsTheSuccessfulCommandAcknowledged() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.beforeCommandReply = {
                fake.emit(snapshot(sequence = 3uL, messageIds = listOf("newer-viewport")))
                handle.nextWindow()
            }
            val outcome = handle.paginateBackwards(50u) as TimelinePageOutcome.Advanced
            assertEquals(listOf("newer-viewport"), outcome.page.messages.map { it.messageIdHex })
            assertEquals(1, fake.pageCalls.size)
            assertEquals(3uL, handle.latestWindowFrame()?.revision?.sequence)
        }

    /** A content-only replacement can overtake both the successful page's echo and its reply. */
    @Test
    fun newerContentUpdateDoesNotRepeatASuccessfulPage() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.beforeCommandReply = { completed ->
                fake.emit(completed.copy(revision = completed.revision.copy(sequence = 3uL)))
                handle.nextWindow()
            }
            val outcome = handle.paginateBackwards(50u) as TimelinePageOutcome.Advanced
            assertSame(handle.latestInstalledWindow()?.page, outcome.page)
            assertEquals(listOf("m1", "m1-older"), outcome.page.messages.map { it.messageIdHex })
            assertEquals(3uL, handle.latestWindowFrame()?.revision?.sequence)
            assertEquals(1, fake.pageCalls.size)
        }

    /** A newer stream revision cannot turn a native timeout/not-ready failure into command success. */
    @Test
    fun streamReplacementDoesNotAcknowledgeAFailedCommand() =
        runTest {
            val failures =
                listOf(
                    MarmotKitException.ConversationWindowTimedOut() to ConversationWindowUnchangedReason.TIMED_OUT,
                    MarmotKitException.ConversationWindowNotReady() to ConversationWindowUnchangedReason.NOT_READY,
                )
            val replacements =
                listOf(listOf("m1"), listOf("m1", "newer"), listOf("other-viewport"), listOf("older", "m1"))
            for ((failure, reason) in failures) {
                for (messageIds in replacements) {
                    val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
                    val handle = FfiConversationWindowHandle(fake, release = fake::release)
                    handle.snapshot()
                    fake.beforeCommandReply = {
                        fake.emit(snapshot(sequence = 3uL, messageIds = messageIds))
                        handle.nextWindow()
                        throw failure
                    }
                    val outcome = handle.paginateBackwards(50u) as TimelinePageOutcome.Unchanged
                    assertEquals(reason, outcome.reason)
                    assertEquals(ConversationWindowRevisionFfi("gen", 1uL), outcome.requestedRevision)
                    assertSame(handle.latestInstalledWindow()?.page, outcome.current)
                    assertEquals(messageIds, outcome.current?.messages?.map { it.messageIdHex })
                    assertEquals(3uL, handle.latestWindowFrame()?.revision?.sequence)
                    assertEquals(1, fake.pageCalls.size)
                    handle.close()
                }
            }
        }

    /** A foreign generation must never acknowledge or replace the active window. */
    @Test
    fun foreignCommandReplyCannotReplaceTheActiveWindow() =
        runTest {
            val fake =
                FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1"), generation = "active"))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            val initial = handle.snapshot()
            // The fake's command replies use generation "gen", distinct from the installed handle.
            val outcome = handle.paginateBackwards(50u) as TimelinePageOutcome.Unchanged
            assertEquals(ConversationWindowUnchangedReason.SUPERSEDED, outcome.reason)
            assertSame(initial, outcome.current)
            assertEquals("active", handle.latestWindowFrame()?.revision?.generation)
        }

    /** Exact stream echoes also acknowledge anchor, reply/unread jumps and return-to-latest commands. */
    @Test
    fun streamFirstNavigationKeepsItsSuccessfulOutcome() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.beforeCommandReply = { replacement ->
                fake.emit(replacement)
                handle.nextWindow()
            }
            assertSame(handle.setVisibleAnchor("m1"), handle.latestInstalledWindow()?.page)
            val jumped = handle.jumpToMessage("m1") as ConversationJumpOutcome.Window
            assertTrue(jumped.outcome is TimelinePageOutcome.Advanced)
            assertSame(jumped.outcome.pageOrCurrent(), handle.latestInstalledWindow()?.page)
            val returned = handle.returnToLatest()
            assertTrue(returned is TimelinePageOutcome.Advanced)
            assertSame(returned.pageOrCurrent(), handle.latestInstalledWindow()?.page)
            assertEquals(4uL, handle.latestWindowFrame()?.revision?.sequence)
            assertTrue(fake.pageCalls.isEmpty())
        }

    /** A missing jump target stays distinct from a retryable not-ready window. */
    @Test
    fun jumpDistinguishesMissingTargetFromRetryableDelay() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowNotReady()
            val delayed = handle.jumpToMessage("m1") as ConversationJumpOutcome.Window
            assertEquals(
                ConversationWindowUnchangedReason.NOT_READY,
                (delayed.outcome as TimelinePageOutcome.Unchanged).reason,
            )
            fake.failNextCommandWith = MarmotKitException.ConversationWindowMessageNotRetained()
            assertSame(ConversationJumpOutcome.Missing, handle.jumpToMessage("gone"))
        }

    /** Return to latest preserves retryable not-ready and stale outcomes and clears after a stream revision advance. */
    @Test
    fun returnToLatestDistinguishesRetryableDelaysAndClearsAfterStreamAdvance() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowNotReady()
            assertEquals(
                ConversationWindowUnchangedReason.NOT_READY,
                (handle.returnToLatest() as TimelinePageOutcome.Unchanged).reason,
            )
            fake.failNextCommandWith = MarmotKitException.ConversationWindowStale()
            assertEquals(
                ConversationWindowUnchangedReason.SUPERSEDED,
                (handle.returnToLatest() as TimelinePageOutcome.Unchanged).reason,
            )
            // Stream nextWindow advances installer revision independently without holding the controller's call guard.
            fake.emit(snapshot(sequence = 2uL, messageIds = listOf("m1", "m2")))
            assertNotNull(handle.nextWindow())
            assertEquals(2uL, handle.latestWindowFrame()?.revision?.sequence)
            assertTrue(handle.returnToLatest() is TimelinePageOutcome.Advanced)
            assertEquals(3uL, handle.latestWindowFrame()?.revision?.sequence)
        }

    /** A malformed anchor id, such as an optimistic row's local id, is absorbed instead of escaping to the caller. */
    @Test
    fun invalidAnchorIdKeepsTheWindow() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.InvalidHex("Invalid character '-' at position 8")
            assertNull(handle.setVisibleAnchor("0d2b6c1e-4f6a-4b1e-9c1d-optimistic"))
            assertEquals(1uL, handle.latestWindowFrame()?.revision?.sequence)
        }

    /** The page and sidecar of one installed replacement are handed out together, never from mixed revisions. */
    @Test
    fun latestInstalledWindowPairsPageAndFrame() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            val paged = handle.paginateBackwards(50u).pageOrCurrent()
            val installed = handle.latestInstalledWindow()
            assertSame(paged, installed?.page)
            assertEquals(2uL, installed?.frame?.revision?.sequence)
            assertEquals(setOf("m1", "m1-older"), installed?.frame?.references?.keys)
        }

    /** A not-ready stream is retryable: the loop keeps receiving and delivers the next real replacement. */
    @Test
    fun notReadyStreamKeepsReceiving() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextReceiveWith = MarmotKitException.ConversationWindowNotReady()
            fake.emit(snapshot(sequence = 2uL, messageIds = listOf("m1", "m2")))
            val next = handle.nextWindow()
            assertEquals(listOf("m1", "m2"), next?.messages?.map { it.messageIdHex })
            assertEquals(1, fake.receiveFailures)
        }

    /** A terminal stream error ends the stream instead of throwing, so the controller reopens the window. */
    @Test
    fun terminalStreamErrorEndsTheStream() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextReceiveWith = MarmotKitException.ConversationWindowQuery("closed")
            assertNull(handle.nextWindow())
        }

    /** An initial snapshot the runtime cannot answer yields no page rather than an error. */
    @Test
    fun unavailableSnapshotYieldsNoPage() {
        val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
        fake.failNextSnapshotWith = MarmotKitException.ConversationWindowNotReady()
        val handle = FfiConversationWindowHandle(fake, release = fake::release)
        assertNull(handle.snapshot())
        assertNull(handle.latestWindowFrame())
    }

    /** Teardown never fails the caller, even when the runtime already released the window. */
    @Test
    fun teardownAbsorbsRuntimeFailures() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = emptyList()))
            val release: () -> Unit = { throw MarmotKitException.ConversationWindowQuery("gone") }
            val handle = FfiConversationWindowHandle(fake, release = release)
            fake.failCancelWith = MarmotKitException.ConversationWindowQuery("gone")
            handle.cancel()
            handle.close()
        }

    /** Cancel reaches the native window and close releases it. */
    @Test
    fun cancelAndCloseReachTheWindow() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = emptyList()))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.cancel()
            handle.close()
            assertTrue(fake.cancelled)
            assertTrue(fake.released)
        }

    /** A page that misses the window deadline reports TIMED_OUT and keeps the installed page. */
    @Test
    fun pageTimeoutReportsTimedOutAndKeepsInstalledPage() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            val initial = handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowTimedOut()
            val outcome = handle.paginateBackwards(50u)
            val unchanged = outcome as TimelinePageOutcome.Unchanged
            assertEquals(ConversationWindowUnchangedReason.TIMED_OUT, unchanged.reason)
            assertSame(initial, unchanged.current)
        }

    /** A not-ready page reports NOT_READY; this seam does not retry on the caller's behalf. */
    @Test
    fun pageNotReadyReportsNotReadyWithoutRetryingHere() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowNotReady()
            val outcome = handle.paginateBackwards(50u)
            assertEquals(ConversationWindowUnchangedReason.NOT_READY, (outcome as TimelinePageOutcome.Unchanged).reason)
            assertEquals(listOf(1uL to ConversationPageDirectionFfi.OLDER), fake.pageCalls)
        }

    /** A superseded page reports SUPERSEDED and hands back the same installed page instance. */
    @Test
    fun pageStaleReportsSupersededWithTheSamePageInstance() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            val paged = handle.paginateBackwards(50u).pageOrCurrent()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowStale()
            val outcome = handle.paginateForwards(50u)
            val unchanged = outcome as TimelinePageOutcome.Unchanged
            assertEquals(ConversationWindowUnchangedReason.SUPERSEDED, unchanged.reason)
            assertSame(paged, unchanged.current)
        }

    /** A full window with its anchor at the oldest row can move forward from the retained raw tail. */
    @Test
    fun forwardPageMovesPastTheSaturatedAnchor() =
        runTest {
            val ids = List(CONVERSATION_WINDOW_MAX_ROWS.toInt()) { "m$it" }
            val initial =
                snapshot(sequence = 1uL, messageIds = ids).copy(
                    hasMoreAfter = true,
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.RETAINED, 0u),
                )
            val fake = FakeConversationWindow(initial)
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()

            fake.beforeCommandReply = { replacement ->
                fake.emit(replacement)
                handle.nextWindow()
            }

            val next = handle.paginateForwards(50u) as TimelinePageOutcome.Advanced
            val messageIds = next.page.messages.map { it.messageIdHex }

            assertEquals(listOf(1uL to ids.last()), fake.anchorCalls)
            assertEquals(listOf(2uL to ConversationPageDirectionFfi.NEWER), fake.pageCalls)
            assertEquals(ids.drop(50), messageIds.take(150))
            assertEquals("new-49", messageIds.last())
        }

    /** An unavailable anchor command keeps the original response and does not issue a second command. */
    @Test
    fun forwardPagePreservesAnchorFailure() =
        runTest {
            val ids = List(CONVERSATION_WINDOW_MAX_ROWS.toInt()) { "m$it" }
            val fake =
                FakeConversationWindow(
                    snapshot(sequence = 1uL, messageIds = ids).copy(
                        hasMoreAfter = true,
                        anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.RETAINED, 0u),
                    ),
                )
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            val initial = handle.snapshot()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowNotReady()

            val outcome = handle.paginateForwards(50u) as TimelinePageOutcome.Unchanged

            assertEquals(ConversationWindowUnchangedReason.NOT_READY, outcome.reason)
            assertSame(initial, outcome.current)
            assertEquals(listOf(1uL to ids.last()), fake.anchorCalls)
            assertTrue(fake.pageCalls.isEmpty())
        }

    /** A retry after the second command stalls can reuse the same window and its completed anchor move. */
    @Test
    fun forwardPageRetryKeepsTheCompletedAnchor() =
        runTest {
            val ids = List(CONVERSATION_WINDOW_MAX_ROWS.toInt()) { "m$it" }
            val fake =
                FakeConversationWindow(
                    snapshot(sequence = 1uL, messageIds = ids).copy(
                        hasMoreAfter = true,
                        anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.RETAINED, 0u),
                    ),
                )
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            val original = checkNotNull(handle.latestInstalledWindow())
            fake.beforeCommandReply = {
                fake.failNextCommandWith = MarmotKitException.ConversationWindowNotReady()
                fake.beforeCommandReply = {}
            }

            val failed = handle.paginateForwards(50u) as TimelinePageOutcome.Unchanged
            assertEquals(ConversationWindowUnchangedReason.NOT_READY, failed.reason)
            assertTrue(original.sameWindowPosition(handle.latestInstalledWindow()))

            val paged = handle.paginateForwards(50u) as TimelinePageOutcome.Advanced
            val messages = paged.page.messages
            assertEquals("new-49", messages.last().messageIdHex)
            assertEquals(listOf(1uL to ids.last()), fake.anchorCalls)
            assertEquals(
                List(2) { 2uL to ConversationPageDirectionFfi.NEWER },
                fake.pageCalls,
            )
        }

    /** The page-shaped call keeps returning the installed page for every unchanged outcome. */
    @Test
    fun legacyPaginateBackwardsStillFallsBackToCurrentPage() =
        runTest {
            val fake = FakeConversationWindow(snapshot(sequence = 1uL, messageIds = listOf("m1")))
            val handle = FfiConversationWindowHandle(fake, release = fake::release)
            handle.snapshot()
            val paged = handle.paginateBackwards(50u).pageOrCurrent()
            fake.failNextCommandWith = MarmotKitException.ConversationWindowTimedOut()
            assertSame(paged, handle.paginateBackwards(50u).pageOrCurrent())
        }
}

/** Scripted native window: the test controls replacements and command outcomes. */
private class FakeConversationWindow(
    private var current: ConversationWindowSnapshotFfi,
) : ConversationWindowSubscriptionInterface {
    private val updates = Channel<ConversationWindowSnapshotFfi>(Channel.UNLIMITED)
    val pageCalls = mutableListOf<Pair<ULong, ConversationPageDirectionFfi>>()
    val anchorCalls = mutableListOf<Pair<ULong, String>>()
    var failNextCommandWith: Throwable? = null
    var beforeCommandReply: suspend (ConversationWindowSnapshotFfi) -> Unit = {}
    var failNextReceiveWith: Throwable? = null
    var failNextSnapshotWith: Throwable? = null
    var failCancelWith: Throwable? = null
    var receiveFailures = 0
    var cancelled = false
    var released = false

    override fun snapshot(): ConversationWindowSnapshotFfi {
        failNextSnapshotWith?.let { failure ->
            failNextSnapshotWith = null
            throw failure
        }
        return current
    }

    override suspend fun next(): ConversationWindowSnapshotFfi? {
        failNextReceiveWith?.let { failure ->
            failNextReceiveWith = null
            receiveFailures += 1
            throw failure
        }
        return updates.receiveCatching().getOrNull()
    }

    override suspend fun page(
        revision: ConversationWindowRevisionFfi,
        direction: ConversationPageDirectionFfi,
        count: UInt,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi {
        pageCalls += revision.sequence to direction
        throwScriptedFailure()
        val existing = current.messages.map { it.timeline.messageIdHex }
        val ids =
            if (direction == ConversationPageDirectionFfi.NEWER && current.hasMoreAfter) {
                val shift = minOf(count, current.anchor.index ?: 0u).toInt()
                existing.drop(shift) + List(shift) { "new-$it" }
            } else {
                existing + "${existing.first()}-older"
            }
        current = snapshot(sequence = revision.sequence + 1uL, messageIds = ids)
        beforeCommandReply(current)
        return current
    }

    override suspend fun setVisibleAnchor(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi {
        anchorCalls += revision.sequence to messageIdHex
        throwScriptedFailure()
        val existing = current.messages.map { it.timeline.messageIdHex }
        val anchor = existing.indexOf(messageIdHex)
        current =
            if (anchor >= 0 && current.hasMoreAfter) {
                current.copy(
                    revision = revision.copy(sequence = revision.sequence + 1uL),
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.RETAINED, anchor.toUInt()),
                )
            } else {
                snapshot(sequence = revision.sequence + 1uL, messageIds = existing)
            }
        beforeCommandReply(current)
        return current
    }

    override suspend fun jumpToMessage(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = setVisibleAnchor(revision, messageIdHex, timeoutMs)

    override suspend fun returnToLatest(
        revision: ConversationWindowRevisionFfi,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi = setVisibleAnchor(revision, "", timeoutMs)

    override suspend fun cancel() {
        cancelled = true
        failCancelWith?.let { failure ->
            failCancelWith = null
            throw failure
        }
    }

    fun release() {
        released = true
        updates.close()
    }

    fun emit(snapshot: ConversationWindowSnapshotFfi) {
        check(updates.trySend(snapshot).isSuccess)
    }

    private fun throwScriptedFailure() {
        val failure = failNextCommandWith ?: return
        failNextCommandWith = null
        throw failure
    }
}

/** The frame of an empty window whose prepared header has [title]. */
internal fun windowFrameTitled(title: PresentationTextFfi): ConversationWindowFrame {
    val frame = snapshot(sequence = 1uL, messageIds = emptyList()).toFrame()
    return frame.copy(header = frame.header.copy(selected = frame.header.selected.copy(title = title)))
}

private fun snapshot(
    sequence: ULong,
    messageIds: List<String>,
    generation: String = "gen",
) = ConversationWindowSnapshotFfi(
    revision = ConversationWindowRevisionFfi(generation, sequence),
    header =
        ConversationHeaderFfi(
            selected =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal("Chat"),
                    avatar = SelectedAvatarFfi.Placeholder("group", PresentationSourceFfi.GROUP_FALLBACK),
                    titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                    avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
            memberCount = 2uL,
            archived = false,
            epoch = 1uL,
            lifecycle = GroupLifecycleStateFfi.STABLE,
            disbanding = false,
            unrecoverable = false,
            avatarAsset = null,
            capabilities =
                ConversationCapabilitiesFfi(
                    participation = ConversationParticipationFfi.ACTIVE,
                    isSelfAdmin = false,
                    isLastAdmin = false,
                    canSend = true,
                    canInvite = false,
                    canEditGroup = false,
                    canLeave = true,
                    requiresSelfDemoteBeforeLeave = false,
                    canCancelLeave = false,
                    canEnableDisbanding = false,
                    canDisband = false,
                ),
        ),
    messages = messageIds.map(::conversationMessage),
    identities = emptyList(),
    readState =
        ConversationOpenReadStateFfi(
            initialized = true,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            manuallyMarkedUnread = false,
            unreadCount = 0uL,
            unreadMentionCount = 0uL,
            firstUnreadMessageIdHex = null,
        ),
    draft = SelectedMessageDraftFfi(nativeStub(MessageDraftRevisionFfi::class.java), null),
    pendingConfirmation = false,
    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 0u),
    hasMoreBefore = true,
    hasMoreAfter = false,
)

private fun conversationMessage(messageIdHex: String) =
    ConversationMessageFfi(
        timeline = timelineRecord(messageId = messageIdHex, timelineAt = 1uL, plaintext = messageIdHex),
        references =
            ConversationMessageReferencesFfi(
                messageIdHex = messageIdHex,
                sender = "sender",
                replyAuthor = null,
                mentions = emptyList(),
                mentionsTruncated = false,
                mentionsViewer = false,
                replyMentions = emptyList(),
                replyMentionsTruncated = false,
                system = null,
                reactions = singleReaction(),
            ),
    )

/** One thumbs-up from another member, the reference every scripted message carries. */
private fun singleReaction(): ConversationReactionsFfi {
    val thumbsUp = ConversationReactionFfi("👍", 1uL, listOf("a"), false, null)
    return ConversationReactionsFfi(1uL, 1uL, listOf(thumbsUp), 0uL)
}

/** Allocates a native handle stub without its constructor, so records embedding one can be built in JVM tests. */
private fun <T> nativeStub(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = field.get(null)
    @Suppress("UNCHECKED_CAST")
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
}
