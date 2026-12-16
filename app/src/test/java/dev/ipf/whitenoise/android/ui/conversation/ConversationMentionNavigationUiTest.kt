package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.ReplyNavigation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Physical bounds, not screenshots alone, prove the production command's reversed-list destination. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Suppress("LargeClass") // Every mention landing variant shares one real-list fixture and its harness state.
class ConversationMentionNavigationUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** One short newer row still leaves insufficient native runway for a near-tail mention. */
    @Test
    fun shortSecondNewestMentionUsesNaturalTailSpacing() {
        assertMentionTop(
            MentionFixture(
                Target(80, 1),
                initialIndex = 90,
                dark = true,
                captureName = "conversation_mention_near_tail_dark",
            ),
        )
    }

    /** Keyboard and composer reduction keep a near-tail mention fully visible above the composer, with no extra gap. */
    @Test
    fun shortSecondNewestMentionClearsComposerWithoutExtraSpacing() {
        assertMentionTop(
            MentionFixture(Target(80, 1), viewportHeight = 260, padding = 64, overlap = 32, initialIndex = 90),
        )
    }

    /** A near-tail command must remeasure and re-resolve its target after an incoming row and header shift it. */
    @Test
    fun secondNewestMentionWindowChangeRemeasuresTheShiftedTarget() {
        assertMentionTop(
            MentionFixture(
                Target(80, 1),
                initialIndex = 90,
                suspendedAction = SuspendedMentionAction.Window,
            ),
        )
    }

    /** A genuine end mention must not invent scroll room below it. */
    @Test
    fun shortNewestMentionWithNoNewerRowsUsesNormalTailSpacing() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                initialIndex = 90,
                restoreTail = true,
                captureName = "conversation_mention_newest_light",
            ),
        )
    }

    /** A gesture at the natural tail keeps ordinary following and shows no return affordance. */
    @Test
    fun gestureAtNewestMentionResumesTailFollowingWithoutAnUnneededReturnControl() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                initialIndex = 90,
                restoreTail = true,
                gestureAfterLanding = true,
            ),
        )
    }

    /** A natural-tail landing follows the tail, so leaving saves no snapshot and reopening rests at the same edge. */
    @Test
    fun newestMentionNaturalLandingSurvivesRouteRecreation() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                initialIndex = 90,
                restoreTail = true,
                reopenAfterLanding = true,
            ),
        )
    }

    /** Keyboard and RTL geometry uses fixed rows, enlarged glyphs provide separate rendering coverage. */
    @Test
    fun shortNewestMentionWithKeyboardUsesNormalTailSpacing() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                viewportHeight = 260,
                padding = 32,
                initialIndex = 90,
                rtl = true,
                fontScale = 2f,
                captureName = "conversation_mention_newest_large_rtl",
            ),
        )
    }

    /** A reader resting at the newest mention follows the tail, so one arrival is revealed above the composer. */
    @Test
    fun incomingAfterNewestMentionIsRevealedAtTheTail() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                initialIndex = 90,
                restoreTail = true,
                incomingAfterLanding = true,
            ),
        )
    }

    /** A reader parked at an earlier mention keeps that position, and the return control reports the arrival. */
    @Test
    fun incomingAfterEarlierMentionKeepsTheReadingTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                restoreTail = true,
                incomingAfterLanding = true,
            ),
        )
    }

    /** A newest mention slightly taller than the clear viewport keeps its beginning when a row arrives. */
    @Test
    fun slightlyOversizedNewestMentionKeepsItsReadingTopAcrossAnArrival() {
        assertMentionTop(
            MentionFixture(
                target = Target(480, 0),
                padding = 144,
                overlap = 132,
                initialIndex = 90,
                incomingAfterLanding = true,
            ),
        )
    }

    /** A newest mention slightly taller than the clear viewport saves its reading snapshot on leave. */
    @Test
    fun slightlyOversizedNewestMentionKeepsItsSnapshotAcrossReopen() {
        assertMentionTop(
            MentionFixture(
                target = Target(480, 0),
                padding = 144,
                overlap = 132,
                initialIndex = 90,
                reopenAfterLanding = true,
            ),
        )
    }

    /** An older mention with only a sliver of the newest row visible keeps its reading top on an arrival. */
    @Test
    fun olderMentionWithAPartlyVisibleTailKeepsItsReadingTopAcrossAnArrival() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 5),
                incomingAfterLanding = true,
            ),
        )
    }

    /** An older mention with only a sliver of the newest row visible saves its snapshot on leave. */
    @Test
    fun olderMentionWithAPartlyVisibleTailKeepsItsSnapshotAcrossReopen() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 5),
                reopenAfterLanding = true,
            ),
        )
    }

    /** A short mention with enough newer content lands at the physical reading top. */
    @Test
    fun shortMentionStartsAtThePhysicalTop() {
        assertMentionTop(MentionFixture(target = Target(80)))
    }

    /** A mention taller than the viewport lands with its beginning at the physical top. */
    @Test
    fun oversizedMentionStartsAtThePhysicalTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                captureName = "conversation_mention_tall",
            ),
        )
    }

    @Test
    fun keyboardReducedViewportStillShowsTheBeginning() {
        assertMentionTop(MentionFixture(target = Target(720), viewportHeight = 260, padding = 32))
    }

    /** An expanded composer overlapping the list does not move the reading top. */
    @Test
    fun expandedComposerOverlapDoesNotShiftTheReadingTop() {
        assertMentionTop(MentionFixture(target = Target(80), padding = 144, overlap = 120))
    }

    @Test
    fun tallMentionWithExpandedComposerAndRtlShowsTheBeginning() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                padding = 144,
                overlap = 120,
                rtl = true,
            ),
        )
    }

    /** A far, unmeasured target is reached through bounded navigation and measured against fresh geometry. */
    @Test
    fun farUnmeasuredMentionUsesBoundedNavigationAndFreshGeometry() {
        assertMentionTop(MentionFixture(target = Target(720, 150)))
    }

    @Test
    fun endMentionAcrossMoreThanFiftyMixedRowsStillStartsAtThePhysicalTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                initialIndex = 90,
                mixedRows = true,
            ),
        )
    }

    /** A short end mention with a reduced viewport and expanded composer still starts at the physical top. */
    @Test
    fun endMentionWithKeyboardAndComposerStillStartsAtThePhysicalTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                viewportHeight = 260,
                padding = 144,
                overlap = 120,
                initialIndex = 90,
                mixedRows = true,
            ),
        )
    }

    /** A media-like target height changes while the real list command is suspended awaiting layout. */
    @Test
    fun targetMeasurementChangeDuringSuspensionUsesFreshPhysicalBounds() {
        assertMentionTop(suspendedFixture(SuspendedMentionAction.Height))
    }

    /** New tail rows and a structural header shift the target index while layout is suspended. */
    @Test
    fun windowAndHeaderChangeDuringSuspensionUsesTheCurrentTargetKey() {
        assertMentionTop(suspendedFixture(SuspendedMentionAction.Window))
    }

    /** Repeated @ owns one completion; an obsolete suspended command cannot mark the target visited. */
    @Test
    fun repeatedTapSupersedesTheSuspendedMentionVisit() {
        assertMentionTop(suspendedFixture(SuspendedMentionAction.RepeatedTap))
    }

    /** A real drag supersedes the waiting command before any stale landing/read completion can occur. */
    @Test
    fun dragDuringSuspendedMentionPreventsOldLandingAndCompletion() {
        assertMentionTop(suspendedFixture(SuspendedMentionAction.Drag))
    }

    @Test
    fun tallUnseenMentionFromHistoryStopsAtItsBeginningInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                initialIndex = 90,
                productionGeometry = true,
            ),
        )
    }

    /** A few unread rows need no preposition, and the tall target still lands without a correction. */
    @Test
    fun tallUnseenMentionAFewRowsAwayStopsAtItsBeginningInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                initialIndex = 13,
                productionGeometry = true,
            ),
        )
    }

    /** Tall approach rows make the estimate too large for a short target; the travel still never reverses. */
    @Test
    fun shortUnseenMentionAcrossTallRowsStopsAtItsBeginningInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                viewportHeight = 260,
                padding = 32,
                initialIndex = 90,
                mixedRows = true,
                productionGeometry = true,
            ),
        )
    }

    /** A short mention lands below the active top transcript fade with the spacing gap. */
    @Test
    fun shortMentionWithActiveFadeLandsBelowOpaqueBoundaryWithGap() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                padding = 64,
                overlap = 56,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** A tall mention lands with its opening text below the active top fade and gap. */
    @Test
    fun tallMentionWithActiveFadeLandsBelowOpaqueBoundaryWithGap() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                padding = 64,
                overlap = 56,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** A far, unmeasured tall mention reaches the fade-cleared top in one forward travel without snapping back. */
    @Test
    fun farUnmeasuredTallMentionReachesFadeClearedTopInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                padding = 64,
                overlap = 56,
                initialIndex = 90,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** Approaching an unmeasured short target from the newest edge lands at the fade-cleared top in one travel. */
    @Test
    fun farUnmeasuredShortMentionFromNewestEdgeReachesFadeClearedTopInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(40, 28),
                padding = 64,
                overlap = 56,
                initialIndex = 0,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** Approaching an unmeasured tall target from the newest edge lands at the fade-cleared top in one travel. */
    @Test
    fun farUnmeasuredTallMentionFromNewestEdgeReachesFadeClearedTopInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(720, 28),
                padding = 64,
                overlap = 56,
                initialIndex = 0,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** Starting at the very oldest edge where the top fade is inactive still reaches the fade-cleared top once. */
    @Test
    fun mentionFromOldestEdgeProjectsActiveFadeAndLandsInOneTravel() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                padding = 64,
                overlap = 56,
                initialIndex = 13,
                oldestIndex = 14,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** A newest-boundary mention already clear of both fade and composer keeps natural tail spacing. */
    @Test
    fun newestMentionWithActiveFadeKeepsNaturalTailSpacing() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 0),
                padding = 64,
                overlap = 56,
                initialIndex = 90,
                restoreTail = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.NaturalTail(minFadeClearanceDp = 28),
            ),
        )
    }

    /** A near-tail mention already clearing the top fade keeps natural tail spacing instead of shifting older. */
    @Test
    fun nearTailMentionAlreadyClearingFadeStaysAtNaturalTail() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 1),
                viewportHeight = 250,
                padding = 64,
                overlap = 32,
                initialIndex = 0,
                edgeFade = true,
                expectNoScrollWrites = true,
                expectedLanding = ExpectedLanding.NaturalTail(minFadeClearanceDp = 28),
            ),
        )
    }

    /** Approaching the same fade-clearing near-tail mention from history also settles at natural tail and follows. */
    @Test
    fun nearTailMentionClearingFadeFromHistorySettlesAtNaturalTailAndFollowsArrival() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 1),
                viewportHeight = 250,
                padding = 64,
                overlap = 32,
                initialIndex = 90,
                incomingAfterLanding = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.NaturalTail(minFadeClearanceDp = 28),
            ),
        )
    }

    /**
     * At a sender change, the 12 dp blank gap above the bubble lets a row starting at y = 24 dp place its bubble
     * at y = 36 dp (clear of the 28 dp fade); jumping from history settles at the natural tail and follows arrivals.
     */
    @Test
    fun nearTailMentionWithSenderChangeClearsFadeAtNaturalTailAndFollowsArrival() {
        assertMentionTop(
            MentionFixture(
                target = Target(88, 1),
                viewportHeight = 250,
                padding = 64,
                overlap = 32,
                initialIndex = 90,
                restoreTail = true,
                incomingAfterLanding = true,
                edgeFade = true,
                targetSenderGapDp = 12,
                expectedLanding = ExpectedLanding.NaturalTail(minFadeClearanceDp = 28),
            ),
        )
    }

    /** Already at the natural tail, a sender-changed mention whose bubble clears the fade stays put with no scroll. */
    @Test
    fun nearTailMentionWithSenderChangeAlreadyAtNaturalTailStaysAtTail() {
        assertMentionTop(
            MentionFixture(
                target = Target(88, 1),
                viewportHeight = 250,
                padding = 64,
                overlap = 32,
                initialIndex = 0,
                edgeFade = true,
                targetSenderGapDp = 12,
                expectNoScrollWrites = true,
                expectedLanding = ExpectedLanding.NaturalTail(minFadeClearanceDp = 28),
            ),
        )
    }

    /** A near-tail mention whose top sits under the active fade moves down to clear it with the gap. */
    @Test
    fun nearTailMentionUnderActiveFadeMovesBelowFadeWithGap() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 1),
                viewportHeight = 220,
                padding = 64,
                overlap = 32,
                initialIndex = 0,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** Starting at the oldest edge where pre-move fade is off must not pull to a tail position the fade covers. */
    @Test
    fun nearTailMentionFromOldestEdgeDoesNotBounceThroughFadeCoveredTail() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 1),
                viewportHeight = 230,
                padding = 64,
                overlap = 32,
                initialIndex = 2,
                oldestIndex = 2,
                oldestRowHeight = 38,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** A short keyboard-open viewport still lands mentions below the fade with the gap when room remains. */
    @Test
    fun keyboardOpenViewportLandsMentionBelowFadeWithGap() {
        assertMentionTop(
            MentionFixture(
                target = Target(720),
                viewportHeight = 260,
                padding = 144,
                overlap = 120,
                initialIndex = 90,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(36),
            ),
        )
    }

    /** A cramped keyboard-open viewport reduces clearance gradually so opening text remains readable above chrome. */
    @Test
    fun crampedKeyboardViewportShrinksClearanceToKeepOpeningReadable() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                viewportHeight = 172,
                padding = 144,
                overlap = 120,
                initialIndex = 90,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(20),
            ),
        )
    }

    /** A nearly closed keyboard viewport prefers the clear top rather than pushing the opening behind the composer. */
    @Test
    fun nearlyClosedKeyboardViewportFallsBackToClearTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                viewportHeight = 150,
                padding = 144,
                overlap = 120,
                initialIndex = 90,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(0),
            ),
        )
    }

    /** When top fade and composer band meet with no opaque room, the jump prefers the clear top without error. */
    @Test
    fun viewportWithNoOpaqueRoomFallsBackToClearTop() {
        assertMentionTop(
            MentionFixture(
                target = Target(80),
                viewportHeight = 148,
                padding = 144,
                overlap = 120,
                initialIndex = 90,
                productionGeometry = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(0),
            ),
        )
    }

    /** At the oldest boundary, older history shorter than the fade clearance clamps cleanly without blank space. */
    @Test
    fun mentionNearOldestBoundaryClampsWithoutAddingBlankHistory() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 10),
                padding = 64,
                overlap = 56,
                initialIndex = 0,
                oldestIndex = 11,
                oldestRowHeight = 16,
                edgeFade = true,
                expectedLanding = ExpectedLanding.OldestEdgeClamp(maxClearanceDp = 36),
            ),
        )
    }

    /** Production's permanent 4dp top spacer above the oldest message clamps cleanly without blank history. */
    @Test
    fun oldestMessageWithProductionTopSpacerClampsWithoutBlankHistory() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 10),
                padding = 64,
                overlap = 56,
                initialIndex = 0,
                oldestIndex = 10,
                topSpacer = true,
                edgeFade = true,
                expectedLanding = ExpectedLanding.OldestEdgeClamp(maxClearanceDp = 36, expectTopSpacer = true),
            ),
        )
    }

    /** The oldest message itself has no older history, so the top fade is off and no blank history is invented. */
    @Test
    fun oldestMessageMentionHasNoFadeAndNoBlankHistory() {
        assertMentionTop(
            MentionFixture(
                target = Target(80, 10),
                padding = 64,
                overlap = 56,
                initialIndex = 0,
                oldestIndex = 10,
                edgeFade = true,
                expectedLanding = ExpectedLanding.ClearedTop(0),
            ),
        )
    }

    /** Notification and live-append landings stay at the physical top even while the transcript top fade is active. */
    @Test
    fun notificationAndLiveAppendLandAtPhysicalTopEvenWithActiveFade() {
        val actions = arrayOf<() -> Unit>({}, {}, {})
        composeRule.setContent { PolicyIndependenceFadeHarness(actions) }
        val listTop = nodeTop("policy-list")
        composeRule.runOnIdle { actions[0]() }
        composeRule.waitForIdle()
        assertEquals(
            "notification landing ignores mention fade clearance",
            listTop,
            nodeTop("policy-message-8"),
            1f,
        )
        composeRule.runOnIdle { actions[2]() }
        composeRule.waitForIdle()
        assertEquals(
            "mention jump clears the active top fade with the gap",
            listTop + 36f,
            nodeTop("policy-message-8"),
            1f,
        )
        composeRule.runOnIdle { actions[1]() }
        composeRule.waitForIdle()
        assertEquals(
            "live incoming append ignores mention fade clearance",
            listTop,
            nodeTop("policy-message-0"),
            1f,
        )
    }

    /** Returns the unclipped top edge in root dp for the tagged node. */
    private fun nodeTop(tag: String): Float =
        composeRule
            .onNodeWithTag(tag)
            .getUnclippedBoundsInRoot()
            .top.value

    /** Real reversed list with an active top fade wired to notification, live-append, and mention commands. */
    @Composable
    private fun PolicyIndependenceFadeHarness(actions: Array<() -> Unit>) {
        WhiteNoiseTheme {
            val density = LocalDensity.current
            val listState = rememberLazyListState()
            val viewport = remember(listState) { ConversationTimelineViewport(listState) }
            val coordinator =
                remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
            val scope = rememberCoroutineScope()
            SideEffect { viewport.onPaddingMeasured(basePx = 8, overlapPx = 56) }
            bindPolicyIndependenceActions(actions, scope, coordinator, viewport, density)
            Box(modifier = Modifier.fillMaxWidth().height(420.dp)) {
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .transcriptEdgeFade(listState, composerOverlap = 56.dp, geometry = viewport.edgeFade)
                            .testTag("policy-list"),
                    reverseLayout = true,
                    contentPadding = PaddingValues(bottom = 64.dp),
                ) {
                    items((0..30).toList(), key = { "message-$it" }) { index ->
                        val rowHeight = if (index == 0) 600.dp else 72.dp
                        Text(
                            "Message $index",
                            modifier = Modifier.fillMaxWidth().height(rowHeight).testTag("policy-message-$index"),
                        )
                    }
                }
            }
        }
    }

    /** Wires notification, live-append, and mention commands against the shared fade-enabled viewport. */
    private fun bindPolicyIndependenceActions(
        actions: Array<() -> Unit>,
        scope: kotlinx.coroutines.CoroutineScope,
        coordinator: ConversationScrollCoordinator,
        viewport: ConversationTimelineViewport,
        density: Density,
    ) {
        actions[0] = {
            scope.launch {
                coordinator.settleReadingStart(
                    targetMessageId = "message-8",
                    reason = ConversationScrollReason.NotificationTarget,
                    probe = ConversationReadingStartProbe({ 8 }, { viewport.readingStartLayout(it) }),
                    approach = ConversationReadingStartApproach.Instant,
                )
            }
        }
        actions[1] = {
            scope.launch {
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(ConversationIncomingAppendCandidate("message-0", "message-0")),
                    probeFor = {
                        ConversationReadingStartProbe(
                            resolveTargetIndex = { 0 },
                            readLayout = { viewport.readingStartLayout(it) },
                            traceSections = false,
                        )
                    },
                    resolveTailIndex = { 0 },
                    oversizedSeen = false,
                    onOversized = {},
                )
            }
        }
        actions[2] = {
            scope.launch {
                coordinator.jumpToMentionReadingStart(
                    targetMessageId = "message-8",
                    resolveTargetIndex = { 8 },
                    readLayout = { viewport.mentionReadingStartLayout(it, density) },
                )
            }
        }
    }

    /** More than fifty mixed rows separate the original reader from the true final mention. */
    private fun suspendedFixture(action: SuspendedMentionAction) =
        MentionFixture(
            target = Target(80, 0),
            initialIndex = 90,
            mixedRows = true,
            suspendedAction = action,
        )

    /** Runs the production mention command on a real reversed list and validates its readable natural landing. */
    @Suppress("LongMethod") // One real-list fixture shares measurement and the production command.
    private fun assertMentionTop(fixture: MentionFixture) {
        val target = fixture.target
        val viewportHeight = fixture.viewportHeight
        val padding = fixture.padding
        val overlap = fixture.overlap
        val initialIndex = fixture.initialIndex
        val restoreTail = fixture.restoreTail
        val reopenAfterLanding = fixture.reopenAfterLanding
        val oldestIndex = fixture.oldestIndex ?: (maxOf(target.index, initialIndex) + 12)
        val state = MentionHarnessState(target.height, fixture.productionGeometry)
        val targetIndex = target.index
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = fixture.dark) {
                val density = LocalDensity.current
                val effectiveDensity = Density(density.density, fixture.fontScale)
                CompositionLocalProvider(
                    LocalLayoutDirection provides fixture.layoutDirection,
                    LocalDensity provides effectiveDensity,
                ) {
                    val listState =
                        key(state.routeGeneration) {
                            rememberLazyListState(
                                initialFirstVisibleItemIndex = entryListIndex(state, initialIndex),
                                initialFirstVisibleItemScrollOffset =
                                    state.savedSnapshot?.firstVisibleItemScrollOffset ?: 0,
                            )
                        }
                    val fadeViewport = rememberMentionFadeViewport(listState, fixture, effectiveDensity)
                    val scope = rememberCoroutineScope()
                    val coordinator = rememberMentionCoordinator(listState, state)
                    state.activeCoordinator = coordinator
                    RecordTargetReadingEdges(
                        listState = listState,
                        overlap = overlap,
                        targetIndex = targetIndex,
                        state = state,
                        viewport = fadeViewport,
                        density = effectiveDensity,
                    )

                    fun anchor(): ConversationScrollAnchor {
                        val index = listState.firstVisibleItemIndex
                        val id = "message-${index - state.incomingCount - state.headerCount}"
                        return ConversationScrollAnchor(index, listState.firstVisibleItemScrollOffset, id, id)
                    }
                    LaunchedEffect(listState, coordinator) {
                        listState.interactionSource.interactions.collectConversationDragInteractions(
                            onStarted = { coordinator.onUserGestureStarted(anchor()) },
                            awaitScrollSettled = {
                                snapshotFlow { listState.isScrollInProgress }.filter { !it }.first()
                            },
                            onSettled = {
                                coordinator.onUserGestureSettled(
                                    anchor(),
                                    isNearBottom(
                                        listState,
                                        maxOf(targetIndex, initialIndex) + 13 + state.incomingCount,
                                    ),
                                )
                            },
                        )
                    }
                    LaunchedEffect(listState, coordinator) {
                        val restore = state.savedSnapshot ?: return@LaunchedEffect
                        coordinator.commitInitialAnchor(
                            targetMessageId = restore.anchorMessageIdHex,
                            reason = ConversationScrollReason.SavedRestore,
                            resultingMode =
                                ConversationScrollMode.ReadingHistory(
                                    restore.anchorMessageIdHex,
                                    restore.firstVisibleItemScrollOffset,
                                ),
                            targetIndex = restore.firstVisibleItemIndex,
                            pixelOffset = restore.firstVisibleItemScrollOffset,
                            captureLayout = {
                                ConversationInitialAnchorLayout(
                                    viewportHeight,
                                    listState.layoutInfo.visibleItemsInfo
                                        .firstOrNull {
                                            it.index == restore.firstVisibleItemIndex
                                        }?.size,
                                )
                            },
                        )
                    }
                    // Mirrors the screen's append follow, which moves only while the settled intent follows the tail.
                    LaunchedEffect(listState, coordinator, state.incomingCount) {
                        if (state.incomingCount > 0) {
                            coordinator.followTailIfAllowed(
                                resolveTailIndex = { 0 },
                                reason = ConversationScrollReason.NewMessage,
                            )
                        }
                    }
                    val nearBottom =
                        rememberConversationNearBottomState(
                            listState,
                            oldestIndex + 1 + state.incomingCount,
                        ).value
                    val fadeModifier = mentionFadeModifier(listState, overlap, fadeViewport)
                    Box(modifier = Modifier.fillMaxWidth().height(viewportHeight.dp)) {
                        LazyColumn(
                            state = listState,
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                                    .then(fadeModifier)
                                    .testTag("mention-list"),
                            reverseLayout = true,
                            verticalArrangement =
                                mentionFixtureArrangement(fixture.productionGeometry || fixture.edgeFade),
                            contentPadding = PaddingValues(bottom = padding.dp),
                        ) {
                            if (state.headerCount > 0) {
                                item(key = "structural-header") { Text("Local header", Modifier.height(32.dp)) }
                            }
                            items(
                                (-state.incomingCount..oldestIndex).toList(),
                                key = { "message-$it" },
                            ) { index ->
                                val height =
                                    mentionFixtureRowHeight(index, targetIndex, oldestIndex, fixture, state)
                                MentionFixtureRow(
                                    index = index,
                                    heightDp = height,
                                    senderGapDp = if (index == targetIndex) fixture.targetSenderGapDp else 0,
                                    viewport = fadeViewport,
                                )
                            }
                            if (fixture.topSpacer) {
                                item(key = "top-spacer") {
                                    Spacer(Modifier.fillMaxWidth().height(4.dp).testTag("top-spacer"))
                                }
                            }
                        }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    state.completed =
                                        coordinator.jumpToMentionReadingStart(
                                            targetMessageId = "message-$targetIndex",
                                            resolveTargetIndex = {
                                                targetIndex + state.incomingCount + state.headerCount
                                            },
                                            readLayout = { index ->
                                                mentionJumpLayout(
                                                    listState = listState,
                                                    overlap = overlap,
                                                    index = index,
                                                    state = state,
                                                    viewport = fadeViewport,
                                                    density = effectiveDensity,
                                                )
                                            },
                                            awaitLayout = {
                                                withFrameNanos { }
                                                state.awaitSuspendedLayout(fixture.suspendedAction)
                                            },
                                            onCompleted = {
                                                state.completionCount++
                                                coordinator.settleLandingAt(
                                                    anchor(),
                                                    conversationLandingAtNewestEdge(
                                                        atNaturalTail = !listState.canScrollBackward,
                                                        hasMoreAfter = false,
                                                    ),
                                                )
                                            },
                                        )
                                }
                            },
                            modifier = Modifier.graphicsLayer { alpha = state.captureOpacity }.testTag("mention-jump"),
                        ) {
                            Text("@")
                        }
                        if (restoreTail && !nearBottom) {
                            ConversationJumpToNewestButton(
                                unreadIncomingCount = 0,
                                onClick = {},
                                modifier = Modifier.offset(y = 48.dp).testTag("mention-tail"),
                            )
                        }
                        if (reopenAfterLanding) {
                            TextButton(
                                onClick = {
                                    state.savedSnapshot =
                                        conversationScrollSnapshotOnLeave(
                                            listState.firstVisibleItemIndex,
                                            listState.firstVisibleItemScrollOffset,
                                            coordinator.isFollowingTail,
                                            "message-$targetIndex",
                                            "message-$targetIndex",
                                        )
                                    state.routeGeneration++
                                },
                                modifier = Modifier.offset(y = 96.dp).testTag("mention-reopen"),
                            ) { Text("Reopen") }
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("mention-jump").performClick()
        applySuspendedMentionAction(fixture, state)
        composeRule.waitForIdle()
        if (fixture.suspendedAction == SuspendedMentionAction.Drag) {
            assertFalse(state.completed)
            assertEquals(0, state.completionCount)
            composeRule.onNodeWithTag("message-$targetIndex").assertDoesNotExist()
            return
        }
        assertSingleTravel(fixture, state)
        val messageTop = assertMentionLandingBounds(fixture, oldestIndex, state)
        assertMentionCompletionState(fixture, state)
        composeRule.runOnIdle { state.captureOpacity = 0f }
        composeRule.waitForIdle()
        captureMentionFixture(fixture)
        composeRule.runOnIdle { state.captureOpacity = 1f }
        assertMentionFollowUps(fixture, state, messageTop)
    }

    /** Remembers the scroll coordinator with the saved history mode when testing route recreation. */
    @Composable
    private fun rememberMentionCoordinator(
        listState: LazyListState,
        state: MentionHarnessState,
    ): ConversationScrollCoordinator =
        remember(listState) {
            ConversationScrollCoordinator(
                writer = LazyListConversationScrollWriter(listState, state.writeRecorder),
                initialMode =
                    state.savedSnapshot?.let {
                        ConversationScrollMode.ReadingHistory(
                            it.anchorMessageIdHex,
                            it.firstVisibleItemScrollOffset,
                        )
                    } ?: ConversationScrollMode.FollowingTail,
            )
        }

    /** Remembers and updates a real timeline viewport when the fixture enables transcript edge fade. */
    @Composable
    private fun rememberMentionFadeViewport(
        listState: LazyListState,
        fixture: MentionFixture,
        density: Density,
    ): ConversationTimelineViewport? {
        if (!fixture.edgeFade) return null
        val viewport = remember(listState) { ConversationTimelineViewport(listState) }
        SideEffect {
            val totalPx = with(density) { fixture.padding.dp.roundToPx() }
            val overlapPx = with(density) { fixture.overlap.dp.roundToPx() }
            viewport.onPaddingMeasured(totalPx - overlapPx, overlapPx)
        }
        return viewport
    }

    /** Attaches the production transcript edge fade modifier only for fade-enabled fixtures. */
    @Composable
    private fun mentionFadeModifier(
        listState: LazyListState,
        overlap: Int,
        viewport: ConversationTimelineViewport?,
    ): Modifier =
        if (viewport != null) {
            Modifier.transcriptEdgeFade(
                listState = listState,
                composerOverlap = overlap.dp,
                geometry = viewport.edgeFade,
            )
        } else {
            Modifier
        }

    /** Verifies completion flags, mode transitions, and suspended window index shifts. */
    private fun assertMentionCompletionState(
        fixture: MentionFixture,
        state: MentionHarnessState,
    ) {
        composeRule.runOnIdle {
            assertTrue(state.completed)
            assertEquals(1, state.completionCount)
            if (fixture.expectNoScrollWrites) {
                assertTrue(
                    "expected no scroll writes: ${state.writeRecorder.writes}",
                    state.writeRecorder.writes.isEmpty(),
                )
            }
            // A landing at the newest edge follows the tail like a drag that ends there, any other keeps its anchor.
            assertEquals(state.atNaturalTail, state.activeCoordinator?.isFollowingTail)
            assertEquals(!state.atNaturalTail, state.activeCoordinator?.mode is ConversationScrollMode.ReadingHistory)
        }
        if (fixture.suspendedAction == SuspendedMentionAction.Window) {
            assertEquals("initial target index", fixture.target.index, state.measuredIndices.first())
            // The suspended action adds one newer row and one structural header, each moving the target one index.
            assertEquals("a row and a header shift the target", fixture.target.index + 2, state.measuredIndices.last())
        }
    }

    /** One animated travel, after at most one bounded snap near a far target, and no measured correction. */
    private fun assertSingleTravel(
        fixture: MentionFixture,
        state: MentionHarnessState,
    ) {
        if (!state.productionGeometry || fixture.expectNoScrollWrites) return
        composeRule.runOnIdle {
            val writes = state.writeRecorder.writes
            assertEquals("one animated travel, last: $writes", true, writes.lastOrNull()?.animated)
            assertEquals("at most one preposition before it: $writes", writes.size - 1, writes.count { !it.animated })
            assertTrue("at most one preposition: $writes", writes.size <= 2)
            val edges = state.readingEdges.filterNotNull()
            assertTrue("the target was observed travelling: $edges", edges.isNotEmpty())
            val approachingFromOlder = fixture.initialIndex >= fixture.target.index
            if (approachingFromOlder) {
                assertTrue("the reading start never passes the top: $edges", edges.all { it <= 1 })
                assertEquals("the travel never reverses: $edges", edges.sorted(), edges)
            } else {
                assertTrue("the reading start never passes the top: $edges", edges.all { it >= -1 })
                assertEquals("the travel never reverses: $edges", edges.sortedDescending(), edges)
            }
            assertEquals("it ends at the reading top: $edges", 0, edges.last())
        }
    }

    /** Records every frame's reading edge of the target, so a passed-then-reversed landing is observable. */
    @Composable
    @Suppress("LongParameterList") // Real-list edge observer keeps fixture inputs explicit.
    private fun RecordTargetReadingEdges(
        listState: LazyListState,
        overlap: Int,
        targetIndex: Int,
        state: MentionHarnessState,
        viewport: ConversationTimelineViewport?,
        density: Density,
    ) {
        LaunchedEffect(listState) {
            snapshotFlow {
                val targetListIndex = targetIndex + state.incomingCount + state.headerCount
                val layout =
                    viewport?.readingLayoutInfo()
                        ?: conversationReadingLayoutInfo(listState.layoutInfo, overlap)
                val clearance =
                    viewport?.mentionReadingStartLayout(targetListIndex, density)?.topClearancePx ?: 0
                layout.visibleItemsInfo.firstOrNull { it.index == targetListIndex }?.let {
                    it.offset + it.size - (layout.viewportEndOffset - clearance)
                }
            }.collect { edge -> if (state.writeRecorder.writes.isNotEmpty()) state.readingEdges.add(edge) }
        }
    }

    /** Earlier fixtures and their baselines predate row spacing; production geometry opts in. */
    private fun mentionFixtureArrangement(productionGeometry: Boolean): Arrangement.Vertical =
        if (productionGeometry) CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT else Arrangement.Bottom

    /** Renders one timeline row, optionally with a measured leading sender-change gap like production TimelineRow. */
    @Composable
    private fun MentionFixtureRow(
        index: Int,
        heightDp: Int,
        senderGapDp: Int,
        viewport: ConversationTimelineViewport?,
    ) {
        if (senderGapDp > 0) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .measureConversationSenderGap(
                            measurements = viewport?.senderGapMeasurements,
                            key = "message-$index",
                            gap = senderGapDp.dp,
                        ).padding(top = senderGapDp.dp)
                        .testTag("message-$index"),
            ) {
                Text(
                    "Message $index",
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height((heightDp - senderGapDp).dp)
                            .testTag("message-$index-bubble"),
                )
            }
        } else {
            Text(
                "Message $index",
                color = MaterialTheme.colorScheme.onBackground,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(heightDp.dp)
                        .testTag("message-$index"),
            )
        }
    }

    /** Validates either the natural tail clamp, the oldest-edge clamp, or the reading top against composed bounds. */
    private fun assertMentionLandingBounds(
        fixture: MentionFixture,
        oldestIndex: Int,
        state: MentionHarnessState,
    ): Float {
        val listTop = nodeTop("mention-list")
        val messageTop = nodeTop("message-${fixture.target.index}")
        val bubbleTop =
            if (fixture.targetSenderGapDp > 0) {
                nodeTop("message-${fixture.target.index}-bubble")
            } else {
                messageTop
            }
        when (val expected = fixture.expectedLanding) {
            is ExpectedLanding.NaturalTail -> {
                assertTrue("expected natural tail landing", state.atNaturalTail)
                assertNaturalTailBounds(fixture, state, listTop, bubbleTop, expected.minFadeClearanceDp)
            }
            is ExpectedLanding.OldestEdgeClamp -> {
                assertFalse("oldest-edge clamp should not report natural tail", state.atNaturalTail)
                assertTrue("expected oldest-edge clamp", state.atOldestEdge)
                val oldestTag = if (expected.expectTopSpacer) "top-spacer" else "message-$oldestIndex"
                val oldestTop = nodeTop(oldestTag)
                assertEquals("no blank history above the oldest row", listTop, oldestTop, 1f)
                assertTrue(
                    "oldest-edge clamp stays within the requested clearance",
                    messageTop in (listTop - 1f)..(listTop + expected.maxClearanceDp + 1f),
                )
                assertEquals("top fade is inactive at the oldest edge", 0, state.activeTopFadePx)
            }
            is ExpectedLanding.ClearedTop -> {
                assertFalse("cleared-top landing should not stay at natural tail", state.atNaturalTail)
                assertEquals("top clearance matches policy", expected.clearanceDp, state.topClearancePx)
                assertEquals(listTop + expected.clearanceDp, messageTop, 1f)
            }
            null -> {
                if (state.atNaturalTail) {
                    assertNaturalTailBounds(fixture, state, listTop, messageTop, minFadeClearanceDp = 0)
                } else {
                    assertEquals(listTop, messageTop, 1f)
                }
            }
        }
        return messageTop
    }

    /** Verifies a natural-tail landing clears the header/fade, clears the composer, and adds no tail padding. */
    private fun assertNaturalTailBounds(
        fixture: MentionFixture,
        state: MentionHarnessState,
        listTop: Float,
        messageTop: Float,
        minFadeClearanceDp: Int,
    ) {
        val messageBottom =
            composeRule
                .onNodeWithTag("message-${fixture.target.index}")
                .getUnclippedBoundsInRoot()
                .bottom.value
        assertTrue(
            "the mention clears the header and active top fade",
            messageTop >= listTop + minFadeClearanceDp - 1f,
        )
        assertTrue(
            "the mention clears composer overlap",
            messageBottom <= listTop + fixture.viewportHeight - fixture.overlap + 1f,
        )
        val newestBottom =
            composeRule
                .onNodeWithTag("message-${-state.incomingCount}")
                .getUnclippedBoundsInRoot()
                .bottom.value
        assertEquals(
            "only normal padding and structural rows below the newest message",
            listTop + fixture.viewportHeight - fixture.padding - state.headerCount * 32,
            newestBottom,
            1f,
        )
    }

    /** Enters at the saved row, at the newest edge for a route reopened without a snapshot, else at the seed row. */
    private fun entryListIndex(
        state: MentionHarnessState,
        seedIndex: Int,
    ): Int = state.savedSnapshot?.firstVisibleItemIndex ?: if (state.routeGeneration > 0) 0 else seedIndex

    /** Captures only fixtures selected by the registered screenshot owner filters. */
    private fun captureMentionFixture(fixture: MentionFixture) {
        fixture.captureName?.let {
            composeRule.onNodeWithTag("mention-list").captureRoboImage("src/test/snapshots/$it.png")
        }
    }

    /** Resolves mixed-height rows independently of the real-list interaction harness. */
    private fun mentionFixtureRowHeight(
        index: Int,
        targetIndex: Int,
        oldestIndex: Int,
        fixture: MentionFixture,
        state: MentionHarnessState,
    ): Int =
        when {
            index == targetIndex -> state.targetHeight
            index == oldestIndex && fixture.oldestRowHeight != null -> fixture.oldestRowHeight
            fixture.mixedRows && index % 9 == 0 -> 480
            else -> 72
        }

    /** Records the resolved target index and captures the current measured reading viewport. */
    @Suppress("LongParameterList") // Supports both legacy non-fade fixtures and real viewport fade fixtures.
    private fun mentionJumpLayout(
        listState: LazyListState,
        overlap: Int,
        index: Int,
        state: MentionHarnessState,
        viewport: ConversationTimelineViewport?,
        density: Density,
    ): ConversationMentionJumpLayout {
        state.measuredIndices.add(index)
        if (viewport != null) {
            val layout =
                viewport.mentionReadingStartLayout(
                    index = index,
                    density = density,
                    cachedItemHeightPx = if (state.productionGeometry) null else state.targetHeight,
                )
            state.atNaturalTail = layout.isAtNaturalTail
            state.atOldestEdge = layout.isAtOldestEdge
            state.topClearancePx = layout.topClearancePx
            state.activeTopFadePx = layout.activeTopFadePx
            return layout
        }
        val layoutInfo = listState.layoutInfo
        val layout = conversationReadingLayoutInfo(layoutInfo, overlap)
        state.atNaturalTail = !listState.canScrollBackward
        state.atOldestEdge = !listState.canScrollForward
        state.topClearancePx = 0
        state.activeTopFadePx = 0
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
        return ConversationMentionJumpLayout(
            viewportEndOffsetPx = layout.viewportEndOffset,
            itemHeightPx = item?.size,
            // Production estimates an unseen row from the visible rows' median, never from the target itself.
            estimatedItemHeightPx =
                if (state.productionGeometry) {
                    ReplyNavigation.estimateItemHeightPx(layoutInfo.visibleItemsInfo.map { it.size })
                } else {
                    state.targetHeight
                },
            itemOffsetPx = item?.offset,
            viewportStartOffsetPx = layout.viewportStartOffset,
            isAtNaturalTail = state.atNaturalTail,
            itemSpacingPx = layout.mainAxisItemSpacing,
            hasOlderNeighbour = index + 1 < layoutInfo.totalItemsCount,
            isAtOldestEdge = state.atOldestEdge,
        )
    }

    /** Mutates the actual list while the command awaits a controlled layout continuation. */
    private fun applySuspendedMentionAction(
        fixture: MentionFixture,
        state: MentionHarnessState,
    ) {
        val action = fixture.suspendedAction ?: return
        composeRule.runOnIdle {
            assertTrue("Mention command must reach its controlled layout suspension", state.awaitingLayout)
            assertEquals(0, state.completionCount)
            assertFalse(state.layoutRelease.isCompleted)
        }
        when (action) {
            SuspendedMentionAction.Height -> composeRule.runOnIdle { state.targetHeight = 720 }
            SuspendedMentionAction.Window ->
                composeRule.runOnIdle {
                    state.incomingCount++
                    state.headerCount++
                }
            SuspendedMentionAction.RepeatedTap -> composeRule.onNodeWithTag("mention-jump").performClick()
            SuspendedMentionAction.Drag -> composeRule.onNodeWithTag("mention-list").performTouchInput { swipeDown() }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { state.layoutRelease.complete(Unit) }
    }

    /** Exercises reading-intent lifetime through incoming rows, gestures and route recreation. */
    private fun assertMentionFollowUps(
        fixture: MentionFixture,
        state: MentionHarnessState,
        landedTop: Float,
    ) {
        val target = fixture.target
        val targetIndex = target.index
        val following = state.activeCoordinator?.isFollowingTail == true
        if (fixture.incomingAfterLanding) {
            composeRule.runOnIdle { state.incomingCount++ }
            composeRule.waitForIdle()
            if (following) {
                assertIncomingRevealedAtTheTail(fixture, state)
            } else {
                val afterIncoming =
                    composeRule
                        .onNodeWithTag("message-$targetIndex")
                        .getUnclippedBoundsInRoot()
                        .top.value
                assertEquals(landedTop, afterIncoming, 1f)
            }
        }
        if (fixture.gestureAfterLanding) {
            composeRule.onNodeWithTag("mention-list").performTouchInput { swipeUp() }
            composeRule.waitForIdle()
            composeRule.runOnIdle { assertEquals(ConversationScrollMode.FollowingTail, state.activeCoordinator?.mode) }
        }
        if (fixture.reopenAfterLanding) {
            composeRule.onNodeWithTag("mention-reopen").performClick()
            composeRule.waitForIdle()
            // Resting at the newest edge saves no snapshot and reopens there, any other landing keeps its snapshot.
            if (following) assertNull(state.savedSnapshot) else assertNotNull(state.savedSnapshot)
            val reopenedTop =
                composeRule
                    .onNodeWithTag("message-$targetIndex")
                    .getUnclippedBoundsInRoot()
                    .top.value
            assertEquals(landedTop, reopenedTop, 1f)
        }
        if (fixture.restoreTail) {
            // A reader at the real tail needs no return control, a reader parked away from it keeps one.
            val returnControl = composeRule.onNodeWithTag("mention-tail")
            if (following) returnControl.assertDoesNotExist() else returnControl.assertExists()
        }
    }

    /** One arrival after a natural-tail landing is followed into the clear viewport above the composer. */
    private fun assertIncomingRevealedAtTheTail(
        fixture: MentionFixture,
        state: MentionHarnessState,
    ) {
        val listTop =
            composeRule
                .onNodeWithTag("mention-list")
                .getUnclippedBoundsInRoot()
                .top.value
        val arrivalBottom =
            composeRule
                .onNodeWithTag("message-${-state.incomingCount}")
                .getUnclippedBoundsInRoot()
                .bottom.value
        assertEquals(
            "the arrival rests above the composer with only the normal padding below it",
            listTop + fixture.viewportHeight - fixture.padding - state.headerCount * 32,
            arrivalBottom,
            1f,
        )
    }

    /** Layout and navigation variants share the same production list/command boundary. */
    private data class MentionFixture(
        val target: Target,
        val viewportHeight: Int = 420,
        val padding: Int = 12,
        val overlap: Int = 0,
        val rtl: Boolean = false,
        val dark: Boolean = false,
        val fontScale: Float = 1f,
        val captureName: String? = null,
        val initialIndex: Int = 0,
        val mixedRows: Boolean = false,
        val restoreTail: Boolean = false,
        val incomingAfterLanding: Boolean = false,
        val gestureAfterLanding: Boolean = false,
        val reopenAfterLanding: Boolean = false,
        val suspendedAction: SuspendedMentionAction? = null,
        val productionGeometry: Boolean = false,
        val edgeFade: Boolean = false,
        val oldestIndex: Int? = null,
        val oldestRowHeight: Int? = null,
        val topSpacer: Boolean = false,
        val targetSenderGapDp: Int = 0,
        val expectedLanding: ExpectedLanding? = null,
        val expectNoScrollWrites: Boolean = false,
    ) {
        val layoutDirection: LayoutDirection
            get() = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    }

    /** Independent landing expectation so boundary checks never branch circularly on observed state. */
    private sealed interface ExpectedLanding {
        data class NaturalTail(
            val minFadeClearanceDp: Int = 0,
        ) : ExpectedLanding

        data class OldestEdgeClamp(
            val maxClearanceDp: Int,
            val expectTopSpacer: Boolean = false,
        ) : ExpectedLanding

        data class ClearedTop(
            val clearanceDp: Int,
        ) : ExpectedLanding
    }

    /** Mutable controls belong to this one test's composition and never escape to the app. */
    private class MentionHarnessState(
        initialHeight: Int,
        val productionGeometry: Boolean,
    ) {
        /** Holds exactly one layout continuation when a mutation or cancellation case requests it. */
        suspend fun awaitSuspendedLayout(action: SuspendedMentionAction?) {
            if (action != null && !suspensionUsed) {
                suspensionUsed = true
                awaitingLayout = true
                layoutRelease.await()
            }
        }

        var targetHeight by mutableIntStateOf(initialHeight)
        var headerCount by mutableIntStateOf(0)
        var awaitingLayout = false
        var suspensionUsed = false
        var completionCount = 0
        val measuredIndices = mutableListOf<Int>()
        val layoutRelease = CompletableDeferred<Unit>()
        var captureOpacity by mutableFloatStateOf(1f)
        var atNaturalTail = false
        var atOldestEdge = false
        var topClearancePx = 0
        var activeTopFadePx = 0
        var completed = false
        var incomingCount by mutableIntStateOf(0)
        var routeGeneration by mutableIntStateOf(0)
        var savedSnapshot: ConversationScrollSnapshot? = null
        var activeCoordinator: ConversationScrollCoordinator? = null
        val writeRecorder = WriteRecorder()

        /** The target's reading edge minus the clear viewport end per observed frame; null while not laid out. */
        val readingEdges = mutableListOf<Int?>()
    }

    /** Records the writes the production command sends through the sole list writer. */
    private class WriteRecorder : ConversationScrollEvidenceSink {
        val writes = mutableListOf<ConversationScrollWriteEvidence>()

        override fun onViewport(snapshot: ConversationViewportEvidence) = Unit

        override fun onWrite(write: ConversationScrollWriteEvidence) {
            writes += write
        }
    }

    private enum class SuspendedMentionAction { Height, Window, RepeatedTap, Drag }

    private data class Target(
        val height: Int,
        val index: Int = 8,
    )
}
