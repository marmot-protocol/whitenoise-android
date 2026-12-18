package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Real [LazyListState] regressions for the diagnostic write boundary. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
internal class LazyListConversationScrollWriterEvidenceTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A visible snap-to-tail reports one request for the list's origin. */
    @Test
    fun visibleSnapTailReportsOneOriginWrite() = assertTailWrites(animated = false, visible = true)

    /** An unmeasured snap-to-tail needs no measuring pass before its request. */
    @Test
    fun unmeasuredSnapTailReportsOneOriginWrite() = assertTailWrites(animated = false, visible = false)

    /** A visible animated tail command reports one request for the list's origin. */
    @Test
    fun visibleAnimatedTailReportsOneOriginWrite() = assertTailWrites(animated = true, visible = true)

    /** An unmeasured animated tail needs no measuring pass before its request. */
    @Test
    fun unmeasuredAnimatedTailReportsOneOriginWrite() = assertTailWrites(animated = true, visible = false)

    /** A short history drag retains the newest row until the return spring needs it again. */
    @Test
    fun reversingToNewestKeepsTheTailComposed() {
        val evidence = RecordingEvidence()
        val disposed = AtomicBoolean()
        lateinit var fixture: WriterFixture
        composeRule.setContent {
            val (state, cache) = rememberConversationListState(0, 0)
            val writer = remember(state, cache) { LazyListConversationScrollWriter(state, evidence, cache) }
            fixture = WriterFixture(state, writer, rememberCoroutineScope(), evidence)
            LazyColumn(
                state = state,
                reverseLayout = true,
                contentPadding = PaddingValues(bottom = 64.dp),
                modifier = Modifier.height(420.dp),
            ) {
                items(ITEM_COUNT, key = { it }) { index ->
                    if (index == 0) DisposableEffect(Unit) { onDispose { disposed.set(true) } }
                    Text("Message $index", Modifier.fillMaxWidth().height(56.dp))
                }
            }
        }
        composeRule.waitForIdle()
        fixture.runWriterCommand {
            listState.scroll {
                repeat(18) {
                    withFrameNanos { }
                    scrollBy(24f)
                }
            }
        }
        fixture.assertNotVisible(0)
        assertFalse("The drag should keep the newest row composed", disposed.get())
        fixture.runWriterCommand { writer.animateScrollToTail(0) }
        composeRule.runOnIdle {
            assertFalse(fixture.listState.canScrollBackward)
            assertFalse("The direction change discarded the newest row", disposed.get())
            assertEquals(listOf(scrollEvidence(true, 0, 0)), evidence.writes)
        }
    }

    /** A quote and return about a screen apart must show intermediate rows in both directions. */
    @Test
    fun shortTextWindowsAnimateToTheOriginalAndBackWithoutPrepositioning() {
        val evidence = RecordingEvidence()
        val seen = CopyOnWriteArrayList<Int>()
        lateinit var fixture: WriterFixture
        composeRule.setContent {
            val (state, cache) = rememberConversationListState(0, 0)
            val writer = remember(state, cache) { LazyListConversationScrollWriter(state, evidence, cache) }
            fixture = WriterFixture(state, writer, rememberCoroutineScope(), evidence)
            LaunchedEffect(state) {
                snapshotFlow { state.firstVisibleItemIndex }.collect { seen += it }
            }
            LazyColumn(state = state, reverseLayout = true, modifier = Modifier.height(360.dp)) {
                items(48, key = { it }) { index ->
                    Text("Message $index", Modifier.fillMaxWidth().height(24.dp))
                }
            }
        }
        composeRule.waitForIdle()
        fixture.assertNotVisible(27)
        val coordinator = ConversationScrollCoordinator(fixture.writer)
        fixture.runWriterCommand {
            coordinator.programmaticJump("quote", ConversationScrollReason.Reply) {
                animateScrollToItem(27, -168)
            }
        }
        composeRule.runOnIdle {
            assertEquals(
                168,
                fixture.listState.layoutInfo.visibleItemsInfo
                    .single { it.index == 27 }
                    .offset,
            )
            assertTrue("Quote replaced a full viewport in one draw: $seen", seen.any { it in 1..14 })
            seen.clear()
        }
        fixture.runWriterCommand { coordinator.jumpToNewest(0) }
        composeRule.runOnIdle {
            assertFalse(fixture.listState.canScrollBackward)
            assertTrue("Return replaced a full viewport in one draw: $seen", seen.any { it in 6..18 })
            assertEquals(listOf(scrollEvidence(true, 27, -168), scrollEvidence(true, 0, 0)), evidence.writes)
        }
    }

    /** Deep history keeps the existing single snap to newest, even with many visible rows. */
    @Test
    fun returningAcrossManyWindowsStillSnaps() {
        val evidence = RecordingEvidence()
        lateinit var fixture: WriterFixture
        composeRule.setContent {
            val state = rememberLazyListState(initialFirstVisibleItemIndex = 64)
            val writer = remember(state) { LazyListConversationScrollWriter(state, evidence) }
            fixture = WriterFixture(state, writer, rememberCoroutineScope(), evidence)
            LazyColumn(state = state, reverseLayout = true, modifier = Modifier.height(360.dp)) {
                items(100, key = { it }) { index ->
                    Text("Message $index", Modifier.fillMaxWidth().height(24.dp))
                }
            }
        }
        composeRule.waitForIdle()
        fixture.assertNotVisible(0)
        fixture.runWriterCommand { ConversationScrollCoordinator(writer).jumpToNewest(0) }
        composeRule.runOnIdle {
            assertFalse(fixture.listState.canScrollBackward)
            assertEquals(listOf(scrollEvidence(false, 0, 0)), evidence.writes)
        }
    }

    /** The first frame after a measured tail write already shows the first line without a pending entrance. */
    @Test
    fun oversizedIncomingAppendWritesTailThenMeasuredReadingStart() {
        val fixture = mountReversedList()
        fixture.runWriterCommand {
            val viewport = ConversationTimelineViewport(listState)
            val coordinator = ConversationScrollCoordinator(writer)
            val motion = requireNotNull(entrance)
            val queue = ConversationIncomingAppendLandingQueue(motion::snap)
            val appended = listOf(ConversationAppendedRow("incoming", "msg:incoming", mine = false))
            var checkedFrames = 0
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = queue.admit(appended, coordinator.intentToken),
                    probeFor = {
                        ConversationReadingStartProbe(
                            resolveTargetIndex = { 0 },
                            readLayout = { index -> viewport.readingStartLayout(index) },
                            traceSections = false,
                        )
                    },
                    resolveTailIndex = { 0 },
                    onOversized = queue::markOversized,
                    awaitFrame = {
                        if (evidence.writes.isNotEmpty()) {
                            val layout = listState.layoutInfo
                            val row = layout.visibleItemsInfo.first { it.index == 0 }
                            assertEquals("tail flashed", layout.viewportEndOffset, row.offset + row.size)
                            assertEquals("the first line moved below the reading top", 0f, motion.shiftPx, 0f)
                            checkedFrames++
                        }
                        withFrameNanos { }
                    },
                )
            assertTrue("the first measured landing must be checked", checkedFrames > 0)
            assertTrue(outcome is ConversationIncomingAppendOutcome.RevealedReadingStart)
        }
        composeRule.runOnIdle {
            val layout = fixture.listState.layoutInfo
            val row = layout.visibleItemsInfo.first { it.index == 0 }
            val overhang = row.size - layout.viewportEndOffset
            assertTrue(overhang > 0)
            assertEquals(
                listOf(scrollEvidence(false, 0, 0), scrollEvidence(false, 0, overhang)),
                fixture.evidence.writes,
            )
            assertEquals(layout.viewportEndOffset, row.offset + row.size)
        }
    }

    /** Checks the selected command's complete ordered writes after proving its initial measurement state. */
    private fun assertTailWrites(
        animated: Boolean,
        visible: Boolean,
    ) {
        val fixture = mountList()
        val index = if (visible) VISIBLE_TARGET_INDEX else UNMEASURED_TARGET_INDEX
        if (!visible) fixture.assertNotVisible(index)
        fixture.runWriterCommand {
            if (animated) writer.animateScrollToTail(index) else writer.scrollToTail(index)
        }
        // The reversed transcript reaches a row's newest edge at offset zero
        // however tall the row is, so an oversized or not-yet-measured row no
        // longer needs a measuring pass followed by a correction write.
        assertEquals(listOf(scrollEvidence(animated, index, 0)), fixture.evidence.writes)
    }

    /** Mounts an oversized-row list so visible and not-yet-measured branches are deterministic. */
    private fun mountList(): WriterFixture {
        val evidence = RecordingEvidence()
        lateinit var listState: LazyListState
        lateinit var writer: LazyListConversationScrollWriter
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            listState = rememberLazyListState()
            writer = remember(listState, evidence) { LazyListConversationScrollWriter(listState, evidence) }
            scope = rememberCoroutineScope()
            LazyColumn(
                state = listState,
                modifier = Modifier.height(VIEWPORT_HEIGHT_DP.dp),
            ) {
                items(ITEM_COUNT, key = { it }) { index ->
                    Text(
                        text = "Message $index",
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(ROW_HEIGHT_DP.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        return WriterFixture(listState, writer, scope, evidence)
    }

    /** Mounts a reversed transcript whose newest row is taller than the viewport, resting on the row above it. */
    private fun mountReversedList(): WriterFixture {
        val evidence = RecordingEvidence()
        lateinit var listState: LazyListState
        lateinit var writer: LazyListConversationScrollWriter
        lateinit var scope: CoroutineScope
        lateinit var entrance: ConversationTailEntrance
        composeRule.setContent {
            listState = rememberLazyListState(initialFirstVisibleItemIndex = 1)
            writer = remember(listState, evidence) { LazyListConversationScrollWriter(listState, evidence) }
            scope = rememberCoroutineScope()
            entrance =
                remember {
                    ConversationTailEntrance(scope, rowSpacingPx = 0f).apply {
                        enteringItemId = "msg:incoming"
                        tailReached = { listState.firstVisibleItemIndex == 0 }
                    }
                }
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.height(VIEWPORT_HEIGHT_DP.dp),
            ) {
                items(ITEM_COUNT, key = { if (it == 0) "msg:incoming" else "history:$it" }) { index ->
                    val id = if (index == 0) "msg:incoming" else "history:$index"
                    Text(
                        text = "Message $index",
                        modifier =
                            Modifier
                                .conversationTailEntranceMotion(entrance, id)
                                .fillMaxWidth()
                                .height(if (index == 0) ROW_HEIGHT_DP.dp else SHORT_ROW_HEIGHT_DP.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        return WriterFixture(listState, writer, scope, evidence, entrance)
    }

    /** Describes the exact boundary event expected from one list-state mutation. */
    private fun scrollEvidence(
        animated: Boolean,
        index: Int,
        offsetPx: Int,
    ) = ConversationScrollWriteEvidence(animated = animated, index = index, offsetPx = offsetPx)

    /** Owns one mounted list and executes a writer command on its composition coroutine. */
    private inner class WriterFixture(
        val listState: LazyListState,
        val writer: LazyListConversationScrollWriter,
        private val scope: CoroutineScope,
        val evidence: RecordingEvidence,
        val entrance: ConversationTailEntrance? = null,
    ) {
        /** Proves [index] starts outside the composed viewport before materialization. */
        fun assertNotVisible(index: Int) {
            composeRule.runOnIdle {
                assertFalse(listState.layoutInfo.visibleItemsInfo.any { it.index == index })
            }
        }

        /** Executes [operation] to completion without blocking Compose's main dispatcher. */
        fun runWriterCommand(operation: suspend WriterFixture.() -> Unit) {
            val completed = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>(null)
            composeRule.runOnIdle {
                scope.launch {
                    try {
                        operation()
                    } catch (throwable: Throwable) {
                        failure.set(throwable)
                    } finally {
                        completed.set(true)
                    }
                }
            }
            composeRule.waitUntil(timeoutMillis = COMMAND_TIMEOUT_MILLIS) { completed.get() }
            assertNull(failure.get()?.stackTraceToString(), failure.get())
            composeRule.waitForIdle()
        }
    }

    /** Records only writer commands; viewport evidence is irrelevant to this boundary test. */
    private class RecordingEvidence : ConversationScrollEvidenceSink {
        val writes = CopyOnWriteArrayList<ConversationScrollWriteEvidence>()

        /** Ignores viewport callbacks so these regressions isolate writer-boundary evidence. */
        override fun onViewport(snapshot: ConversationViewportEvidence) = Unit

        /** Records every requested list mutation in execution order. */
        override fun onWrite(write: ConversationScrollWriteEvidence) {
            writes += write
        }
    }

    private companion object {
        const val ITEM_COUNT = 20
        const val VISIBLE_TARGET_INDEX = 0
        const val UNMEASURED_TARGET_INDEX = 12
        const val VIEWPORT_HEIGHT_DP = 96
        const val ROW_HEIGHT_DP = 128
        const val SHORT_ROW_HEIGHT_DP = 24
        const val COMMAND_TIMEOUT_MILLIS = 10_000L
    }
}
