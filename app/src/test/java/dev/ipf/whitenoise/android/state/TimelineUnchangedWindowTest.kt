package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MDK sends a whole window for a read mark, a draft or a reaction reference. Such a window changes no row, so it
 * publishes nothing, unless something other than its rows still has to reach the transcript.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TimelineUnchangedWindowTest {
    private val first = hydratedRecord(hexId(1), 10uL, "first")
    private val second = hydratedRecord(hexId(2), 20uL, "second")
    private val rows = listOf(first, second)

    /** Forwarding checks its off-window sources again after any window, so one that publishes nothing still counts. */
    @Test
    fun aSkippedWindowStillReachesThePendingForwardCheck() =
        runBlocking {
            withSeededController(rows) { controller ->
                val version = controller.timelineVersioned.version

                assertFalse(controller.publishesFor(rows))

                assertTrue(controller.timelineVersioned.version > version)
            }
        }

    /** "Delete for me" publishes at once, and the unchanged window behind it keeps the row out. */
    @Test
    fun deleteForMeBetweenWindowsStaysApplied() =
        runBlocking {
            withSeededController(rows) { controller ->
                val appState = controller.appState
                val groupId = controller.group.groupIdHex
                assertTrue(appState.hideMessageForMe(ConversationTimelineTestIds.ACCOUNT_REF, groupId, hexId(2)))

                assertTrue(controller.publishesFor(rows))

                assertEquals(listOf("first"), controller.shownBodies())
            }
        }

    /** A row whose deadline passed since the last publication leaves with the next window, changed or not. */
    @Test
    fun aPassedDeadlineStillPublishes() =
        runBlocking {
            var now = 1_000_000L
            // A sent message, so its deadline is not deferred until read.
            val expiring = second.copy(direction = "sent", retentionSeconds = 60uL, retentionExpiresAt = 2_000uL)
            withSeededController(listOf(first, expiring), clockMillis = { now }) { controller ->
                assertEquals(listOf("first", "second"), controller.shownBodies())
                now = 3_000_000L

                assertTrue(controller.publishesFor(listOf(first, expiring)))

                assertEquals(listOf("first"), controller.shownBodies())
            }
        }

    /** A local send that has not settled is not in MDK's window, so the transcript is still rebuilt with it. */
    @Test
    fun anUnsettledLocalSendStillPublishes() =
        runBlocking {
            withSeededController(rows) { controller ->
                val newest = controller.timeline.last()
                val pending =
                    newest.copy(
                        id = "msg:pending",
                        record = newest.record.copy(messageIdHex = "pending", plaintext = "sending"),
                        status = MessageStatus.Pending,
                        projected = null,
                        authoritativeOrder = null,
                    )
                controller.optimisticMessages[pending.id] = pending

                assertTrue(controller.publishesFor(rows))

                assertTrue("sending" in controller.shownBodies())
            }
        }

    /** A row that kept its text but got a new vote or a parsed body is a changed row and is published. */
    @Test
    fun aChangedPollOrHydratedBodyStillPublishes() =
        runBlocking {
            withSeededController(listOf(first.copy(poll = poll(votes = 1uL)), second)) { controller ->
                val voted = first.copy(poll = poll(votes = 2uL))
                assertTrue(controller.publishesFor(listOf(voted, second)))
                assertEquals(listOf(voted.poll, second.poll), controller.timeline.map { it.projected?.poll })

                val text = MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("second")))
                val tokens = StateRecords.markdown(blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(text))))
                val parsed = second.copy(contentTokens = tokens)
                assertTrue(controller.publishesFor(listOf(voted, parsed)))
                val newest = controller.timeline.last()
                assertEquals(tokens, newest.projected?.contentTokens)
            }
        }

    /** Applies [window] and returns whether it published, which always installs new scan flags. */
    private suspend fun ConversationController.publishesFor(window: List<TimelineMessageRecordFfi>): Boolean {
        val flags = publishedTimelineScanFlags
        applyTimelinePage(TimelinePageFfi(window, false, false), replaceWindow = false, updatePagination = true)
        return publishedTimelineScanFlags !== flags
    }

    private fun ConversationController.shownBodies(): List<String> = timeline.map { it.record.plaintext }

    private fun poll(votes: ULong) =
        PollProjectionFfi(
            question = "Lunch?",
            options = listOf(PollOptionResultFfi("a", "Tacos", votes)),
            pollType = PollTypeFfi.SINGLE_CHOICE,
            participants = votes,
            localSelection = emptyList(),
            creator = "sender-1",
            endsAt = null,
            open = true,
        )
}
