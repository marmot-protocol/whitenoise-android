package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.animation.LinearInterpolator
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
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
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.EMOJI_PICKER_GRID_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.composerImePaneHeightMemory
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.foundation.layout.WindowInsets as ComposeWindowInsets

/** Input motion changes the available height on each frame. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationImeMotionRecompositionTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var controller: ConversationController? = null
    private val observedImeBottoms = mutableListOf<Int>()

    /** Removes any active composition tracer and cancels conversation and app-state jobs. */
    @After
    @OptIn(InternalComposeTracingApi::class)
    fun releaseFixture() {
        Composer.setTracer(null)
        controller?.let { conversation ->
            conversation.onCleared()
            conversation.appState.mutationsScope.coroutineContext[Job]
                ?.cancel()
        }
    }

    /** Plays a keyboard show through the same window-insets animation callbacks the platform drives. */
    @Test
    fun midAnimationKeyboardFramesDoNotRecomposeComposerOrTranscriptHost() {
        val mountCounts = mutableMapOf<String, Int>()
        lateinit var composeView: View
        countCompositions(mountCounts) { composeView = mountScreen() }
        // Positive control: the tracer sees both counted sources, so a zero below is not vacuous.
        for (source in COUNTED_SOURCES) {
            assertTrue("The tracer never saw $source while mounting", mountCounts.keys.any { source in it })
        }
        composeRule.mainClock.autoAdvance = false
        dispatchStaticIme(composeView, bottomPx = 0)
        settleCompositions()

        val animation = WindowInsetsAnimation(WindowInsets.Type.ime(), LinearInterpolator(), ANIMATION_MS)
        composeRule.runOnIdle {
            composeView.dispatchWindowInsetsAnimationPrepare(animation)
            composeView.dispatchApplyWindowInsets(imeInsets(IME_FRAMES.last()))
            composeView.dispatchWindowInsetsAnimationStart(
                animation,
                WindowInsetsAnimation.Bounds(Insets.NONE, Insets.of(0, 0, 0, IME_FRAMES.last())),
            )
        }
        dispatchProgress(composeView, animation, frame = 0)
        settleCompositions()

        val traceCounts = mutableMapOf<String, Int>()
        val runs =
            countCompositions(traceCounts) {
                for (frame in 1 until IME_FRAMES.lastIndex) dispatchProgress(composeView, animation, frame)
                // One more frame without a new inset catches work the last counted inset scheduled for later.
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.waitForIdle()
            }

        dispatchProgress(composeView, animation, frame = IME_FRAMES.lastIndex)
        composeRule.runOnIdle { composeView.dispatchWindowInsetsAnimationEnd(animation) }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()

        // Positive control: every counted frame really moved the inset that the screen lays out against.
        val countedInsets = IME_FRAMES.subList(1, IME_FRAMES.lastIndex)
        assertTrue("Layout missed inset frames: $observedImeBottoms", observedImeBottoms.containsAll(countedInsets))
        assertEquals("Keyboard animation frames recomposed the composer or transcript host: $traceCounts", 0, runs)
    }

    /** Opening and closing the keyboard should only invalidate the scopes that consume its visibility. */
    @Test
    fun keyboardVisibilityChangesDoNotRecomposeTheScreenBody() {
        val mountCounts = mutableMapOf<String, Int>()
        lateinit var view: View
        countCompositions(mountCounts) { view = mountScreen() }
        val screen = "dev.ipf.whitenoise.android.ui.conversation.ConversationScreen"
        assertTrue("Missing screen trace on mount", mountCounts.keys.any { it.substringBefore(" (") == screen })
        composeRule.mainClock.autoAdvance = false
        dispatchStaticIme(view, bottomPx = 0)
        settleCompositions()

        val traceCounts = mutableMapOf<String, Int>()
        countCompositions(traceCounts) {
            for (bottom in listOf(IME_FRAMES.last(), 0)) {
                observedImeBottoms.clear()
                dispatchStaticIme(view, bottom)
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.waitForIdle()
                assertEquals("Expected a layout at $bottom", bottom, observedImeBottoms.lastOrNull())
            }
        }
        assertTrue(
            "Keyboard visibility recomposed the screen body: $traceCounts",
            traceCounts.keys.none { it.substringBefore(" (") == screen },
        )
    }

    /** Saving a changed target as the emoji pane fallback must not add another composer pass. */
    @Test
    fun newKeyboardHeightIsRememberedInOneComposerPass() {
        val view = mountScreen()
        composeRule.mainClock.autoAdvance = false
        dispatchStaticIme(view, bottomPx = 210)
        settleCompositions()
        assertTrue("Missing initial keyboard height", 210.dp in composerImePaneHeightMemory.values)

        val traceCounts = mutableMapOf<String, Int>()
        countCompositions(traceCounts) {
            dispatchStaticIme(view, bottomPx = 300)
            repeat(QUIET_FRAMES) {
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.waitForIdle()
            }
        }
        assertTrue("Missing updated keyboard height", 300.dp in composerImePaneHeightMemory.values)
        val composer = "dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar"
        val runs = traceCounts.filterKeys { it.substringBefore(" (") == composer }.values.sum()
        assertEquals("Composer passes while recording the target: $traceCounts", 1, runs)
    }

    /** Exercises both glides through the real emoji control and the composer's Back handler. */
    @Test
    fun midAnimationEmojiPaneFramesDoNotRecomposeComposer() {
        val mountCounts = mutableMapOf<String, Int>()
        countCompositions(mountCounts) { mountScreen() }
        assertTrue("The tracer never saw the composer on mount", mountCounts.keys.any { COMPOSER_SOURCE in it })
        composeRule.mainClock.autoAdvance = false
        settleCompositions()
        assertQuietEmojiGlide("opening") {
            composeRule.onNodeWithTag("composer.shortcut.emoji", useUnmergedTree = true).performClick()
        }
        assertQuietEmojiGlide("closing") {
            composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        }
    }

    /** Counts mid-glide composition only after the action and checks that the real grid moved. */
    private fun assertQuietEmojiGlide(
        phase: String,
        changePaneVisibility: () -> Unit,
    ) {
        val startingPillHeight = composerPillHeight()
        changePaneVisibility()
        repeat(4) { advanceEmojiFrame() }
        val traceCounts = mutableMapOf<String, Int>()
        val heights = mutableSetOf<Float>()
        val pillHeights = mutableSetOf<Float>()
        countCompositions(traceCounts) {
            repeat(8) {
                advanceEmojiFrame()
                val grid = composeRule.onAllNodesWithTag(EMOJI_PICKER_GRID_TEST_TAG, useUnmergedTree = true)
                heights += grid
                    .fetchSemanticsNodes()
                    .singleOrNull()
                    ?.boundsInWindow
                    ?.height ?: 0f
                pillHeights += composerPillHeight()
            }
        }
        assertTrue("Emoji $phase missed intermediate layout frames: $heights", heights.size >= 4)
        val composerScopes = traceCounts.filterKeys { COMPOSER_SOURCE in it }
        assertTrue("Emoji $phase recomposed the composer: $composerScopes", composerScopes.isEmpty())
        composeRule.mainClock.advanceTimeBy(ANIMATION_MS * 2)
        settleCompositions()
        val settledPillHeight = composerPillHeight()
        assertTrue(
            "Emoji $phase stretched the empty composer beyond both endpoints: $pillHeights",
            pillHeights.all { it <= maxOf(startingPillHeight, settledPillHeight) },
        )
    }

    private fun composerPillHeight(): Float =
        composeRule
            .onNodeWithTag(COMPOSER_PILL_SURFACE_TAG)
            .fetchSemanticsNode()
            .boundsInWindow.height

    /** Renders one manually clocked emoji animation frame. */
    private fun advanceEmojiFrame() {
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Sends one animation frame at [IME_FRAMES] index [frame] and renders it. */
    private fun dispatchProgress(
        view: View,
        animation: WindowInsetsAnimation,
        frame: Int,
    ) {
        composeRule.runOnIdle {
            animation.fraction = (frame + 1f) / IME_FRAMES.size
            view.dispatchWindowInsetsAnimationProgress(imeInsets(IME_FRAMES[frame]), listOf(animation))
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Applies a resting IME inset outside any animation and renders it. */
    private fun dispatchStaticIme(
        view: View,
        bottomPx: Int,
    ) {
        composeRule.runOnIdle { view.dispatchApplyWindowInsets(imeInsets(bottomPx)) }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    private fun imeInsets(bottomPx: Int): WindowInsets =
        WindowInsets
            .Builder()
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, bottomPx))
            .setVisible(WindowInsets.Type.ime(), bottomPx > 0)
            .build()

    /** Mounts the production ConversationScreen over two scripted messages and returns its compose view. */
    private fun mountScreen(): View {
        val group = conversationTimelineTestGroup()
        val records =
            listOf(
                timelineRecord("a1".repeat(32), 1uL, "First message"),
                timelineRecord("a2".repeat(32), 2uL, "Second message"),
            )
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val conversation =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controller = conversation
        awaitConversationCondition { conversation.timeline.size == records.size }
        val latest = conversation.timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        lateinit var composeView: View
        composeRule.setContent {
            composeView = LocalView.current
            ImeBottomRecorder()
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
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag("performance.conversation_transcript_visible")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        return composeView
    }

    /** Records the live inset in layout, which follows every frame without composing. */
    @Composable
    private fun ImeBottomRecorder() {
        val ime = ComposeWindowInsets.ime
        Spacer(
            Modifier.layout { measurable, constraints ->
                observedImeBottoms += ime.getBottom(this)
                val placeable = measurable.measure(constraints)
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            },
        )
    }

    /** Advances frames until [QUIET_FRAMES] consecutive frames run no counted scope. */
    private fun settleCompositions() {
        var quiet = 0
        repeat(MAX_SETTLE_FRAMES) {
            val runs =
                countCompositions {
                    composeRule.runOnIdle { }
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                }
            quiet = if (runs == 0) quiet + 1 else 0
            if (quiet == QUIET_FRAMES) return
        }
        fail("The conversation never stopped recomposing")
    }

    /** Counts composable scopes from ComposerBar.kt or ConversationScreen.kt during [block]. */
    @OptIn(InternalComposeTracingApi::class)
    private fun countCompositions(
        traceCounts: MutableMap<String, Int>? = null,
        block: () -> Unit,
    ): Int {
        var runs = 0
        Composer.setTracer(
            object : CompositionTracer {
                /** Traces every composable scope while installed. */
                override fun isTraceInProgress() = true

                /** Records scopes originating in the counted sources. */
                override fun traceEventStart(
                    key: Int,
                    dirty1: Int,
                    dirty2: Int,
                    info: String,
                ) {
                    if (COUNTED_SOURCES.any { it in info }) {
                        runs++
                        traceCounts?.let { it[info] = it.getOrDefault(info, 0) + 1 }
                    }
                }

                /** Scope exits need no bookkeeping. */
                override fun traceEventEnd() = Unit
            },
        )
        try {
            block()
        } finally {
            Composer.setTracer(null)
        }
        return runs
    }

    private companion object {
        const val COMPOSER_SOURCE = "(ComposerBar.kt:"
        val COUNTED_SOURCES = listOf(COMPOSER_SOURCE, "(ConversationScreen.kt:")
        val IME_FRAMES = listOf(30, 75, 120, 165, 210, 250, 280, 300)
        const val ANIMATION_MS = 250L
        const val QUIET_FRAMES = 4
        const val MAX_SETTLE_FRAMES = 80
    }
}
