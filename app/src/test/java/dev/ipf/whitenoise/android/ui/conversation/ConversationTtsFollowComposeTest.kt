package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsSentenceProjectionSegment
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass")
class ConversationTtsFollowComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resumeTargetControlLight() {
        captureResumeControl(dark = false, name = "light")
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resumeTargetControlDark() {
        captureResumeControl(dark = true, name = "dark")
    }

    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resumeTargetControlRtlLargeFont() {
        captureResumeControl(dark = false, name = "rtl_large_font", fontScale = 2f)
    }

    private fun captureResumeControl(
        dark: Boolean,
        name: String,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                WhiteNoiseTheme(darkTheme = dark) {
                    Box(Modifier.size(64.dp)) {
                        TtsResumeFollowButton(onClick = {})
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/tts_resume_target_$name.png")
    }

    @Test
    fun ttsResumeFollowButtonUsesIconOnlyAccessibilitySemantics() {
        var clicked = false
        composeRule.setContent {
            WhiteNoiseTheme {
                TtsResumeFollowButton(onClick = { clicked = true })
            }
        }
        val resumeLabel =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.tts_resume_follow)

        composeRule.onNodeWithText(resumeLabel).assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription(resumeLabel)
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .performClick()
        assertTrue(clicked)
    }

    @Test
    @Config(qualifiers = "en")
    fun ttsResumeFollowButtonTalkBackLabelNamesReadAloudFollow() {
        composeRule.setContent {
            WhiteNoiseTheme {
                TtsResumeFollowButton(onClick = {})
            }
        }

        composeRule
            .onNodeWithContentDescription("Resume following read-aloud")
            .assertIsDisplayed()
    }

    @Test
    fun ttsResumeFollowButtonKeepsButtonRole() {
        composeRule.setContent {
            WhiteNoiseTheme {
                TtsResumeFollowButton(onClick = {})
            }
        }
        val resumeLabel =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.tts_resume_follow)

        composeRule
            .onNodeWithContentDescription(resumeLabel)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    @Config(qualifiers = "mdpi")
    fun directDragSuspendsFollowButProgrammaticScrollDoesNotAndResumeIsAccessible() {
        composeRule.setContent {
            WhiteNoiseTheme {
                val listState = rememberLazyListState()
                val policy =
                    remember {
                        ConversationTtsFollowPolicy().apply {
                            observe(speakingState(), ownsSession = true)
                            claimPendingTarget()
                        }
                    }
                LaunchedEffect(listState, policy) {
                    listState.interactionSource.interactions.collectConversationDragInteractions(
                        onStarted = policy::onUserDrag,
                        awaitScrollSettled = {
                            snapshotFlow { listState.isScrollInProgress }.filter { !it }.first()
                        },
                        onSettled = {},
                    )
                }
                Box {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.height(320.dp).testTag(TRANSCRIPT_TAG),
                    ) {
                        items(80) { index ->
                            Text("Message $index", Modifier.fillMaxWidth().height(56.dp))
                        }
                    }
                    if (policy.showResumeAction) {
                        TtsResumeFollowButton(onClick = policy::resumeFollow)
                    }
                }
            }
        }

        val resumeLabel =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.tts_resume_follow)
        composeRule.onNodeWithTag(TRANSCRIPT_TAG).performScrollToIndex(30)
        composeRule.onNodeWithContentDescription(resumeLabel).assertDoesNotExist()

        composeRule.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeUp() }
        composeRule
            .onNodeWithContentDescription(resumeLabel)
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(resumeLabel).performClick()
        composeRule.onNodeWithContentDescription(resumeLabel).assertDoesNotExist()
    }

    @Test
    fun manualScrollSuspensionSurvivesRestorationForTheActiveSession() {
        val restorationTester = StateRestorationTester(composeRule)
        var groupId by mutableStateOf("group-1")
        var state: TtsState by mutableStateOf(speakingState())
        lateinit var suspendFollow: () -> Unit
        restorationTester.setContent {
            WhiteNoiseTheme {
                val policy = rememberConversationTtsFollowPolicy(groupIdHex = groupId)
                suspendFollow = policy::onUserDrag
                LaunchedEffect(state) {
                    policy.observe(state, ownsSession = true)
                }
                if (policy.showResumeAction) {
                    TtsResumeFollowButton(onClick = policy::resumeFollow)
                }
            }
        }
        composeRule.waitForIdle()
        val resumeLabel =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.tts_resume_follow)

        composeRule.runOnIdle { suspendFollow() }
        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            state =
                (state as TtsState.Speaking).copy(
                    messageProgressFraction = 0.5f,
                    messageProgressGeneration = state.messageProgressGeneration + 1,
                )
        }

        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()

        composeRule.runOnIdle { groupId = "group-2" }
        composeRule.onNodeWithContentDescription(resumeLabel).assertDoesNotExist()
    }

    @Test
    fun directDragWhilePagingIsSuspendedPreventsDeferredFollowScroll() {
        val pagingStarted = CompletableDeferred<Unit>()
        val releasePaging = CompletableDeferred<Unit>()
        lateinit var visibleKeys: () -> List<Any>
        val messages = (0 until 100).map { "message-$it" }
        val targetMessageId = "message-5"

        composeRule.setContent {
            WhiteNoiseTheme {
                DeferredFollowHarness(
                    messages = messages,
                    targetMessageId = targetMessageId,
                    pagingStarted = pagingStarted,
                    releasePaging = releasePaging,
                    onVisibleKeys = { visibleKeys = it },
                )
            }
        }
        composeRule.waitUntil { pagingStarted.isCompleted }

        composeRule.onNodeWithTag(TRANSCRIPT_TAG).performTouchInput { swipeUp() }
        val resumeLabel =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.tts_resume_follow)
        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()
        composeRule.runOnIdle { releasePaging.complete(Unit) }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue(
                "a deferred follow command must not defeat the direct drag",
                targetMessageId !in visibleKeys(),
            )
        }
    }

    @Test
    fun recycledTargetRowIsRemountedByStableKey() {
        var request by mutableStateOf(0)
        lateinit var visibleKeys: () -> List<Any>
        val messages = (0 until 100).map { "message-$it" }

        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 90,
                    targetMessageId = "message-5",
                    request = request,
                    onVisibleKeys = { visibleKeys = it },
                )
            }
        }
        composeRule.runOnIdle { request++ }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue("the recycled target key must be remounted", "message-5" in visibleKeys())
        }
    }

    @Test
    fun pagedTargetUsesItsIndexAfterPrependingRows() {
        var messages by mutableStateOf((50 until 100).map { "message-$it" })
        var request by mutableStateOf(0)
        lateinit var visibleKeys: () -> List<Any>

        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 0,
                    targetMessageId = "message-40",
                    request = request,
                    onVisibleKeys = { visibleKeys = it },
                )
            }
        }
        composeRule.runOnIdle {
            messages = (0 until 100).map { "message-$it" }
            request++
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue("the paged target must be resolved after the prepend", "message-40" in visibleKeys())
        }
    }

    @Test
    fun targetEvictedBetweenBoundedScrollPhasesNeverScrollsReplacementRow() {
        var messages by mutableStateOf((0 until 100).map { "message-$it" })
        var request by mutableStateOf(0)
        var resolveCalls = 0
        lateinit var visibleKeys: () -> List<Any>
        val targetMessageId = "message-5"
        val replacementMessageId = "message-6"

        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 90,
                    targetMessageId = targetMessageId,
                    request = request,
                    onVisibleKeys = { visibleKeys = it },
                    targetIndexResolver = {
                        resolveCalls++
                        if (resolveCalls == 1) {
                            messages.indexOf(targetMessageId).takeIf { it >= 0 }
                        } else {
                            messages = messages.filterNot { it == targetMessageId }
                            null
                        }
                    },
                )
            }
        }
        composeRule.runOnIdle { request++ }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue("the target must be re-resolved after pre-positioning", resolveCalls >= 2)
            assertTrue(
                "the row that replaced the removed target index must not be scrolled into view",
                replacementMessageId !in visibleKeys(),
            )
        }
    }

    @Test
    fun staleLargeRowHeightEstimateCannotLeaveCompactTargetUnmounted() {
        var request by mutableStateOf(0)
        lateinit var visibleKeys: () -> List<Any>
        val messages = (0 until 100).map { "message-$it" }
        val targetMessageId = "message-5"

        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 90,
                    targetMessageId = targetMessageId,
                    request = request,
                    onVisibleKeys = { visibleKeys = it },
                    estimatedItemHeightPx = 10_000,
                )
            }
        }
        composeRule.runOnIdle { request++ }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue("the provisional jump must mount the target row", targetMessageId in visibleKeys())
        }
    }

    @Test
    fun markdownLeafReportsItsNewWindowPositionAfterParentRelayout() {
        var offsetPx by mutableStateOf(0)
        val reportedTops = mutableListOf<Float>()
        val document =
            MarkdownDocumentFfi(
                blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Sentence")))),
                truncated = false,
                blankLinesBefore = byteArrayOf(0),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.offset { IntOffset(0, offsetPx) }) {
                    MarkdownMessageBody(
                        document = document,
                        ttsSentenceLayoutReporter = { _, _, layout, coordinates ->
                            if (layout != null && coordinates != null) {
                                reportedTops += coordinates.positionInWindow().y
                            }
                        },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val initialTop = reportedTops.last()

        composeRule.runOnIdle { offsetPx = 120 }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue(
                "a placement-only move must publish fresh sentence coordinates",
                reportedTops.last() >= initialTop + 119f,
            )
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tallMediaBeforeSentenceUsesMeasuredSentenceGeometry() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.TallMediaBeforeSentence)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/tts_follow_tall_media_sentence_light.png")
    }

    @Test
    fun markdownSentenceSplitAcrossRenderedLeavesWaitsForCompleteGeometry() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.SplitMarkdown)
    }

    @Test
    fun replyAndFooterDoNotBiasBodySentenceFollow() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.ReplyAndFooterAroundBody)
    }

    @Test
    fun reversedPaddedTranscriptAlignsTallMediaSentenceBelowPlayerHeader() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.TallMediaBeforeSentence, reverseLayout = true)
    }

    @Test
    fun reversedPaddedTranscriptAlignsCompleteMultiLeafSentence() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.SplitMarkdown, reverseLayout = true)
    }

    @Test
    fun reversedPaddedTranscriptIgnoresReplyAndFooterForSentenceAlignment() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.ReplyAndFooterAroundBody, reverseLayout = true)
    }

    /** With the real transcript fade, a resumed multi-leaf sentence starts at the fade's opaque edge. */
    @Test
    fun reversedFadedTranscriptAlignsMultiLeafSentenceBelowTheOpaqueEdge() {
        assertMeasuredShapeFollowsSentence(FollowTargetShape.SplitMarkdown, reverseLayout = true, edgeFade = true)
    }

    /** With the real transcript fade, a sentence after tall media lands below the band, not inside it. */
    @Test
    fun reversedFadedTranscriptAlignsTallMediaSentenceBelowTheOpaqueEdge() {
        assertMeasuredShapeFollowsSentence(
            FollowTargetShape.TallMediaBeforeSentence,
            reverseLayout = true,
            edgeFade = true,
        )
    }

    /** Offscreen entry into a tall message lands directly near sentence 0 without leaving it unmounted. */
    @Test
    @Config(qualifiers = "mdpi")
    fun tallMessageOffscreenEntryLandsDirectlyNearSentenceZero() {
        var request by mutableStateOf(0)
        lateinit var targetLayout: () -> Pair<Rect?, Rect?>
        val messages = (0 until 30).map { "message-$it" }
        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 25,
                    targetMessageId = "message-5",
                    request = request,
                    onVisibleKeys = {},
                    targetShape = FollowTargetShape.TallTopSentence,
                    onTargetLayout = { targetLayout = it },
                    estimatedItemHeightPx = 1_200,
                    reverseLayout = true,
                    sentenceIndex = 0,
                    sentenceCount = 10,
                    allowCorrectiveScroll = false,
                )
            }
        }
        composeRule.runOnIdle { request++ }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            val (sentenceBounds, viewportBounds) = targetLayout()
            val sentence = requireNotNull(sentenceBounds)
            val viewport = requireNotNull(viewportBounds)
            val topDelta = kotlin.math.abs(sentence.top - viewport.top)
            assertTrue("sentence 0 top ${sentence.top} must align with viewport top ${viewport.top}", topDelta <= 2f)
            assertTrue("sentence 0 bottom must remain inside viewport", sentence.bottom <= viewport.bottom + 2f)
        }
    }

    /** Viewport changes keep already-visible sentences still and re-reveal clipped speaking sentences. */
    @Test
    fun viewportChangeRevealsClippedSpeakingAndKeepsVisibleStill() {
        val speaking = speakingState("message-5")
        val target = requireNotNull(speaking.conversationFollowTargetOrNull())
        val harness = mountViewportRecheckHarness(speaking, target)
        val baseline = harness.handle.retryGeneration

        // Shrinking the viewport while the sentence stays fully visible does not recheck.
        composeRule.runOnIdle { harness.setViewportBottom(400f) }
        composeRule.waitForIdle()
        assertTrue(harness.handle.retryGeneration == baseline)
        assertTrue(harness.handle.policy.claimPendingRequest() == null)

        // Clipping while speaking triggers a non-top-anchored viewport recheck.
        composeRule.runOnIdle { harness.setViewportBottom(220f) }
        composeRule.waitForIdle()
        assertTrue(harness.handle.retryGeneration == baseline + 1L)
        val recheck = requireNotNull(harness.handle.policy.claimPendingRequest())
        assertTrue(!recheck.anchorAtTop)
    }

    /** Viewport changes re-reveal clipped paused sentences unless direct user drag suspended follow. */
    @Test
    fun viewportChangeRevealsClippedPausedUnlessUserDragged() {
        val speaking = speakingState("message-5")
        val paused = pausedState(speaking)
        val target = requireNotNull(speaking.conversationFollowTargetOrNull())
        val harness = mountViewportRecheckHarness(speaking, target)
        val baseline = harness.handle.retryGeneration

        // Clipping while paused re-reveals cleanly without top-anchoring.
        composeRule.runOnIdle {
            harness.handle.policy.observe(paused, ownsSession = true)
            harness.setState(paused)
            harness.setViewportBottom(210f)
        }
        composeRule.waitForIdle()
        assertTrue(harness.handle.retryGeneration == baseline + 1L)
        val pausedRecheck = requireNotNull(harness.handle.policy.claimPendingRequest())
        assertTrue(!pausedRecheck.anchorAtTop)
        harness.handle.policy.onFollowSucceeded(target)

        // Direct user drag keeps follow suspended even when the viewport clips further.
        composeRule.runOnIdle {
            harness.handle.suspendForDirectDrag(paused, ownsSession = true)
            harness.setViewportBottom(180f)
        }
        composeRule.waitForIdle()
        assertTrue(harness.handle.retryGeneration == baseline + 1L)
        assertTrue(harness.handle.policy.claimPendingRequest() == null)
    }

    /** Viewport changes never pull a paused transcript toward an off-screen sentence with no reported row. */
    @Test
    fun viewportChangeDoesNotRecheckPausedTargetWithoutReportedRow() {
        val speaking = speakingState("message-5")
        val paused = pausedState(speaking)
        val target = requireNotNull(speaking.conversationFollowTargetOrNull())
        val harness = mountViewportRecheckHarness(speaking, target, reportRow = false)
        val baseline = harness.handle.retryGeneration

        composeRule.runOnIdle {
            harness.handle.policy.observe(paused, ownsSession = true)
            harness.setState(paused)
            harness.setViewportBottom(210f)
        }
        composeRule.waitForIdle()
        assertTrue(harness.handle.retryGeneration == baseline)
        assertTrue(harness.handle.policy.claimPendingRequest() == null)
    }

    private class ViewportRecheckTestHarness(
        val handle: ConversationTtsFollowHandle,
        val setState: (TtsState) -> Unit,
        val setViewportBottom: (Float) -> Unit,
    )

    /** Mounts a minimal viewport-recheck observer, optionally reporting one sentence at y=200..260. */
    private fun mountViewportRecheckHarness(
        initialState: TtsState.Speaking,
        target: ConversationTtsFollowTarget,
        reportRow: Boolean = true,
    ): ViewportRecheckTestHarness {
        val handle = ConversationTtsFollowHandle(ConversationTtsFollowPolicy())
        val rowInstance = Any()
        val coverage = setOf(TtsSentenceProjectionSegment("plain", 0, 16))
        var currentState: TtsState by mutableStateOf(initialState)
        var viewportBottom by mutableStateOf(600f)

        composeRule.setContent {
            WhiteNoiseTheme {
                LaunchedEffect(viewportBottom, currentState) {
                    val viewport = Rect(0f, 100f, 300f, viewportBottom)
                    handle.sentenceLayouts.updateViewportBounds(viewport)
                    handle.recheckViewportIfNeeded(
                        state = currentState,
                        ownsSession = true,
                        viewportBounds = viewport,
                        followJumpActive = false,
                    )
                }
            }
        }
        composeRule.runOnIdle {
            handle.policy.observe(initialState, ownsSession = true)
            handle.policy.claimPendingRequest()
            if (reportRow) {
                handle.sentenceLayouts.mountRow(target.messageIdHex, rowInstance)
                handle.sentenceLayouts.report(
                    ConversationTtsSentenceLayoutReport(
                        target = target,
                        rowInstance = rowInstance,
                        renderedLeafId = "plain",
                        boundsInWindow = Rect(0f, 200f, 300f, 260f),
                        coverage = coverage,
                        expectedCoverage = coverage,
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        return ViewportRecheckTestHarness(handle, { currentState = it }, { viewportBottom = it })
    }

    /** Creates a paused state mirroring [speaking] for viewport-recheck Compose tests. */
    private fun pausedState(speaking: TtsState.Speaking): TtsState.Paused =
        TtsState.Paused(
            sessionId = speaking.sessionId,
            chunkIndex = speaking.chunkIndex,
            chunkCount = speaking.chunkCount,
            messageIndex = speaking.messageIndex,
            messageCount = speaking.messageCount,
            sentenceIndexWithinMessage = speaking.sentenceIndexWithinMessage,
            sentenceCountWithinMessage = speaking.sentenceCountWithinMessage,
            messagePreview = speaking.messagePreview,
            passage = speaking.passage,
        )

    /** Follows one target and asserts its sentence begins at the speech viewport top and fits inside it. */
    private fun assertMeasuredShapeFollowsSentence(
        shape: FollowTargetShape,
        reverseLayout: Boolean = false,
        edgeFade: Boolean = false,
    ) {
        var request by mutableStateOf(0)
        lateinit var targetLayout: () -> Pair<Rect?, Rect?>
        var readingTop: () -> Float? = { null }
        val messages = (0 until 30).map { "message-$it" }
        composeRule.setContent {
            WhiteNoiseTheme {
                FollowViewportHarness(
                    messages = messages,
                    initialFirstVisibleItemIndex = 25,
                    targetMessageId = "message-5",
                    request = request,
                    onVisibleKeys = {},
                    targetShape = shape,
                    onTargetLayout = { targetLayout = it },
                    reverseLayout = reverseLayout,
                    edgeFade = edgeFade,
                    onReadingTop = { readingTop = it },
                )
            }
        }
        composeRule.runOnIdle { request++ }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            val (sentenceBounds, viewportBounds) = targetLayout()
            val sentence = requireNotNull(sentenceBounds)
            val viewport = requireNotNull(viewportBounds)
            if (edgeFade) {
                val fadePx = with(composeRule.density) { TRANSCRIPT_EDGE_FADE_HEIGHT.toPx() }
                assertTrue(
                    "speech must exclude the settled top fade: ${viewport.top} vs ${readingTop()} + $fadePx",
                    kotlin.math.abs(viewport.top - (requireNotNull(readingTop()) + fadePx)) <= 1f,
                )
            }
            val topDelta = kotlin.math.abs(sentence.top - viewport.top)
            assertTrue(
                "sentence top ${sentence.top} must use viewport top ${viewport.top} in $viewport",
                topDelta <= 2f,
            )
            assertTrue("sentence bottom must remain inside the viewport", sentence.bottom <= viewport.bottom + 2f)
        }
    }

    /** Applies the production transcript fade, publishing to [viewport], only when [enabled]. */
    @Composable
    private fun Modifier.optionalTranscriptFade(
        enabled: Boolean,
        listState: LazyListState,
        overlapPx: Int,
        viewport: ConversationTimelineViewport,
    ): Modifier =
        if (enabled) {
            transcriptEdgeFade(
                listState = listState,
                composerOverlap = with(LocalDensity.current) { overlapPx.toDp() },
                geometry = viewport.edgeFade,
            )
        } else {
            this
        }

    /** Mounts a follow target in a measured list, optionally reversed under the real transcript fade. */
    @Composable
    @Suppress("LongMethod")
    private fun FollowViewportHarness(
        messages: List<String>,
        initialFirstVisibleItemIndex: Int,
        targetMessageId: String,
        request: Int,
        onVisibleKeys: (() -> List<Any>) -> Unit,
        targetIndexResolver: (() -> Int?)? = null,
        targetShape: FollowTargetShape = FollowTargetShape.Compact,
        onTargetLayout: ((() -> Pair<Rect?, Rect?>) -> Unit)? = null,
        estimatedItemHeightPx: Int? = null,
        reverseLayout: Boolean = false,
        edgeFade: Boolean = false,
        onReadingTop: ((() -> Float?) -> Unit)? = null,
        sentenceIndex: Int = 1,
        sentenceCount: Int = 3,
        allowCorrectiveScroll: Boolean = true,
    ) {
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialFirstVisibleItemIndex)
        val sentenceLayouts = remember { ConversationTtsSentenceLayoutRegistry() }
        val target = followTarget(targetMessageId, sentenceIndex = sentenceIndex, sentenceCount = sentenceCount)
        val overlap = with(LocalDensity.current) { 40.dp.roundToPx() }
        val basePadding = with(LocalDensity.current) { 11.dp.roundToPx() }
        val timelineViewport =
            remember(listState, overlap, basePadding) {
                ConversationTimelineViewport(listState).apply {
                    enabled = reverseLayout
                    onComposerMeasured(overlap, overlap)
                    onBottomChromeMeasured(overlap)
                    onPaddingMeasured(basePadding, overlap)
                }
            }
        val coordinator =
            remember(listState) {
                ConversationScrollCoordinator(
                    writer = LazyListConversationScrollWriter(listState),
                    initialMode = ConversationScrollMode.ReadingHistory(null, 0),
                )
            }
        onVisibleKeys { listState.layoutInfo.visibleItemsInfo.map { it.key } }
        onTargetLayout?.invoke {
            sentenceLayouts.completeSentenceBounds(target) to
                sentenceLayouts.viewportBoundsInWindow
        }
        onReadingTop?.invoke { timelineViewport.readingBoundsInWindow?.top }
        if (edgeFade) {
            // As the screen does: the painted fade changes without moving the list, so observe it.
            LaunchedEffect(timelineViewport) {
                snapshotFlow { timelineViewport.speechBoundsInWindow }.collect { bounds ->
                    bounds?.let(sentenceLayouts::updateViewportBounds)
                }
            }
        }
        LaunchedEffect(request, targetMessageId) {
            if (request == 0) return@LaunchedEffect
            val targetIndex = messages.indexOf(targetMessageId)
            if (targetIndex < 0) return@LaunchedEffect
            followTtsTargetInViewport(
                target = target,
                direction = TtsFollowDirection.Forward,
                anchorAtTop = true,
                itemKey = targetMessageId,
                targetIndex = targetIndex,
                estimatedItemHeightPx = estimatedItemHeightPx,
                listState = listState,
                timelineViewport = timelineViewport.takeIf { reverseLayout },
                scrollCoordinator = coordinator,
                sentenceLayouts = sentenceLayouts,
                claimPreposition = { true },
                claimCorrectiveScroll = { allowCorrectiveScroll },
                resolveTargetIndex =
                    targetIndexResolver
                        ?: { messages.indexOf(targetMessageId).takeIf { it >= 0 } },
                isCurrentTarget = { true },
                currentScrollAnchor = {
                    ConversationScrollAnchor(
                        listIndex = listState.firstVisibleItemIndex,
                        pixelOffset = listState.firstVisibleItemScrollOffset,
                        itemId =
                            listState.layoutInfo.visibleItemsInfo
                                .firstOrNull()
                                ?.key
                                ?.toString(),
                        messageId =
                            listState.layoutInfo.visibleItemsInfo
                                .firstOrNull()
                                ?.key
                                ?.toString(),
                    )
                },
            )
        }
        Column {
            if (reverseLayout) Text("Read aloud player", Modifier.height(48.dp))
            LazyColumn(
                state = listState,
                reverseLayout = reverseLayout,
                contentPadding =
                    if (reverseLayout) {
                        PaddingValues(top = 23.dp, bottom = 51.dp)
                    } else {
                        PaddingValues(0.dp)
                    },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .onGloballyPositioned {
                            timelineViewport.onPaintViewportMeasured(it)
                            if (edgeFade) return@onGloballyPositioned
                            val bounds =
                                if (reverseLayout) timelineViewport.readingBoundsInWindow else it.boundsInWindow()
                            bounds?.let(sentenceLayouts::updateViewportBounds)
                        }.optionalTranscriptFade(edgeFade, listState, overlap, timelineViewport),
            ) {
                items(messages, key = { it }) { messageId ->
                    if (messageId == targetMessageId) {
                        ProductionShapedFollowTargetRow(
                            messageId = messageId,
                            target = target,
                            shape = targetShape,
                            sentenceLayouts = sentenceLayouts,
                        )
                    } else {
                        Text(messageId, Modifier.fillMaxWidth().height(80.dp))
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("LongMethod")
    private fun DeferredFollowHarness(
        messages: List<String>,
        targetMessageId: String,
        pagingStarted: CompletableDeferred<Unit>,
        releasePaging: CompletableDeferred<Unit>,
        onVisibleKeys: (() -> List<Any>) -> Unit,
    ) {
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = 90)
        val sentenceLayouts = remember { ConversationTtsSentenceLayoutRegistry() }
        val coordinator =
            remember(listState) {
                ConversationScrollCoordinator(
                    writer = LazyListConversationScrollWriter(listState),
                    initialMode = ConversationScrollMode.ReadingHistory(null, 0),
                )
            }
        val policy =
            remember {
                ConversationTtsFollowPolicy().apply {
                    observe(speakingState(targetMessageId), ownsSession = true)
                }
            }
        onVisibleKeys { listState.layoutInfo.visibleItemsInfo.map { it.key } }
        LaunchedEffect(listState, policy) {
            listState.interactionSource.interactions.collectConversationDragInteractions(
                onStarted = {
                    policy.onUserDrag()
                    coordinator.onUserGestureStarted(listState.followAnchor())
                },
                awaitScrollSettled = {
                    snapshotFlow { listState.isScrollInProgress }.filter { !it }.first()
                },
                onSettled = {},
            )
        }
        LaunchedEffect(policy, targetMessageId) {
            val request = policy.claimPendingRequest() ?: return@LaunchedEffect
            val target = request.target
            pagingStarted.complete(Unit)
            releasePaging.await()
            if (!policy.isCurrentTarget(target)) return@LaunchedEffect
            followTtsTargetInViewport(
                target = target,
                direction = request.direction,
                anchorAtTop = request.anchorAtTop,
                itemKey = targetMessageId,
                targetIndex = messages.indexOf(targetMessageId),
                estimatedItemHeightPx = null,
                listState = listState,
                scrollCoordinator = coordinator,
                sentenceLayouts = sentenceLayouts,
                claimPreposition = { policy.claimPreposition(target) },
                claimCorrectiveScroll = { policy.claimCorrectiveScroll(target) },
                resolveTargetIndex = { messages.indexOf(targetMessageId).takeIf { it >= 0 } },
                isCurrentTarget = { policy.isCurrentTarget(target) },
                currentScrollAnchor = { listState.followAnchor() },
            )
        }
        Box {
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .testTag(TRANSCRIPT_TAG)
                        .onGloballyPositioned { sentenceLayouts.updateViewportBounds(it.boundsInWindow()) },
            ) {
                items(messages, key = { it }) { messageId ->
                    if (messageId == targetMessageId) {
                        ProductionShapedFollowTargetRow(
                            messageId = messageId,
                            target = followTarget(messageId),
                            shape = FollowTargetShape.Compact,
                            sentenceLayouts = sentenceLayouts,
                        )
                    } else {
                        Text(messageId, Modifier.fillMaxWidth().height(80.dp))
                    }
                }
            }
            if (policy.showResumeAction) {
                TtsResumeFollowButton(onClick = policy::resumeFollow)
            }
        }
    }

    @Composable
    @Suppress("LongMethod")
    private fun ProductionShapedFollowTargetRow(
        messageId: String,
        target: ConversationTtsFollowTarget,
        shape: FollowTargetShape,
        sentenceLayouts: ConversationTtsSentenceLayoutRegistry,
    ) {
        val rowInstance = remember(messageId) { Any() }
        val segments =
            remember(shape) {
                when (shape) {
                    FollowTargetShape.SplitMarkdown ->
                        listOf(
                            TtsSentenceProjectionSegment("markdown-a", 0, 8),
                            TtsSentenceProjectionSegment("markdown-b", 8, 16),
                        )
                    else -> listOf(TtsSentenceProjectionSegment("plain", 0, 16))
                }.toSet()
            }
        DisposableEffect(sentenceLayouts, messageId, rowInstance) {
            sentenceLayouts.mountRow(messageId, rowInstance)
            onDispose { sentenceLayouts.unmountRow(messageId, rowInstance) }
        }
        Column(Modifier.fillMaxWidth()) {
            when (shape) {
                FollowTargetShape.Compact ->
                    FollowSentenceFragment(
                        text = "Measured sentence",
                        leafId = "plain",
                        heightDp = 80,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = segments,
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                FollowTargetShape.TallMediaBeforeSentence -> {
                    Box(Modifier.fillMaxWidth().height(500.dp))
                    FollowSentenceFragment(
                        text = "Sentence after tall media",
                        leafId = "plain",
                        heightDp = 48,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = segments,
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                    Box(Modifier.fillMaxWidth().height(180.dp))
                }
                FollowTargetShape.SplitMarkdown -> {
                    Box(Modifier.fillMaxWidth().height(460.dp))
                    FollowSentenceFragment(
                        text = "Markdown",
                        leafId = "markdown-a",
                        heightDp = 40,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = setOf(TtsSentenceProjectionSegment("markdown-a", 0, 8)),
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                    FollowSentenceFragment(
                        text = "sentence",
                        leafId = "markdown-b",
                        heightDp = 40,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = setOf(TtsSentenceProjectionSegment("markdown-b", 8, 16)),
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                    Box(Modifier.fillMaxWidth().height(120.dp))
                }
                FollowTargetShape.ReplyAndFooterAroundBody -> {
                    Box(Modifier.fillMaxWidth().height(180.dp))
                    FollowSentenceFragment(
                        text = "Body sentence",
                        leafId = "plain",
                        heightDp = 48,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = segments,
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                    Box(Modifier.fillMaxWidth().height(300.dp))
                }
                FollowTargetShape.TallTopSentence -> {
                    FollowSentenceFragment(
                        text = "First sentence of tall message",
                        leafId = "plain",
                        heightDp = 48,
                        target = target,
                        rowInstance = rowInstance,
                        coverage = segments,
                        expectedCoverage = segments,
                        sentenceLayouts = sentenceLayouts,
                    )
                    Box(Modifier.fillMaxWidth().height(1_152.dp))
                }
            }
        }
    }

    @Composable
    private fun FollowSentenceFragment(
        text: String,
        leafId: String,
        heightDp: Int,
        target: ConversationTtsFollowTarget,
        rowInstance: Any,
        coverage: Set<TtsSentenceProjectionSegment>,
        expectedCoverage: Set<TtsSentenceProjectionSegment>,
        sentenceLayouts: ConversationTtsSentenceLayoutRegistry,
    ) {
        DisposableEffect(sentenceLayouts, target, rowInstance, leafId) {
            onDispose { sentenceLayouts.clear(target, rowInstance, leafId) }
        }
        Text(
            text,
            Modifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .onGloballyPositioned { coordinates ->
                    val topLeft = coordinates.localToWindow(Offset.Zero)
                    sentenceLayouts.report(
                        ConversationTtsSentenceLayoutReport(
                            target = target,
                            rowInstance = rowInstance,
                            renderedLeafId = leafId,
                            boundsInWindow =
                                Rect(
                                    left = topLeft.x,
                                    top = topLeft.y,
                                    right = topLeft.x + coordinates.size.width,
                                    bottom = topLeft.y + coordinates.size.height,
                                ),
                            coverage = coverage,
                            expectedCoverage = expectedCoverage,
                        ),
                    )
                },
        )
    }

    private enum class FollowTargetShape {
        Compact,
        TallMediaBeforeSentence,
        SplitMarkdown,
        ReplyAndFooterAroundBody,
        TallTopSentence,
    }

    private fun LazyListState.followAnchor() =
        ConversationScrollAnchor(
            listIndex = firstVisibleItemIndex,
            pixelOffset = firstVisibleItemScrollOffset,
            itemId = null,
            messageId = null,
        )

    private fun speakingState(messageId: String = "message-1"): TtsState.Speaking {
        val target = followTarget(messageId)
        return TtsState.Speaking(
            chunkIndex = 0,
            chunkCount = 1,
            sentenceIndexWithinMessage = target.sentenceIndex,
            sentenceCountWithinMessage = target.sentenceCount,
            messageIndex = 0,
            messageCount = 1,
            messagePreview = "Sentence",
            passage =
                TtsPassage(
                    messageIdHex = target.messageIdHex,
                    sentenceIndex = target.sentenceIndex,
                    projectionId = target.projectionId,
                    timelineAt = target.timelineAt,
                ),
            sessionId = target.sessionId,
        )
    }

    private fun followTarget(
        messageId: String,
        sentenceIndex: Int = 1,
        sentenceCount: Int = 3,
    ) = ConversationTtsFollowTarget(
        sessionId = 7L,
        messageIdHex = messageId,
        sentenceIndex = sentenceIndex,
        sentenceCount = sentenceCount,
        projectionId = "projection-$messageId",
        timelineAt = 42uL,
    )

    private companion object {
        const val TRANSCRIPT_TAG = "tts-follow-transcript"
    }
}
