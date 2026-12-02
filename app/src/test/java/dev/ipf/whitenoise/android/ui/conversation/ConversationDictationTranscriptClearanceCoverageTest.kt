package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.navigation.ConversationDictationControlOwner
import dev.ipf.whitenoise.android.ui.navigation.FloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.navigation.FloatingDictationLayout
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationDictationTranscriptClearanceCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val capsuleHeight = mutableIntStateOf(0)
    private val panelHeight = mutableIntStateOf(0)
    private val inlineControl = mutableStateOf(false)
    private val currentRoute = mutableStateOf(true)
    private val routeCanPresentSend = mutableStateOf(true)
    private val sendRevision = mutableIntStateOf(0)
    private val list = LazyListState()
    private val viewport = ConversationTimelineViewport(list)
    private val scrollCoordinator = ConversationScrollCoordinator(LazyListConversationScrollWriter(list))
    private val viewportRestorationOwner =
        ConversationViewportRestorationOwner(scrollCoordinator, ConversationPostInitialReanchorGate())
    private var capsuleTaps = 0

    @Test
    fun newestRowClearsTheCapsuleWhileTheListAndComposerKeepTheirBounds() {
        mount()
        val rest = bounds(NEWEST)
        val paint = bounds(LIST)
        val composer = bounds(COMPOSER)

        capsuleHeight.intValue = 48
        assertNewestClearsCapsule()
        assertEquals(paint, bounds(LIST))
        assertEquals(composer, bounds(COMPOSER))

        panelHeight.intValue = 250
        assertNewestClearsCapsule()
        capsuleHeight.intValue = 112
        assertNewestClearsCapsule()
        assertEquals(112f, bounds(CAPSULE).height)

        inlineControl.value = true
        assertEquals(bounds(COMPOSER).top - 8f, bounds(NEWEST).bottom, 0.5f)
        capsuleHeight.intValue = 0
        panelHeight.intValue = 0
        assertEquals(rest, bounds(NEWEST))
    }

    @Test
    fun dragsBesideTheCapsuleStillReachTheTimeline() {
        capsuleHeight.intValue = 48
        panelHeight.intValue = 220
        mount()
        assertNewestClearsCapsule()
        composeRule.onNodeWithTag(CAPSULE).performTouchInput { click() }
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInWindow
        val capsule = bounds(CAPSULE)
        val beside = Offset(bounds(LIST).left + 20f - root.left, capsule.center.y - root.top)
        composeRule.onRoot().performTouchInput { swipe(beside, beside + Offset(0f, 90f), durationMillis = 300) }
        composeRule.runOnIdle {
            assertEquals(1, capsuleTaps)
            assertTrue(list.canScrollBackward)
        }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h360dp-mdpi")
    fun tallCapsuleDoesNotConsumeTheWholeShortViewport() {
        capsuleHeight.intValue = 240
        panelHeight.intValue = 100
        mount()
        val visibleHeight =
            composeRule.runOnIdle {
                val info = list.layoutInfo
                info.viewportSize.height - info.beforeContentPadding
            }
        assertEquals(48, visibleHeight)
        assertTrue(bounds(NEWEST).height >= 48f)
    }

    @Test
    fun outgoingRouteKeepsItsTailPositionUntilItIsCurrentAgain() {
        capsuleHeight.intValue = 48
        mount()
        assertNewestClearsCapsule()
        val floating = bounds(NEWEST)

        currentRoute.value = false
        capsuleHeight.intValue = 0
        assertEquals(floating, bounds(NEWEST))

        currentRoute.value = true
        assertEquals(bounds(COMPOSER).top - 8f, bounds(NEWEST).bottom, 0.5f)
    }

    @Test
    @Config(qualifiers = "en-w360dp-h780dp-450dpi")
    fun floatingPaddingPreservesTheSendProjectionAtFractionalDensity() {
        capsuleHeight.intValue = 51
        viewport.enabled = true
        mount()
        composeRule.runOnIdle {
            assertEquals(392, list.layoutInfo.beforeContentPadding)
            val projection = checkNotNull(viewport.composerSendProjection(emptyList(), null))
            assertEquals(203f, projection.consumedHeight, 0f)
        }
    }

    @Test
    fun reopeningTheDictationChatKeepsClearanceUntilTheControlIsInline() {
        val handoff = MeasuredControlHandoff(ConversationDictationControlOwner.Persistent, morphSurface = true)
        capsuleHeight.intValue = 48
        mount(handoff = handoff)
        assertNewestClearsCapsule()

        composeRule.runOnIdle {
            handoff.prepare(ConversationDictationControlOwner.Composer, allowed = true)
            inlineControl.value = true
            assertTrue(handoff.active)
        }
        assertNewestClearsCapsule()

        composeRule.runOnIdle { handoff.finish() }
        assertEquals(bounds(COMPOSER).top - 8f, bounds(NEWEST).bottom, 0.5f)
    }

    @Test
    fun acceptedDictationClearsTheCapsuleOnItsFirstMeasure() {
        capsuleHeight.intValue = 48
        panelHeight.intValue = 220
        mount()
        assertNewestClearsCapsule()

        publishAcceptedSend()
        assertNewestClearsCapsule()
        composeRule.runOnIdle {
            val newest =
                list.layoutInfo.visibleItemsInfo
                    .first { it.index == 0 }
                    .key
            assertEquals("-1", newest)
            assertEquals(0, list.firstVisibleItemScrollOffset)
        }
    }

    @Test
    fun acceptedDictationReplacesAPreviousNewestReadingLanding() {
        capsuleHeight.intValue = 48
        panelHeight.intValue = 220
        mount()
        landOnUnreadRow(0)
        publishAcceptedSend()
        assertNewestClearsCapsule()
        composeRule.runOnIdle {
            assertTrue(scrollCoordinator.isFollowingTail)
            assertFalse(viewportRestorationOwner.canReplacePlacedReadingStart("0", atPreviousNewestEdge = true))
            assertEquals(0, list.firstVisibleItemScrollOffset)
        }
    }

    @Test
    fun acceptedDictationReplacesAClampedLandingOnAnEarlierUnreadRow() {
        capsuleHeight.intValue = 48
        mount()
        landOnUnreadRow(1)
        composeRule.runOnIdle {
            assertFalse(viewportRestorationOwner.canReplacePlacedReadingStart("0"))
            assertTrue(viewportRestorationOwner.canReplacePlacedReadingStart("0", atPreviousNewestEdge = true))
        }

        publishAcceptedSend()
        assertNewestClearsCapsule()
        composeRule.runOnIdle { assertTrue(scrollCoordinator.isFollowingTail) }
    }

    @Test
    fun pendingAppendIsKeptUntilTheRouteAndCapsuleCanPresentIt() {
        routeCanPresentSend.value = false
        mount()
        landOnUnreadRow(1)
        publishAcceptedSend()
        composeRule.runOnIdle {
            assertEquals(1, list.firstVisibleItemIndex)
            routeCanPresentSend.value = true
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle {
            assertEquals(1, list.firstVisibleItemIndex)
            capsuleHeight.intValue = 48
        }
        // Let the shell measure the new capsule and compose its clearance into the list.
        composeRule.mainClock.autoAdvance = true
        assertNewestClearsCapsule()
        composeRule.runOnIdle {
            val first =
                list.layoutInfo.visibleItemsInfo
                    .first { it.index == list.firstVisibleItemIndex }
                    .key
            assertEquals("-1", first)
            assertTrue(scrollCoordinator.isFollowingTail)
        }
    }

    private fun landOnUnreadRow(index: Int) {
        val messageId = index.toString()
        val previous =
            ConversationScrollAnchor(listIndex = index, pixelOffset = 0, itemId = messageId, messageId = messageId)
        composeRule.runOnIdle {
            scrollCoordinator.settleReadingAt(previous)
            viewportRestorationOwner.adoptIncomingReadingStart(
                ConversationIncomingAppendOutcome.RevealedReadingStart(
                    anchor = previous,
                    probe = ConversationReadingStartProbe({ index }, { viewport.readingStartLayout(it) }),
                    placement = ConversationReadingStartPlacement(index, 0),
                ),
            )
            assertFalse(scrollCoordinator.isFollowingTail)
            assertTrue(viewportRestorationOwner.canReplacePlacedReadingStart(messageId))
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals(0, list.firstVisibleItemScrollOffset)
        }
    }

    @Test
    fun pendingAppendDoesNotTakeOverAReaderOwnedHistoryPosition() {
        capsuleHeight.intValue = 48
        mount()
        composeRule.runOnIdle {
            scrollCoordinator.settleReadingAt(ConversationScrollAnchor(0, 0, "0", "0"))
        }

        publishAcceptedSend()
        composeRule.runOnIdle {
            assertFalse(scrollCoordinator.isFollowingTail)
            val first =
                list.layoutInfo.visibleItemsInfo
                    .first { it.index == list.firstVisibleItemIndex }
                    .key
            assertEquals("0", first)
        }
    }

    @Test
    fun newestRowWithFloatingDictationLight() = captureTail("light")

    @Test
    fun newestRowWithFloatingDictationAmoledLargeRtl() = captureTail("amoled_large_rtl", largeRtl = true)

    private fun publishAcceptedSend() {
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            sendRevision.intValue = 1
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
    }

    private fun captureTail(
        variant: String,
        largeRtl: Boolean = false,
    ) {
        capsuleHeight.intValue = if (largeRtl) 88 else 48
        panelHeight.intValue = if (largeRtl) 220 else 0
        mount(largeRtl)
        assertNewestClearsCapsule()
        val filename = "conversation_dictation_transcript_clearance_$variant.png"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$filename")
    }

    private fun assertNewestClearsCapsule() {
        val newest = bounds(NEWEST)
        val capsule = bounds(CAPSULE)
        assertTrue("The newest row $newest must clear the capsule $capsule", newest.bottom <= capsule.top)
        composeRule.runOnIdle { assertFalse(list.canScrollBackward) }
    }

    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow

    private fun mount(
        largeRtl: Boolean = false,
        handoff: MeasuredControlHandoff? = null,
    ) {
        val anchor = FloatingDictationAnchor()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = largeRtl, amoled = largeRtl, fontScale = if (largeRtl) 2f else 1f) {
                CompositionLocalProvider(
                    LocalFloatingDictationAnchor provides anchor,
                    LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    FloatingDictationLayout(
                        anchor = anchor,
                        content = {
                            CompositionLocalProvider(LocalControlHandoffEndpointCurrent provides currentRoute.value) {
                                Transcript()
                            }
                        },
                        control = {
                            if (capsuleHeight.intValue > 0) {
                                Surface(
                                    modifier =
                                        Modifier
                                            .size(160.dp, capsuleHeight.intValue.dp)
                                            .testTag(CAPSULE)
                                            .clickable { capsuleTaps++ },
                                    shape = RoundedCornerShape(24.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text("Dictating", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        },
                        inlineControl = inlineControl.value,
                        controlMotion = handoff,
                    )
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Transcript() {
        WhiteNoiseScaffold(
            topBar = { Spacer(Modifier.fillMaxWidth().height(56.dp)) },
            bottomBar = { TestComposer() },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { padding ->
            val overlap = viewport.overlayPadding(LocalDensity.current, enabled = true)
            Box(Modifier.fillMaxSize().padding(conversationUnderlayScaffoldPadding(padding, overlap))) {
                TestTranscriptList(overlap)
            }
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun TestComposer() {
        val anchor = LocalFloatingDictationAnchor.current
        val composerSlot = remember { Any() }
        Column(Modifier.onSizeChanged { viewport.onBottomChromeMeasured(it.height) }) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(72.dp)
                    .testTag(COMPOSER)
                    .onSizeChanged { viewport.onComposerMeasured(it.height, it.height) }
                    .floatingDictationAnchor(),
            ) {
                Text(
                    "Message",
                    Modifier.align(Alignment.TopStart).padding(12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(160.dp, 48.dp)
                        .onPlaced { anchor?.reportComposerControls(composerSlot, it.boundsInWindow()) },
                )
            }
            Spacer(Modifier.fillMaxWidth().height(panelHeight.intValue.dp))
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun TestTranscriptList(overlap: Dp) {
        val revision = sendRevision.intValue
        val latest = -revision
        val tailPadding = rememberConversationFloatingTailPadding()
        val entrance =
            rememberConversationTailEntrance(
                latestItemId = latest.toString(),
                lastFollowedLatestId = "0",
                previousIsNewestButOne = latest == -1,
                followingTail = true,
                initialTimelineAnchored = true,
                motionEnabled = true,
                tailReached = { list.firstVisibleItemIndex == 0 },
            )
        RequestAcceptedSendTailOnFirstMeasure(
            coordinator = scrollCoordinator,
            timeline =
                remember(latest) {
                    (19 downTo latest).map { index ->
                        localTimelineMessage(timelineAppMessage(index.toString())).copy(
                            presentationId = index.toString(),
                            status = if (index < 0) MessageStatus.Pending else MessageStatus.Received,
                        )
                    }
                },
            routeCanPresentSend = routeCanPresentSend.value,
            tailIndex = 0,
            replacesPlacedReadingStart = { previousTail ->
                viewportRestorationOwner.canReplacePlacedReadingStart(
                    previousTail.record.messageIdHex,
                    atPreviousNewestEdge = viewport.restsAtPreviousNewest(previousTail.presentationId),
                )
            },
        )
        LazyColumn(
            state = list,
            modifier =
                Modifier
                    .fillMaxSize()
                    .testTag(LIST)
                    .measureConversationTimelinePadding(
                        viewport,
                        CONVERSATION_TIMELINE_TAIL_GAP,
                        overlap,
                        timelinePublication = emptyList(),
                        floatingTailPadding = tailPadding,
                    ).onGloballyPositioned(viewport::onPaintViewportMeasured),
            reverseLayout = true,
            contentPadding =
                remember(overlap, tailPadding) {
                    conversationTimelineContentPadding(overlap, tailPadding)
                },
        ) {
            items((latest..19).toList(), key = { it.toString() }) { index ->
                TranscriptRow(index, latest, entrance)
            }
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun TranscriptRow(
        index: Int,
        latest: Int,
        entrance: ConversationTailEntrance,
    ) {
        Box(
            Modifier
                .timelineReadingExposure(viewport)
                .conversationTailEntranceMotion(entrance, index.toString())
                .testTag(if (index == latest) NEWEST else "row-$index")
                .fillMaxWidth()
                .height(80.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Surface(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Text(
                    if (index == latest) "Newest message" else "Earlier message $index",
                    Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }

    private companion object {
        const val NEWEST = "newest"
        const val LIST = "timeline"
        const val CAPSULE = "capsule"
        const val COMPOSER = "composer"
    }
}
