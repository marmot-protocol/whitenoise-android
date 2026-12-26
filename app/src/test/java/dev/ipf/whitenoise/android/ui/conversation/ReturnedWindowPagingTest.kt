package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.BoundedConversationWindow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ConversationPageLoad
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.FfiConversationWindowHandle
import dev.ipf.whitenoise.android.state.MAX_RETAINED_TIMELINE_ROWS
import dev.ipf.whitenoise.android.state.MESSAGE_EDIT_EVENT_KIND
import dev.ipf.whitenoise.android.state.ScriptedConversationGroupStateSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.loadOlderPageInternal
import dev.ipf.whitenoise.android.state.returnToLatestWindow
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/**
 * Older history after a return to the newest messages. MDK shrinks its window to the opening size then, while the
 * app keeps the rows it has shown, so the window no longer says what lies before them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ReturnedWindowPagingTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val preparation = HoldablePreparation()

    /** A chat whose visible rows nearly fit on screen loads its history once and then leaves MDK alone. */
    @Test
    fun aChatThatNearlyFitsOnScreenStopsPagingOnceItIsLoaded() =
        withWindow(rowCount = 70, hiddenEvery = 2) { window, controller ->
            composeRule.setContent { PagedTranscript(controller) }
            awaitCondition { !controller.hasMoreBefore }
            settle()
            val commands = window.commands.toList()
            assertEquals("LATEST", commands.last())
            settle()
            assertEquals("still paging: $commands", commands.size, window.commands.size)
            assertFalse(controller.hasMoreBefore)
        }

    /** A reader back at the top of the rows kept on screen gets the ones before them. */
    @Test
    fun olderPagesGoOnFromTheOldestRowShown() =
        withWindow(rowCount = 500) { window, controller ->
            repeat(7) { controller.assertOlderPageAdvances(window) }
            val shown = controller.timeline.size
            assertTrue(onMain { controller.returnToLatestWindow() })
            assertEquals("the rows shown stay", shown, controller.timeline.size)
            controller.assertOlderPageAdvances(window)
        }

    /** The oldest row shown can expire while the window is at the newest messages. The page still comes. */
    @Test
    fun anOlderPageSkipsARowThatMdkDroppedMeanwhile() =
        withWindow(rowCount = 200) { window, controller ->
            repeat(2) { controller.assertOlderPageAdvances(window) }
            assertTrue(onMain { controller.returnToLatestWindow() })
            val dropped = window.rows.removeAt(window.rows.size - controller.timeline.size)
            controller.assertOlderPageAdvances(window)
            assertEquals(
                "the screen drops a selected row only when it is told",
                setOf(dropped.messageIdHex),
                controller.pendingTimelineRemovedMessageIds,
            )
        }

    /**
     * Skipping pruned oldest rows past 200 retained rows keeps all remaining retained rows even when
     * `hasLoadedOlderPages` is false (e.g. after forward paging from unread), and names each pruned row to the screen.
     */
    @Test
    fun missingOldestRowsDoNotTrimPastLiveCap() =
        withWindow(rowCount = 300) { window, controller ->
            repeat(4) { controller.assertOlderPageAdvances(window) }
            assertEquals(250, controller.timelineRecords.size)
            assertTrue(onMain { controller.returnToLatestWindow() })
            // Model a timeline that retained >200 rows without older-page protection (e.g. from FIRST_UNREAD).
            onMain {
                controller.hasLoadedOlderPages = false
                controller.protectedTimelineMessageIds.clear()
            }
            val oldestIndex = window.rows.size - controller.timelineRecords.size
            val dropped = List(3) { window.rows.removeAt(oldestIndex).messageIdHex }
            controller.assertOlderPageAdvances(window)
            assertTrue(
                "retained rows beyond the 200-row live cap must not be trimmed",
                controller.timelineRecords.size > 250,
            )
            assertEquals(dropped.toSet(), controller.pendingTimelineRemovedMessageIds)
        }

    /**
     * Messages go on arriving while a page looks for the oldest row MDK still has, here until that times out. Each
     * one is shown, and a row found gone leaves the timeline only together with its notice to the screen.
     */
    @Test
    fun messagesThatArriveDuringTheSearchForTheOldestRowAreShown() =
        withWindow(rowCount = 200) { window, controller ->
            repeat(2) { controller.assertOlderPageAdvances(window) }
            assertTrue(onMain { controller.returnToLatestWindow() })
            val dropped = window.rows.removeAt(window.rows.size - controller.timeline.size).messageIdHex
            val timeout = CompletableDeferred<Unit>().also { window.jumpTimeout = it }
            val page = CoroutineScope(Dispatchers.Main.immediate).async { controller.loadOlderPageInternal() }
            awaitCondition { window.commands.takeLast(2) == listOf("JUMP", "JUMP") }

            window.receive(message(201))
            awaitCondition { controller.newestShown() == message(201).messageIdHex }
            assertTrue(
                "the gone row left without a notice",
                controller.oldestShown() == dropped || dropped in controller.pendingTimelineRemovedMessageIds,
            )

            preparation.holding = true
            window.receive(message(202))
            awaitCondition { preparation.held.isNotEmpty() }
            timeout.complete(Unit)
            awaitCondition { page.isCompleted }
            assertEquals(ConversationPageLoad.TIMED_OUT, runBlocking { page.await() })
            preparation.release()
            settle()
            assertEquals("the newest message is missing", message(202).messageIdHex, controller.newestShown())
            assertFalse("the gone row came back", controller.timeline.any { it.record.messageIdHex == dropped })
            assertEquals(setOf(dropped), controller.pendingTimelineRemovedMessageIds)
        }

    /**
     * An older window already in preparation must not resurrect a row that Load older confirmed missing or retire its
     * removal notice when both the paused publication and the fresher tail that omitted the row later commit.
     */
    @Test
    fun anOlderWindowInPreparationDoesNotRestoreRemovedRows() =
        withWindow(rowCount = 200) { window, controller ->
            preparation.holding = true
            window.receive(message(201))
            awaitCondition { preparation.held.size == 1 }

            window.receive(message(202))
            window.receive(message(203))
            awaitCondition {
                controller.timelineSubscription
                    ?.latestInstalledPage
                    ?.messages
                    ?.lastOrNull()
                    ?.messageIdHex == message(203).messageIdHex
            }

            val dropped = List(2) { window.rows.removeAt(150).messageIdHex }.toSet()
            val timeout = CompletableDeferred<Unit>().also { window.jumpTimeout = it }
            val page = CoroutineScope(Dispatchers.Main.immediate).async { controller.loadOlderPageInternal() }
            awaitCondition { window.commands.takeLast(3) == listOf("JUMP", "JUMP", "JUMP") }
            timeout.complete(Unit)
            awaitCondition { page.isCompleted }
            assertEquals(ConversationPageLoad.TIMED_OUT, runBlocking { page.await() })

            // Release the older paused window first, then wait for and release the fresher tail publication.
            preparation.held.poll()!!.run()
            awaitCondition { preparation.held.isNotEmpty() }
            preparation.release()
            settle()

            assertEquals("the fresh tail did not appear", message(203).messageIdHex, controller.newestShown())
            assertTrue(
                "removed rows must stay absent after both publications commit",
                controller.timeline.none { it.record.messageIdHex in dropped },
            )
            assertEquals("removal notice must survive", dropped, controller.pendingTimelineRemovedMessageIds)
            assertEquals(message(153).messageIdHex, controller.oldestShown())

            window.jumpTimeout = null
            assertEquals(ConversationPageLoad.ADVANCED, controller.pageOlderFromTheTop())
            assertTrue(controller.timeline.none { it.record.messageIdHex in dropped })
        }

    /**
     * When 25+ locally expired/hidden rows sit at the oldest retained edge, recentering must anchor on the oldest
     * retained authoritative row rather than the oldest visible row so MDK loads unretained history.
     */
    @Test
    fun olderPageAdvancesPastLocallyHiddenRowsAtTheOldestRetainedEdge() =
        withWindow(rowCount = 200, expiredIndices = 50 until 80) { _, controller ->
            repeat(2) {
                assertEquals(ConversationPageLoad.ADVANCED, controller.pageOlderFromTheTop())
            }
            assertEquals(150, controller.timelineRecords.size)
            assertEquals(120, controller.timeline.size)
            assertTrue(onMain { controller.returnToLatestWindow() })

            val load = controller.pageOlderFromTheTop()
            assertEquals(ConversationPageLoad.ADVANCED, load)
            assertFalse("automatic older prefetch must not stall", controller.automaticOlderPagingBlocked)
            assertTrue("older rows before the hidden edge must load", controller.timelineRecords.size > 150)
        }

    /** The app keeps a limited number of rows. The oldest ones it drops on a return can be loaded again. */
    @Test
    fun rowsTheAppDroppedOnAReturnCanBeLoadedAgain() =
        withWindow(rowCount = MAX_RETAINED_TIMELINE_ROWS + 20) { window, controller ->
            while (controller.hasMoreBefore) {
                assertEquals(ConversationPageLoad.ADVANCED, controller.pageOlderFromTheTop())
            }
            assertTrue(onMain { controller.returnToLatestWindow() })
            assertEquals(MAX_RETAINED_TIMELINE_ROWS, controller.timeline.size)
            assertEquals(window.rows[20].messageIdHex, controller.oldestShown())
            assertEquals(ConversationPageLoad.ADVANCED, controller.pageOlderFromTheTop())
            assertEquals(window.rows.first().messageIdHex, controller.oldestShown())
        }

    /** One older page brings new rows, and the timeline shows the newest part of the chat without a gap. */
    private fun ConversationController.assertOlderPageAdvances(window: BoundedConversationWindow) {
        val load = pageOlderFromTheTop()
        assertEquals("${window.commands}", ConversationPageLoad.ADVANCED, load)
        val newest = window.rows.takeLast(timeline.size)
        assertEquals(newest.map { it.messageIdHex }, timeline.map { it.record.messageIdHex })
    }

    /** Id of the oldest message on the timeline. */
    private fun ConversationController.oldestShown(): String = timeline.first().record.messageIdHex

    /** Id of the newest message on the timeline. */
    private fun ConversationController.newestShown(): String = timeline.last().record.messageIdHex

    /** The message at [position] in the chat, counted from one. */
    private fun message(position: Int) = timelineRecord(position.toString(16).padStart(64, '0'), position.toULong())

    /** Pages as the prefetch does for a reader a few rows below the oldest one. */
    private fun ConversationController.pageOlderFromTheTop(): ConversationPageLoad =
        onMain {
            loadOlderPageInternal(timeline[ROWS_BELOW_TOP].record.messageIdHex, ConversationPagingOrigin.AUTOMATIC)
        }

    /** The production paging loops over a reversed list of the controller's rows, twelve of them on screen. */
    @Composable
    private fun PagedTranscript(controller: ConversationController) {
        val listState = rememberLazyListState()
        val viewport = remember(listState) { ConversationTimelineViewport(listState) }
        val coordinator =
            remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
        val anchored = remember { ConversationSeededTailState(initialTimelineAnchored = true, initialCommitted = true) }
        val publication = controller.timeline
        val rows = publication.filter(::conversationTimelineRowVisible)
        LaunchedEffect(controller) { collectOlderPagingRequests(listState, controller, anchored, coordinator) }
        LaunchedEffect(controller) { collectNewerPagingRequests(viewport, controller, anchored, coordinator) }
        LazyColumn(
            state = listState,
            reverseLayout = true,
            modifier =
                Modifier.height(480.dp).measureConversationTimelinePadding(viewport, 0.dp, 0.dp, publication),
        ) {
            items(rows.size, key = { rows[rows.lastIndex - it].presentationId }) { index ->
                Text(rows[rows.lastIndex - index].record.plaintext.orEmpty(), Modifier.height(40.dp))
            }
        }
    }

    /** Opens a chat of [rowCount] messages. Every [hiddenEvery]th is an edit; [expiredIndices] expire locally. */
    private fun withWindow(
        rowCount: Int,
        hiddenEvery: Int = Int.MAX_VALUE,
        expiredIndices: IntRange = IntRange.EMPTY,
        check: (BoundedConversationWindow, ConversationController) -> Unit,
    ) {
        val rows =
            MutableList(rowCount) { index ->
                val base = message(index + 1)
                when {
                    index in expiredIndices -> base.copy(direction = "sent", retentionExpiresAt = 1uL)
                    index % hiddenEvery == 1 -> base.copy(kind = MESSAGE_EDIT_EVENT_KIND)
                    else -> base
                }
            }
        val window = BoundedConversationWindow(rows)
        val group = conversationTimelineTestGroup()
        val subscriptions =
            ConversationLiveSubscriptions(
                openTimeline = { _, _, _ -> FfiConversationWindowHandle(window, release = {}) },
                openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
                windowPreparationDispatcher = preparation,
            )
        try {
            awaitCondition { controller.hasMoreBefore && controller.window.readySubscription != null }
            check(window, controller)
        } finally {
            controller.onCleared()
        }
    }

    /** Runs [block] on the main thread as the screen does, which also has to run the commits it posts there. */
    private fun <T> onMain(block: suspend () -> T): T {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
        awaitCondition { result.isCompleted }
        return runBlocking { result.await() }
    }

    /** Runs the main thread until [condition] holds. */
    private fun awaitCondition(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 10_000) {
            advance()
            condition()
        }

    /** Gives window commands time to finish and the paging loops time to ask again. */
    private fun settle() {
        var frames = 0
        awaitCondition { ++frames > SETTLE_FRAMES }
    }

    /** Runs the main thread for 10 ms and delivers the state changes that made. */
    private fun advance() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        Snapshot.sendApplyNotifications()
    }

    /** Prepares windows where production does, or keeps them back while a test is [holding] them. */
    private class HoldablePreparation : CoroutineDispatcher() {
        val held = ConcurrentLinkedQueue<Runnable>()

        @Volatile var holding = false

        /** Runs [block] on the default pool, or keeps it in [held]. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (holding) held += block else Dispatchers.Default.dispatch(context, block)
        }

        /** Runs what was kept back, and everything after it at once. */
        fun release() {
            holding = false
            generateSequence(held::poll).forEach(Runnable::run)
        }
    }

    private companion object {
        const val ROWS_BELOW_TOP = 10
        const val SETTLE_FRAMES = 100
    }
}
