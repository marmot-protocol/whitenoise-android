package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.IdentityHashMap
import java.util.TimeZone

/** Recomposition budget for a warm send through the live conversation route. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationSendRecompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var controller: ConversationController? = null
    private var publishCount = 0
    private var history = emptyList<TimelineMessageRecordFfi>()
    private var liveTimeline: ScriptedConversationTimelineSubscription? = null
    private val originalTimeZone = TimeZone.getDefault()
    private var rootComposition: Composition? = null

    /** Removes the counting tracer and releases conversation-owned jobs and timestamp formatting. */
    @After
    @OptIn(InternalComposeTracingApi::class)
    fun releaseFixture() {
        Composer.setTracer(null)
        controller?.onCleared()
        TimeZone.setDefault(originalTimeZone)
    }

    /** A warm send recomposes the body, composer and new rows once; nothing after the landing recomposes the screen. */
    @Test
    fun warmSendRecomposesTheScreenOnceAndOnlyTheNewRowAndItsNeighbour() {
        val context = mountAtLiveTail()
        send(context, expectedPublishes = 1)
        settle(60)
        composeRule.onNode(hasSetTextAction()).performTextInput("Second send")
        settle(30)
        val counts =
            countCompositions {
                send(context, expectedPublishes = 2)
                settle(40)
            }
        assertTrue("screen re-run: $counts", counts.exactly(CONVERSATION_SCREEN) <= 1)
        assertTrue("composer re-run: $counts", counts.of("composer.ComposerBar") <= 1)
        assertTrue("rows re-run: $counts", counts.of("TimelineRow") <= 2)
        assertTrue("bubbles re-run: $counts", counts.of("messages.MessageBubble") <= 2)
        assertTrue("swipe glyphs re-run: $counts", counts.of("MessageReplySwipeGlyph") <= 2)
    }

    /**
     * An incoming message changes only the transcript. The screen body reads the timeline and runs once, but the
     * composer, its pill and its attachment menu read nothing an arrival moves, so none of them may recompose; on
     * device that composer pass was most of an arrival's main-thread cost.
     */
    @Test
    fun incomingMessageRecomposesNoComposerAndOnlyTheNewRowAndItsNeighbour() {
        mountAtLiveTail()
        receive(1)
        settle(40)
        val counts =
            countCompositions {
                receive(2)
                settle(40)
            }
        assertTrue("screen re-run: $counts", counts.exactly(CONVERSATION_SCREEN) <= 1)
        assertEquals("composer re-run: $counts", 0, counts.of("composer.ComposerBar"))
        assertEquals("composer pill re-run: $counts", 0, counts.of("composer.ComposerPill"))
        assertEquals("attachment menu re-run: $counts", 0, counts.of("composer.ComposerAttachmentMenu"))
        assertTrue("rows re-run: $counts", counts.of("TimelineRow") <= 2)
        assertTrue("bubbles re-run: $counts", counts.of("messages.MessageBubble") <= 2)
    }

    /** A visible recovery card keeps its distance from the oldest message throughout a live tail arrival. */
    @Test
    fun recoveryHeaderTravelsWithTheTranscriptOnIncomingAppend() {
        val context = mountAtLiveTail(historySize = 2)
        val recovery = context.getString(R.string.group_recovery_check_failed)

        /** Read the painted position inside each row's layer, including the entrance translation. */
        fun top(label: String): Float =
            composeRule
                .onNodeWithText(label, useUnmergedTree = true)
                .fetchSemanticsNode()
                .positionInRoot.y

        val start = top("History 0")
        val gap = start - top(recovery)
        assertTrue("the recovery card is above the first message", gap > 0f)
        receive(1)
        val positions =
            List(20) { frame ->
                if (frame > 0) settle(1)
                val message = top("History 0")
                assertEquals("recovery card drifted on frame $frame", gap, message - top(recovery), 1f)
                message
            }
        val end = positions.last()
        assertTrue("the arrival must move the transcript", end < start - 1f)
        assertTrue(
            "the rows must travel through intermediate positions",
            positions.any { it < start - 1f && it > end + 1f },
        )
    }

    /**
     * Scrolling moves only the list. Leaving the live tail flips the near-bottom flag, which only the jump control and
     * the unread tracking read, so neither the screen body nor the composer runs; on device their passes were a third
     * of each scrolled frame's main-thread work.
     */
    @Test
    fun scrollingRecomposesNeitherTheScreenNorTheComposer() {
        mountAtLiveTail()
        settle(20)
        val before = transcriptScrollPosition()
        val counts =
            countCompositions {
                composeRule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(durationMillis = 500) }
                settle(40)
            }
        assertNotEquals("the swipe must move the transcript", before, transcriptScrollPosition())
        assertEquals("screen re-run: $counts", 0, counts.exactly(CONVERSATION_SCREEN))
        assertEquals("composer re-run: $counts", 0, counts.of("composer.ComposerBar"))
        assertEquals("composer pill re-run: $counts", 0, counts.of("composer.ComposerPill"))
    }

    /** The first outgoing bubble in a chat of received messages fills the outgoing colour slots. */
    @Test
    fun firstOutgoingBubbleDoesNotRecomposeTheReceivedBubbles() {
        val context = mountAtLiveTail()
        val counts =
            countCompositions {
                send(context, expectedPublishes = 1)
                settle(40)
            }
        assertTrue("rows re-run: $counts", counts.of("TimelineRow") <= 2)
        assertTrue("bubbles re-run: $counts", counts.of("messages.MessageBubble") <= 2)
    }

    /** Chat-list row updates that keep the conversation kind recompose neither the screen nor any row or bubble. */
    @Test
    fun chatListRowUpdatesWithTheSameKindRecomposeNoRowOrBubble() {
        mountAtLiveTail()
        val conversation = checkNotNull(controller)
        val groupIdHex = conversationTimelineTestGroup().groupIdHex

        /** Applies a same-kind native row whose unread count and activity advance with [revision]. */
        fun applyRow(revision: Int) =
            composeRule.runOnIdle {
                conversation.applyAuthoritativeChatListRow(
                    ConversationTimelineTestIds.ACCOUNT_REF,
                    chatRow(groupIdHex).copy(
                        unreadCount = revision.toULong(),
                        activitySortAt = revision.toULong() + 1uL,
                        updatedAt = revision.toULong() + 1uL,
                    ),
                )
            }
        applyRow(0)
        settle(10)
        val counts =
            countCompositions {
                repeat(3) { revision ->
                    applyRow(revision + 1)
                    settle(5)
                }
            }
        assertEquals("screen re-run: $counts", 0, counts.exactly(CONVERSATION_SCREEN))
        assertEquals("rows re-run: $counts", 0, counts.of("TimelineRow"))
        assertEquals("bubbles re-run: $counts", 0, counts.of("messages.MessageBubble"))
    }

    /** Edit and cancel switch the field between the message and draft without rebuilding the conversation. */
    @Test
    fun editingAndCancellingRecomposeTheComposerWithoutRecomposingTheScreen() {
        mountAtLiveTail()
        val conversation = checkNotNull(controller)
        val message = conversation.timeline.last().record
        val editor = composeRule.onNode(hasSetTextAction())
        editor.assertTextContains("First send")
        val counts =
            countCompositions {
                composeRule.runOnIdle { conversation.beginMessageEdit(message.messageIdHex) }
                settle(12)
                editor.assertTextContains(message.plaintext)
                composeRule.runOnIdle { conversation.cancelMessageEdit() }
                settle(12)
                editor.assertTextContains("First send")
            }
        assertTrue("composer did not run: $counts", counts.of("composer.ComposerBar") > 0)
        assertEquals("screen re-run: $counts", 0, counts.exactly(CONVERSATION_SCREEN))
    }

    /** Beginning a reply updates the composer without rebuilding unchanged transcript content. */
    @Test
    fun replyingUpdatesTheComposerWithoutRecomposingUnchangedRows() {
        val context = mountAtLiveTail()
        val conversation = checkNotNull(controller)
        val counts =
            countCompositions {
                composeRule.runOnIdle { conversation.replyingTo = conversation.timeline.first().record }
                settle(10)
                composeRule.onNodeWithContentDescription(context.getString(R.string.cancel_reply)).assertExists()
            }
        assertTrue("composer did not run: $counts", counts.of("composer.ComposerBar") > 0)
        assertEquals("screen re-run: $counts", 0, counts.exactly(CONVERSATION_SCREEN))
        assertEquals("rows re-run: $counts", 0, counts.of("TimelineRow"))
        assertEquals("bubbles re-run: $counts", 0, counts.of("messages.MessageBubble"))
    }

    /** The entrance modifier compares equal for the same entrance, row and claim source, so unchanged rows skip. */
    @Test
    fun tailEntranceModifierComparesEqualForTheSameRowAndClaim() {
        val entrance = ConversationTailEntrance(CoroutineScope(Dispatchers.Unconfined), rowSpacingPx = 0f)
        val claim: () -> String? = { null }
        assertEquals(
            Modifier.conversationTailEntranceMotion(entrance, "m1", claim),
            Modifier.conversationTailEntranceMotion(entrance, "m1", claim),
        )
        assertEquals(
            Modifier.conversationTailEntranceMotion(entrance, "m1"),
            Modifier.conversationTailEntranceMotion(entrance, "m1"),
        )
        assertNotEquals(
            Modifier.conversationTailEntranceMotion(entrance, "m1", claim),
            Modifier.conversationTailEntranceMotion(entrance, "m2", claim),
        )
    }

    /** Mounts the live route with motion on, waits for it to follow the tail and settles it frame by frame. */
    private fun mountAtLiveTail(historySize: Int = 60): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val conversation = createConversation(historySize)
        val evidence = TailEvidence()
        mount(conversation, evidence)
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { evidence.viewport?.mode is ConversationScrollMode.FollowingTail }
        composeRule.mainClock.autoAdvance = false
        settle(20)
        return context
    }

    /** The transcript's scroll position as its semantics report it. */
    private fun transcriptScrollPosition(): Float {
        val node = composeRule.onNode(hasScrollToIndexAction()).fetchSemanticsNode()
        return node.config[SemanticsProperties.VerticalScrollAxisRange].value()
    }

    /** Presses the production Send button and waits for the scripted publisher to accept it. */
    private fun send(
        context: Context,
        expectedPublishes: Int,
    ) {
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        awaitConversationCondition { publishCount == expectedPublishes }
    }

    /** Publishes a live window of the history plus [count] received messages and waits until they all landed. */
    private fun receive(count: Int) {
        val conversation = checkNotNull(controller)
        val incoming =
            List(count) { index ->
                val order = history.size + index + 1
                timelineRecord(order.toString(16).padStart(64, '0'), order.toULong(), "Incoming $order")
            }
        checkNotNull(liveTimeline).emitWindow(timelinePage(*(history + incoming).toTypedArray()))
        awaitConversationCondition {
            composeRule.mainClock.advanceTimeByFrame()
            conversation.timeline.size == history.size + count
        }
    }

    /** Advances whole frames and drives each one through the production draw, so draw-time writes happen too. */
    private fun settle(frames: Int) {
        repeat(frames) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            composeRule.drawFrame()
        }
    }

    /** Counts composable bodies run during [block], keyed by the compiler's function name. */
    @OptIn(InternalComposeTracingApi::class, ExperimentalComposeRuntimeApi::class)
    private fun countCompositions(block: () -> Unit): CompositionCounts {
        val counts = CompositionCounts()
        val causes = ScreenRecompositionCauses()
        val observer = checkNotNull(rootComposition).setObserver(causes)
        val writes = Snapshot.registerGlobalWriteObserver(causes::onWrite)
        Composer.setTracer(
            object : CompositionTracer {
                /** Records every body the composer runs while this tracer is installed. */
                override fun isTraceInProgress() = true

                /** Counts one composable body by its compiler-provided name. */
                override fun traceEventStart(
                    key: Int,
                    dirty1: Int,
                    dirty2: Int,
                    info: String,
                ) {
                    val name = info.substringBefore(" (")
                    counts.add(name)
                    causes.onBody(name)
                }

                /** Body ends need no bookkeeping for a count. */
                override fun traceEventEnd() = Unit
            },
        )
        try {
            block()
        } finally {
            Composer.setTracer(null)
            observer?.dispose()
            writes.dispose()
        }
        counts.screenCauses = if (observer == null) "composition not observable" else causes.summary()
        println("screen recomposition causes: ${counts.screenCauses}")
        return counts
    }

    /** Builds a live-tail conversation whose publisher accepts every send as pending. */
    private fun createConversation(historySize: Int): ConversationController {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val records =
            List(historySize) { index ->
                timelineRecord((index + 1).toString(16).padStart(64, '0'), (index + 1).toULong(), "History $index")
            }
        val timeline = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        history = records
        liveTimeline = timeline
        val subscriptions = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        val appState = conversationTimelineTestAppState(subscriptions.subscriptions)
        appState.draftStore.set(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
            TextFieldValue("First send"),
        )
        val conversation =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                groupRecoveryStatusReader = { _, _ -> error("Recovery unavailable") },
                startOnConstruction = true,
                markdownParser = { text -> plainParagraph(text) },
                clockMillis = { 1_672_531_260_000L },
                textPublisher = { _, _, _, _ ->
                    publishCount++
                    SendSummaryFfi(
                        published = 0u,
                        messageIds = listOf("c$publishCount".repeat(32)),
                        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                    )
                },
            )
        controller = conversation
        awaitConversationCondition {
            conversation.timeline.size == records.size &&
                conversation.membersVerified &&
                conversation.groupRecoveryReadFailed
        }
        return conversation
    }

    /** Mounts the production conversation route at its live tail. */
    private fun mount(
        conversation: ConversationController,
        evidence: TailEvidence,
    ) {
        val group = conversationTimelineTestGroup()
        val latest = conversation.timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        composeRule.setContent {
            rootComposition = currentComposer.composition
            CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = conversation.appState,
                        chat =
                            ChatListItem(
                                group = group,
                                latest = null,
                                otherMemberAccount = null,
                                memberCount = 1,
                                memberSnapshot = conversationTimelineMemberSnapshot(),
                                projection = projection,
                            ),
                        controller = conversation,
                        onBack = {},
                    )
                }
            }
        }
    }
}

/** The compiler's name for the conversation screen body itself. */
private const val CONVERSATION_SCREEN = "dev.ipf.whitenoise.android.ui.conversation.ConversationScreen"

/** Parses text into one plain paragraph with soft breaks, like the engine's renderer for unformatted sends. */
private fun plainParagraph(text: String): MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        truncated = false,
        blocks =
            listOf(
                MarkdownBlockFfi.Paragraph(
                    text.split('\n').flatMapIndexed { index, line ->
                        buildList {
                            if (index > 0) add(MarkdownInlineFfi.SoftBreak)
                            add(MarkdownInlineFfi.Text(line))
                        }
                    },
                ),
            ),
        blankLinesBefore = ByteArray(0),
    )

/** Composable body counts by fully qualified function name. */
private class CompositionCounts {
    private val counts = linkedMapOf<String, Int>()

    /** Counts one body run for [name]. */
    fun add(name: String) {
        counts[name] = (counts[name] ?: 0) + 1
    }

    /** Total runs of functions whose qualified name ends with [suffix]. */
    fun of(suffix: String): Int = counts.entries.filter { it.key.endsWith(suffix) }.sumOf { it.value }

    /** Runs of the one function named [qualifiedName], excluding the local functions and lambdas nested in it. */
    fun exactly(qualifiedName: String): Int = counts[qualifiedName] ?: 0

    /** The state writes that invalidated the screen body, for assertion messages. */
    var screenCauses: String = ""

    /** Lists the conversation functions that ran, most frequent first, then what re-ran the screen. */
    override fun toString(): String =
        counts.entries
            .filter { it.key.startsWith("dev.ipf.whitenoise.android.ui.conversation") }
            .sortedByDescending { it.value }
            .take(12)
            .joinToString { "${it.key.substringAfterLast('.')}=${it.value}" } + "; screen causes: $screenCauses"
}

/** Attributes each recomposition of the screen body to the state that invalidated it and the app code that wrote it. */
@OptIn(ExperimentalComposeRuntimeApi::class)
private class ScreenRecompositionCauses : CompositionObserver {
    private val writers = IdentityHashMap<Any, String>()
    private val invalidations = IdentityHashMap<RecomposeScope, MutableList<String>>()
    private var enteredScope: RecomposeScope? = null
    private val causes = linkedMapOf<String, Int>()

    /** Remembers the app frame that last wrote [value] on the global snapshot. */
    fun onWrite(value: Any) {
        writers[value] = appFrame()
    }

    /** The first production frame on the current stack, skipping this test file's own hooks. */
    private fun appFrame(): String {
        val frame =
            Throwable().stackTrace.firstOrNull {
                it.className.startsWith("dev.ipf.whitenoise") && it.fileName != TEST_FILE
            }
        return frame?.let { "${it.fileName}:${it.lineNumber}" } ?: "framework"
    }

    override fun onScopeInvalidated(
        scope: RecomposeScope,
        value: Any?,
    ) {
        val description =
            if (value == null) {
                "direct"
            } else {
                val state = value.toString().take(STATE_DESCRIPTION_LENGTH)
                "$state by ${writers[value] ?: "unknown"}"
            }
        invalidations.getOrPut(scope) { mutableListOf() }.add(description)
    }

    override fun onScopeEnter(scope: RecomposeScope) {
        enteredScope = scope
    }

    /** Called for every body the composer runs; the first one after a scope enters names that scope. */
    fun onBody(name: String) {
        val scope = enteredScope ?: return
        enteredScope = null
        val reasons = invalidations.remove(scope)
        if (name == CONVERSATION_SCREEN) reasons?.forEach { causes.merge(it, 1, Int::plus) }
    }

    override fun onBeginComposition(composition: ObservableComposition) = Unit

    override fun onReadInScope(
        scope: RecomposeScope,
        value: Any,
    ) = Unit

    override fun onScopeExit(scope: RecomposeScope) = Unit

    override fun onEndComposition(composition: ObservableComposition) = Unit

    override fun onScopeDisposed(scope: RecomposeScope) = Unit

    fun summary(): String = causes.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }
}

private const val STATE_DESCRIPTION_LENGTH = 120
private const val TEST_FILE = "ConversationSendRecompositionTest.kt"

/** Observes the measured viewport so the test starts from the live tail. */
private class TailEvidence : ConversationScrollEvidenceSink {
    var viewport: ConversationViewportEvidence? = null

    /** Retains the latest measured viewport. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport = snapshot
    }

    /** List writes are not part of this budget. */
    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit
}
