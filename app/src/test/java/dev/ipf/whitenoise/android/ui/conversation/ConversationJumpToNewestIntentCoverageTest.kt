package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The jump-to-newest control appears only when the reader leaves the newest edge, never because a sent or received
 * message briefly placed the list off its tail while nobody scrolled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationJumpToNewestIntentCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private class Probe {
        lateinit var listState: LazyListState
        lateinit var coordinator: ConversationScrollCoordinator
        lateinit var scope: CoroutineScope
        val rows = mutableStateListOf<String>()
        var nearBottom = true
        var geometryLeftTail = false
        var controlShown = false
    }

    /** A reversed, keyed transcript that records whether its list left the tail and whether the control showed. */
    @Composable
    private fun Transcript(probe: Probe) {
        val listState = remember { LazyListState() }
        val coordinator =
            remember { ConversationScrollCoordinator(writer = LazyListConversationScrollWriter(listState)) }
        probe.listState = listState
        probe.coordinator = coordinator
        probe.scope = rememberCoroutineScope()
        val nearBottom = rememberConversationNearBottom(listState, renderedTimelineSize = probe.rows.size)
        val visible =
            conversationJumpToNewestVisible(
                nearBottom = nearBottom,
                hasMoreAfterTimeline = false,
                scrollCoordinator = coordinator,
            )
        SideEffect {
            probe.nearBottom = nearBottom
            if (!nearBottom) probe.geometryLeftTail = true
            if (visible) probe.controlShown = true
        }
        // Reversed emission with stable keys, as the conversation renders it: newest row first.
        LazyColumn(Modifier.height(400.dp), state = listState, reverseLayout = true) {
            items(probe.rows.asReversed(), key = { it }) {
                Box(Modifier.fillMaxWidth().height(60.dp))
            }
        }
    }

    /** Shows a 20-row transcript at its newest edge and clears what the first layout recorded. */
    private fun showTranscript(): Probe {
        val probe = Probe()
        probe.rows.addAll((0 until 20).map { "m$it" })
        composeRule.setContent { Transcript(probe) }
        composeRule.waitForIdle()
        assertTrue(probe.nearBottom)
        probe.geometryLeftTail = false
        probe.controlShown = false
        return probe
    }

    /**
     * Appends one row and runs [follow] once that row has been laid out, as the screen does: its follow effect is
     * keyed on the newest row, so it starts only after the composition that inserted it.
     */
    private fun Probe.appendAndFollow(follow: suspend ConversationScrollCoordinator.() -> Unit) {
        composeRule.runOnIdle { rows += "m${rows.size}" }
        composeRule.waitForIdle()
        composeRule.runOnIdle { scope.launch { coordinator.follow() } }
        composeRule.waitForIdle()
    }

    /** The list index of the newest row. */
    private fun Probe.tailIndex(): Int = requireNotNull(conversationTimelineTailListIndex(rows.size, 0))

    /** Sending a message while at the newest edge never offers the control, though the list briefly leaves the tail. */
    @Test
    fun ownSendNeverShowsTheControl() {
        val probe = showTranscript()

        probe.appendAndFollow { revealSentAtLiveTail(resolveTailIndex = { probe.tailIndex() }) }

        assertTrue("stable-key anchoring must briefly leave the list off its tail", probe.geometryLeftTail)
        assertFalse("a send must not offer jump-to-newest", probe.controlShown)
        assertTrue(probe.nearBottom)
        assertEquals(0, probe.listState.firstVisibleItemIndex)
    }

    /** A message arriving while the reader follows the tail never offers the control. */
    @Test
    fun incomingMessageWhileFollowingNeverShowsTheControl() {
        val probe = showTranscript()

        probe.appendAndFollow {
            followTailIfAllowed(resolveTailIndex = { probe.tailIndex() }, reason = ConversationScrollReason.NewMessage)
        }

        assertTrue("stable-key anchoring must briefly leave the list off its tail", probe.geometryLeftTail)
        assertFalse("an arriving message must not offer jump-to-newest", probe.controlShown)
        assertTrue(probe.nearBottom)
    }

    /** The reader scrolling away from the newest edge shows the control. */
    @Test
    fun readerScrollAwayShowsTheControl() {
        val probe = showTranscript()

        composeRule.runOnIdle {
            probe.coordinator.onUserGestureStarted(ConversationScrollAnchor(0, 0, "m19", "m19"))
            probe.scope.launch {
                probe.listState.scrollBy(READER_SCROLL_PX)
                probe.coordinator.onUserGestureSettled(ConversationScrollAnchor(5, 0, "m14", "m14"), nearBottom = false)
            }
        }
        composeRule.waitForIdle()

        assertFalse(probe.nearBottom)
        assertTrue("the reader scrolled away, so jump-to-newest must appear", probe.controlShown)
    }

    /** Visibility follows scroll intent, and unloaded newer pages always show the control. */
    @Test
    fun visibilityFollowsIntentAndUnloadedNewerPages() =
        runTest {
            val following = ConversationScrollCoordinator(BlockingWriter())
            assertFalse(conversationJumpToNewestVisible(false, false, following))
            assertTrue(conversationJumpToNewestVisible(true, true, following))

            val reading =
                ConversationScrollCoordinator(
                    BlockingWriter(),
                    initialMode = ConversationScrollMode.ReadingHistory("m4", 0),
                )
            assertTrue(conversationJumpToNewestVisible(false, false, reading))
            assertFalse(conversationJumpToNewestVisible(true, false, reading))
            // The app placed the reader at the start of the newest message; nobody scrolled, so nothing to offer yet.
            assertFalse(conversationJumpToNewestVisible(false, false, reading, restingOnPlacedNewest = true))
            // A window still missing its newest page offers the control even then.
            assertTrue(conversationJumpToNewestVisible(false, true, reading, restingOnPlacedNewest = true))

            // A send from history is already taking the reader to the newest page and edge.
            val writer = BlockingWriter()
            val sending =
                ConversationScrollCoordinator(writer, initialMode = ConversationScrollMode.ReadingHistory("m4", 0))
            val reveal = launch { sending.revealSentAtLiveTail(resolveTailIndex = { 0 }, awaitFrame = {}) }
            writer.started.await()
            assertFalse(conversationJumpToNewestVisible(false, true, sending))
            writer.release.complete(Unit)
            reveal.join()
            assertFalse(conversationJumpToNewestVisible(true, false, sending))

            // Explicit navigation away from the tail is not a passive correction, so geometry decides.
            val navigatingWriter = BlockingWriter()
            val navigating = ConversationScrollCoordinator(navigatingWriter)
            val jump =
                launch {
                    navigating.programmaticJump("m3", ConversationScrollReason.Mention) { scrollToItem(16) }
                }
            navigatingWriter.started.await()
            assertTrue(conversationJumpToNewestVisible(false, false, navigating))
            navigatingWriter.release.complete(Unit)
            jump.join()
        }

    /** The conversation screen decides visibility through the intent-aware rule. */
    @Test
    fun conversationScreenUsesTheIntentAwareVisibility() {
        val screen =
            appModuleSource("$CONVERSATION_SOURCE/ConversationMessageList.kt")
                .functionBody("ConversationJumpControls")
                .replace(Regex("\\s+"), " ")
        assertTrue(
            screen.contains(
                "val showNewestJump = conversationJumpToNewestVisible( nearBottom = nearBottom, " +
                    "hasMoreAfterTimeline = controller.hasMoreAfterTimeline, scrollCoordinator = scrollCoordinator, " +
                    "restingOnPlacedNewest = viewportRestorationOwner.restsOnPlacedNewest(renderedTimeline), )",
            ),
        )
        assertTrue(screen.contains("visible = !selectionMode && showNewestJump"))
        val visibility =
            appModuleSource("$CONVERSATION_SOURCE/ConversationJumpToNewestButton.kt")
                .functionBody("conversationJumpToNewestVisible")
        assertTrue(visibility.contains("isFollowingTailThroughPassiveCorrection"))
    }

    /** A scroll writer that holds each scroll until the test releases it. */
    private class BlockingWriter : ConversationScrollWriter {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override var firstVisibleItemIndex = 0

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            started.complete(Unit)
            release.await()
            firstVisibleItemIndex = index
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) = scrollToItem(index, scrollOffset)
    }

    private companion object {
        const val READER_SCROLL_PX = 1200f
        const val CONVERSATION_SOURCE = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
    }
}
