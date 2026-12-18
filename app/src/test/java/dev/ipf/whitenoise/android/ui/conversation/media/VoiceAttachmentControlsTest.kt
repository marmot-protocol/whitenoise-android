package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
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
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class VoiceAttachmentControlsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun speedPillCyclesSpeedWhileClipIsActive() {
        var cycles = 0
        render(isPlaying = true, playbackSpeed = 1.5f, onCycleSpeed = { cycles++ })
        composeRule.onNodeWithContentDescription("Playback speed 1.5×").assertIsDisplayed().performClick()
        assertEquals(1, cycles)
    }

    /** A clip that is neither playing nor paused shows no speed action at all. */
    @Test
    fun speedPillIsHiddenWithoutActivePlayback() {
        render(isPlaying = false, playbackSpeed = null)
        composeRule.onAllNodesWithContentDescription("Playback speed", substring = true).assertCountEquals(0)
    }

    @Test
    fun trackTapSeeksToTheTappedFraction() {
        val fractions = mutableListOf<Float>()
        render(isPlaying = true, playbackSpeed = 1f, onSeek = { fractions += it })
        composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
            down(Offset(width * 0.75f, centerY))
            up()
        }
        assertTrue("expected a seek near 0.75, got $fractions", fractions.isNotEmpty())
        assertEquals(0.75f, fractions.last(), 0.05f)
    }

    @Test
    fun trackDragScrubsToTheReleasePoint() {
        val fractions = mutableListOf<Float>()
        render(isPlaying = true, playbackSpeed = 1f, onSeek = { fractions += it })
        composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.5f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
            up()
        }
        assertTrue("expected several scrub samples, got $fractions", fractions.size >= 3)
        assertTrue(fractions.zipWithNext().all { (previous, next) -> next >= previous })
        assertEquals(0.9f, fractions.last(), 0.05f)
    }

    @Test
    fun voiceSpeedLabelSnapsToPresets() {
        assertEquals("1×", voiceSpeedLabel(1f))
        assertEquals("1×", voiceSpeedLabel(1.2f))
        assertEquals("1.5×", voiceSpeedLabel(1.5f))
        assertEquals("2×", voiceSpeedLabel(2f))
    }

    @Test
    fun aDownloadingClipOffersCancelAndKeepsItsBytesOnTheRing() {
        var cancels = 0
        renderTransfer(
            TileTransfer(
                AttachmentTransferState.Downloading,
                NativeAttachmentProgress(
                    AttachmentTransferStateFfi.DOWNLOADING,
                    1u,
                    2_000_000uL,
                    4_000_000uL,
                    null,
                    "body",
                ),
                AttachmentCancellationState.None,
                suppressed = false,
                onCancel = { cancels++ },
            ),
        )
        val bytes = "\u20682.0 MB\u2069 of \u20684.0 MB\u2069"
        composeRule.onNodeWithContentDescription(bytes).assertHasClickAction().assertWidthIsAtLeast(48.dp)
        composeRule.onAllNodesWithContentDescription("Play", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("MB", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("0:00").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(bytes).performClick()
        assertEquals(1, cancels)
    }

    @Test
    fun aCancelledClipOffersDownloadAgain() {
        var retries = 0
        renderTransfer(
            TileTransfer(
                AttachmentTransferState.Cancelled,
                null,
                AttachmentCancellationState.None,
                suppressed = true,
                onCancel = {},
            ),
            onRetry = { retries++ },
        )
        composeRule.onAllNodesWithText("Download cancelled", substring = true).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Download cancelled", substring = true).performClick()
        assertEquals(1, retries)
    }

    private fun renderTransfer(
        transfer: TileTransfer,
        onRetry: () -> Unit = {},
    ) {
        composeRule.setThemed {
            VoiceAttachmentContent(
                loading = true,
                failed = false,
                startDownload = true,
                localFileAvailable = false,
                isPlaying = false,
                isPaused = false,
                activePositionMs = 0,
                activeDurationMs = 0,
                totalDurationMs = 0,
                progressFraction = 0f,
                outgoing = false,
                onLongPress = {},
                onActionClick = {},
                transfer = transfer,
                onRetryTransfer = onRetry,
            )
        }
        composeRule.waitForIdle()
    }

    /** Composes the production voice row with the given playback fixture. */
    private fun render(
        isPlaying: Boolean,
        playbackSpeed: Float?,
        onSeek: ((Float) -> Unit)? = null,
        onCycleSpeed: () -> Unit = {},
    ) {
        composeRule.setThemed {
            VoiceAttachmentContent(
                loading = false,
                failed = false,
                startDownload = true,
                localFileAvailable = true,
                isPlaying = isPlaying,
                isPaused = false,
                activePositionMs = 3_000,
                activeDurationMs = 12_000,
                totalDurationMs = 12_000,
                progressFraction = 0.25f,
                outgoing = false,
                onLongPress = {},
                onActionClick = {},
                playbackSpeed = playbackSpeed,
                onSeek = onSeek,
                onCycleSpeed = onCycleSpeed,
            )
        }
        composeRule.waitForIdle()
    }

    /** Standard scale preserves the single-row layout in LTR and RTL with >=48 dp seek target and uncut text. */
    @Test
    fun standardScalePreservesSingleRowWithVisibleSeekTimeAndSpeedInLtrAndRtl() {
        assertControlsGeometryMatrix(
            fontScale = 1f,
            directions = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl),
            playingStates = listOf(true, false),
            expectSingleRow = true,
        )
    }

    /** Standard 360 dp viewport at 200% font scale keeps every control visible, non-overlapping, and uncut. */
    @Test
    fun standardLargeFontKeepsControlsVisibleUncutAndSeekableInLtrAndRtl() {
        assertControlsGeometryMatrix(
            fontScale = 2f,
            directions = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl),
            playingStates = listOf(true, false),
            expectSingleRow = false,
        )
    }

    /** Narrow 320 dp viewport at 100% font scale keeps single-row controls visible, uncut, and >=48 dp seekable. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun narrowStandardScaleKeepsControlsVisibleUncutAndSeekableInLtrAndRtl() {
        assertControlsGeometryMatrix(
            fontScale = 1f,
            directions = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl),
            playingStates = listOf(true, false),
            expectSingleRow = true,
        )
    }

    /** Narrow 320 dp viewport at 200% font scale keeps controls visible, non-overlapping, and uncut. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun narrowLargeFontKeepsControlsVisibleUncutAndSeekableInLtrAndRtl() {
        assertControlsGeometryMatrix(
            fontScale = 2f,
            directions = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl),
            playingStates = listOf(true, false),
            expectSingleRow = false,
        )
    }

    /** Production group and 1:1 bubble widths keep >=48 dp seek targets at 100%, in-app, and system font scales. */
    @Test
    @Suppress("LongMethod")
    fun constrainedGroupBubbleWidthsKeepSeekTargetAcrossShippedAndSystemScales() {
        val cases =
            listOf(
                ConstrainedScaleCase(220.dp, appFontScale = 1f, systemFontScale = 1f, expectSingleRow = true),
                ConstrainedScaleCase(236.dp, appFontScale = 1f, systemFontScale = 1f, expectSingleRow = true),
                ConstrainedScaleCase(256.dp, appFontScale = 1f, systemFontScale = 1f, expectSingleRow = true),
                ConstrainedScaleCase(220.dp, appFontScale = 1.15f, systemFontScale = 1f),
                ConstrainedScaleCase(220.dp, appFontScale = 1.3f, systemFontScale = 1f),
                ConstrainedScaleCase(236.dp, appFontScale = 1.15f, systemFontScale = 1f),
                ConstrainedScaleCase(236.dp, appFontScale = 1.3f, systemFontScale = 1f),
                ConstrainedScaleCase(180.dp, appFontScale = 1f, systemFontScale = 1f),
                ConstrainedScaleCase(220.dp, appFontScale = 1f, systemFontScale = 2f),
            )
        var currentCase by mutableStateOf(cases.first())
        var currentDirection by mutableStateOf(LayoutDirection.Ltr)
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            val scaledDensity = Density(baseDensity.density, fontScale = currentCase.systemFontScale)
            CompositionLocalProvider(
                LocalDensity provides scaledDensity,
                LocalLayoutDirection provides currentDirection,
            ) {
                WhiteNoiseTheme(fontScale = currentCase.appFontScale) {
                    Box(modifier = Modifier.width(currentCase.outerWidth)) {
                        VoiceAttachmentContent(
                            loading = false,
                            failed = false,
                            startDownload = true,
                            localFileAvailable = true,
                            isPlaying = true,
                            isPaused = false,
                            activePositionMs = 0,
                            activeDurationMs = LONG_CLIP_DURATION_MS,
                            totalDurationMs = LONG_CLIP_DURATION_MS,
                            progressFraction = 0.2f,
                            outgoing = false,
                            onLongPress = {},
                            onActionClick = {},
                            playbackSpeed = 1.5f,
                            onSeek = {},
                        )
                    }
                }
            }
        }
        for (testCase in cases) {
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                composeRule.runOnIdle {
                    currentCase = testCase
                    currentDirection = direction
                }
                composeRule.waitForIdle()
                assertCurrentControlsGeometry(
                    fontScale = testCase.appFontScale * testCase.systemFontScale,
                    direction = direction,
                    isPlaying = true,
                    expectSingleRow = testCase.expectSingleRow,
                )
            }
        }
    }

    @Test
    fun twoRowVoiceCardKeepsCompactHeightAndRowOneSpeedAtLargeFont() {
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 1.3f) {
                Box(modifier = Modifier.width(220.dp)) {
                    VoiceAttachmentContent(
                        loading = false,
                        failed = false,
                        startDownload = true,
                        localFileAvailable = true,
                        isPlaying = true,
                        isPaused = false,
                        activePositionMs = 0,
                        activeDurationMs = 12_000,
                        totalDurationMs = 12_000,
                        progressFraction = 0.25f,
                        outgoing = false,
                        onLongPress = {},
                        onActionClick = {},
                        playbackSpeed = 1f,
                        onSeek = {},
                    )
                }
            }
        }
        val cardBounds = composeRule.onNodeWithTag(VOICE_CARD_TAG).getBoundsInRoot()
        val actionRect =
            composeRule.onNodeWithContentDescription("Pause voice message").fetchSemanticsNode().boundsInRoot
        val timeRect = composeRule.onNodeWithTag(VOICE_TIME_TEXT_TAG).fetchSemanticsNode().boundsInRoot
        val speedRect = composeRule.onNodeWithTag(VOICE_SPEED_PILL_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("Expected two-row mode with time below action", timeRect.top >= actionRect.bottom - 0.5f)
        assertTrue("Expected speed pill on row 1 alongside action", speedRect.top < actionRect.bottom)
        val cardHeight = cardBounds.bottom - cardBounds.top
        assertTrue(
            "Two-row card height must stay compact without a second 48 dp control row (was $cardHeight)",
            cardHeight <= 84.dp,
        )
    }

    /** Card height stays constant across download, ready, paused, playing, and digit changes at 200% font RTL. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    @Suppress("LongMethod")
    fun cardHeightStaysConstantAcrossLifecyclePhasesAtLargeFontRtl() {
        var loading by mutableStateOf(true)
        var localAvailable by mutableStateOf(false)
        var isPlaying by mutableStateOf(false)
        var isPaused by mutableStateOf(false)
        var activePosMs by mutableStateOf(0)
        var activeDurMs by mutableStateOf(0)
        var totalDurMs by mutableStateOf(0)
        var speed by mutableStateOf<Float?>(null)

        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    VoiceAttachmentContent(
                        loading = loading,
                        failed = false,
                        startDownload = true,
                        localFileAvailable = localAvailable,
                        isPlaying = isPlaying,
                        isPaused = isPaused,
                        activePositionMs = activePosMs,
                        activeDurationMs = activeDurMs,
                        totalDurationMs = totalDurMs,
                        progressFraction = if (activeDurMs > 0) activePosMs.toFloat() / activeDurMs else 0f,
                        outgoing = false,
                        onLongPress = {},
                        onActionClick = {},
                        playbackSpeed = speed,
                        onSeek = if (isPlaying || isPaused) ({}) else null,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val downloadingHeight = currentCardHeightPx()

        composeRule.runOnIdle {
            loading = false
            localAvailable = true
            totalDurMs = LONG_CLIP_DURATION_MS
        }
        composeRule.waitForIdle()
        val readyHeight = currentCardHeightPx()

        composeRule.runOnIdle {
            isPlaying = true
            activePosMs = 0
            activeDurMs = LONG_CLIP_DURATION_MS
            speed = 1f
        }
        composeRule.waitForIdle()
        val playingStartHeight = currentCardHeightPx()

        composeRule.runOnIdle {
            isPlaying = false
            isPaused = true
            activePosMs = LONG_CLIP_DURATION_MS
            speed = 1.5f
        }
        composeRule.waitForIdle()
        val pausedEndHeight = currentCardHeightPx()

        assertEquals(downloadingHeight, readyHeight, 0.5f)
        assertEquals(downloadingHeight, playingStartHeight, 0.5f)
        assertEquals(downloadingHeight, pausedEndHeight, 0.5f)
    }

    private fun currentCardHeightPx(): Float =
        composeRule
            .onNodeWithTag(VOICE_CARD_TAG)
            .fetchSemanticsNode()
            .boundsInRoot
            .height

    /** Tap, drag, and TalkBack SetProgress work against the visible seek track at 200% font in LTR and RTL. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    @Suppress("LongMethod")
    fun largeFontSeekTrackHandlesTapDragAndAccessibilityAdjustmentInLtrAndRtl() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        val seeks = mutableListOf<Float>()
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    VoiceAttachmentContent(
                        loading = false,
                        failed = false,
                        startDownload = true,
                        localFileAvailable = true,
                        isPlaying = true,
                        isPaused = false,
                        activePositionMs = 0,
                        activeDurationMs = LONG_CLIP_DURATION_MS,
                        totalDurationMs = LONG_CLIP_DURATION_MS,
                        progressFraction = 0.25f,
                        outgoing = false,
                        onLongPress = {},
                        onActionClick = {},
                        playbackSpeed = 1.5f,
                        onSeek = { seeks += it },
                    )
                }
            }
        }
        for (currentDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            composeRule.runOnIdle { direction = currentDirection }
            composeRule.waitForIdle()
            seeks.clear()

            // Tap near the logical 75% mark (right in LTR, left in RTL).
            val targetXFraction = if (currentDirection == LayoutDirection.Rtl) 0.25f else 0.75f
            composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
                down(Offset(width * targetXFraction, centerY))
                up()
            }
            assertEquals("tap seek in $currentDirection", 0.75f, seeks.last(), 0.08f)

            // Drag forward from 20% to 85% in reading direction.
            seeks.clear()
            val startX = if (currentDirection == LayoutDirection.Rtl) 0.8f else 0.2f
            val midX = 0.5f
            val endX = if (currentDirection == LayoutDirection.Rtl) 0.15f else 0.85f
            composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG).performTouchInput {
                down(Offset(width * startX, centerY))
                moveTo(Offset(width * midX, centerY))
                moveTo(Offset(width * endX, centerY))
                up()
            }
            assertTrue("expected scrub samples in $currentDirection, got $seeks", seeks.size >= 3)
            assertTrue(
                "expected monotonic forward scrub in $currentDirection, got $seeks",
                seeks.zipWithNext().all { (a, b) -> b >= a },
            )
            assertEquals("drag end in $currentDirection", 0.85f, seeks.last(), 0.08f)

            // TalkBack SetProgress adjustment action.
            seeks.clear()
            composeRule
                .onNodeWithTag(VOICE_SEEK_TRACK_TAG)
                .performSemanticsAction(SemanticsActions.SetProgress) { action ->
                    assertTrue(action(0.6f))
                }
            assertEquals("a11y SetProgress in $currentDirection", 0.6f, seeks.single(), 0.01f)
        }
    }

    private fun assertControlsGeometryMatrix(
        fontScale: Float,
        directions: List<LayoutDirection>,
        playingStates: List<Boolean>,
        expectSingleRow: Boolean,
    ) {
        var currentDirection by mutableStateOf(directions.first())
        var currentPlaying by mutableStateOf(playingStates.first())
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = fontScale) {
                CompositionLocalProvider(LocalLayoutDirection provides currentDirection) {
                    VoiceAttachmentContent(
                        loading = false,
                        failed = false,
                        startDownload = true,
                        localFileAvailable = true,
                        isPlaying = currentPlaying,
                        isPaused = !currentPlaying,
                        activePositionMs = 0,
                        activeDurationMs = LONG_CLIP_DURATION_MS,
                        totalDurationMs = LONG_CLIP_DURATION_MS,
                        progressFraction = 0.2f,
                        outgoing = false,
                        onLongPress = {},
                        onActionClick = {},
                        playbackSpeed = 1.5f,
                        onSeek = {},
                    )
                }
            }
        }
        for (direction in directions) {
            for (playing in playingStates) {
                composeRule.runOnIdle {
                    currentDirection = direction
                    currentPlaying = playing
                }
                composeRule.waitForIdle()
                assertCurrentControlsGeometry(fontScale, direction, playing, expectSingleRow)
            }
        }
    }

    @Suppress("LongMethod")
    private fun assertCurrentControlsGeometry(
        fontScale: Float,
        direction: LayoutDirection,
        isPlaying: Boolean,
        expectSingleRow: Boolean,
    ) {
        val cardRect = composeRule.onNodeWithTag(VOICE_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val actionLabel = if (isPlaying) "Pause voice message" else "Play voice message"
        val actionRect = composeRule.onNodeWithContentDescription(actionLabel).fetchSemanticsNode().boundsInRoot
        val seekNode = composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG)
        val seekRect = seekNode.fetchSemanticsNode().boundsInRoot
        val seekDp = seekNode.getBoundsInRoot()
        val timeNode = composeRule.onNodeWithTag(VOICE_TIME_TEXT_TAG)
        val timeRect = timeNode.fetchSemanticsNode().boundsInRoot
        val speedNode = composeRule.onNodeWithTag(VOICE_SPEED_PILL_TAG)
        val speedRect = speedNode.fetchSemanticsNode().boundsInRoot

        assertTrue(
            "seek width >= 48dp (was ${seekDp.right - seekDp.left}; " +
                "scale=$fontScale dir=$direction card=${cardRect.width} " +
                "action=${actionRect.width} time=${timeRect.width} speed=${speedRect.width})",
            seekDp.right - seekDp.left >= 48.dp,
        )
        assertTrue("seek height >= 48dp (was ${seekDp.bottom - seekDp.top})", seekDp.bottom - seekDp.top >= 48.dp)

        val controls = listOf("action" to actionRect, "seek" to seekRect, "time" to timeRect, "speed" to speedRect)
        for ((name, rect) in controls) {
            assertTrue("$name must be non-empty: $rect", rect.width > 0f && rect.height > 0f)
            assertTrue(
                "$name ($rect) must stay inside card ($cardRect)",
                rect.left >= cardRect.left - 0.5f &&
                    rect.top >= cardRect.top - 0.5f &&
                    rect.right <= cardRect.right + 0.5f &&
                    rect.bottom <= cardRect.bottom + 0.5f,
            )
        }
        for (i in controls.indices) {
            for (j in i + 1 until controls.size) {
                val (aName, aRect) = controls[i]
                val (bName, bRect) = controls[j]
                assertFalse(
                    "$aName ($aRect) overlaps $bName ($bRect) at scale=$fontScale dir=$direction",
                    rectsOverlap(aRect, bRect),
                )
            }
        }
        assertTrue(
            "Expected speed ($speedRect) on row 1 alongside action ($actionRect)",
            speedRect.top < actionRect.bottom && speedRect.bottom > actionRect.top,
        )
        if (expectSingleRow) {
            assertTrue(
                "Expected single row: time ($timeRect) vertically aligned with action ($actionRect)",
                timeRect.top < actionRect.bottom && timeRect.bottom > actionRect.top,
            )
        }
        assertTextNotOverflowed(
            timeNode.fetchSemanticsNode(),
            "time label at scale=$fontScale dir=$direction",
            assertLtrReadingOrder = true,
        )
        assertTextNotOverflowed(
            composeRule
                .onNode(
                    SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult).and(hasText("1.5×")),
                    useUnmergedTree = true,
                ).fetchSemanticsNode(),
            "speed label at scale=$fontScale dir=$direction",
            assertLtrReadingOrder = true,
        )
    }

    private fun assertTextNotOverflowed(
        node: SemanticsNode,
        label: String,
        assertLtrReadingOrder: Boolean = false,
    ) {
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        assertTrue("$label must expose GetTextLayoutResult", action != null && action(results))
        val layout = results.single()
        assertFalse("$label overflowed height", layout.didOverflowHeight)
        assertFalse("$label is ellipsized", layout.isLineEllipsized(0))
        assertEquals("$label must stay on one line", 1, layout.lineCount)
        val renderedWidth = layout.getLineRight(0) - layout.getLineLeft(0)
        assertTrue(
            "$label line width ($renderedWidth) must fit node (${layout.size.width}) " +
                "and slot (${layout.layoutInput.constraints.maxWidth})",
            renderedWidth <= layout.size.width + 0.5f &&
                renderedWidth <= layout.layoutInput.constraints.maxWidth + 0.5f,
        )
        if (assertLtrReadingOrder && layout.layoutInput.text.length >= 2) {
            val startX = layout.getHorizontalPosition(0, usePrimaryDirection = true)
            val endX = layout.getHorizontalPosition(layout.layoutInput.text.length - 1, usePrimaryDirection = true)
            assertTrue("$label must flow left-to-right ($startX < $endX)", startX < endX)
        }
    }

    private fun rectsOverlap(
        a: Rect,
        b: Rect,
    ): Boolean =
        a.left < b.right - 0.5f &&
            a.right > b.left + 0.5f &&
            a.top < b.bottom - 0.5f &&
            a.bottom > b.top + 0.5f

    private fun hasText(expected: String): SemanticsMatcher =
        SemanticsMatcher("text == $expected") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == expected } == true
        }

    private data class ConstrainedScaleCase(
        val outerWidth: Dp,
        val appFontScale: Float,
        val systemFontScale: Float,
        val expectSingleRow: Boolean = false,
    )

    private companion object {
        const val LONG_CLIP_DURATION_MS = 3_599_000
    }
}
