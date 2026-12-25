package dev.ipf.whitenoise.android.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.FullyDrawnReporter
import androidx.activity.FullyDrawnReporterOwner
import androidx.activity.compose.LocalFullyDrawnReporterOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.repositoryFile
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.NotificationAskMoment
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.common.StartupLoadingScreen
import dev.ipf.whitenoise.android.ui.common.WarmResumeUsefulSurface
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.mainShellReportDrawnReady
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineViewport
import dev.ipf.whitenoise.android.ui.conversation.GroupSystemRow
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberComposerAgentChrome
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.media.ThumbnailDecodeRequest
import dev.ipf.whitenoise.android.ui.conversation.media.aspectRatioFromDim
import dev.ipf.whitenoise.android.ui.conversation.membershipVisibleDraw
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaGridContentType
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTile
import dev.ipf.whitenoise.android.ui.medialibrary.sharedMediaGridContentType
import dev.ipf.whitenoise.android.ui.navigation.NotificationRoutePlaceholderSurface
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.graphics.Color as AndroidColor

/**
 * End-to-end behavioral and structural coverage for Compose hot-path jank fixes (#5401):
 * keystroke isolation in [ComposerBar], off-snapshot placement tracking in [GroupSystemRow] and
 * [membershipVisibleDraw], opaque scaffold edge-fade backdrops, bucketed video/pending tile decodes
 * with grid content types, and off-main startup persistence with [WarmResumeUsefulSurface] drawn reporting.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ComposeHotPathJankCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    /** Typing updates the recipient check and Send without recomposing the attachment accessory. */
    @Test
    fun composerBarKeystrokesKeepOuterChromeFlatWhileUpdatingSend() {
        var outerAccessoryCompositions = 0
        val sent = mutableListOf<String>()
        val attachmentSlot: @Composable () -> Unit = {
            SideEffect { outerAccessoryCompositions += 1 }
            Text("Staged")
        }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                val textState = rememberComposerTextState("jank-5401", TextFieldValue(""))
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { text, onAccepted ->
                        sent += text
                        onAccepted()
                    },
                    textState = textState,
                    attachmentContent = attachmentSlot,
                    agentRecipientPreview = { draft ->
                        ComposerAgentRecipientPreview(draft, listOf(draft)) { true }
                    },
                )
            }
        }
        composeRule.waitForIdle()
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performTextInput("h")
        composeRule.waitForIdle()
        val afterFirstChar = outerAccessoryCompositions

        editor.performTextInput("e")
        composeRule.waitForIdle()
        editor.performTextInput("l")
        composeRule.waitForIdle()
        editor.performTextInput("l")
        composeRule.waitForIdle()
        editor.performTextInput("o")
        composeRule.waitForIdle()

        assertEquals(
            "Mid-draft keystrokes must not recompose outer composer chrome",
            afterFirstChar,
            outerAccessoryCompositions,
        )
        composeRule.onNodeWithContentDescription(app.getString(R.string.send)).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("hello"), sent)

        val composerSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerBar.kt")
        assertFalse(
            "ComposerBar must not read textState.valueState at top-level composition",
            "val textFieldValue by textState.valueState" in composerSource,
        )
        assertTrue(
            "ComposerBar must observe agent model checks in a dedicated restart scope",
            "ComposerModelSendObserver(" in composerSource,
        )
    }

    /** Blocked agent model gate disables Send on frame 1 without a 1-frame flash or keystroke recompositions. */
    @Test
    fun composerModelGateBlockedDraftDisablesSendOnFirstFrameAndStaysFlatOnTyping() {
        var outerAccessoryCompositions = 0
        val held = AgentModelHeldSend()
        val composerOwner = Any()
        val attachmentSlot: @Composable () -> Unit = {
            SideEffect { outerAccessoryCompositions += 1 }
            Text("Staged")
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                val textState = rememberComposerTextState("jank-5401-gate", TextFieldValue("hi"))
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, onAccepted -> onAccepted() },
                    textState = textState,
                    attachmentContent = attachmentSlot,
                    agentModelGate = { outgoing ->
                        ComposerModelSendCheck(outgoing, allowed = false, held, composerOwner, { null }, { null })
                    },
                    agentRecipientPreview = { draft ->
                        ComposerAgentRecipientPreview(draft, listOf(draft)) { true }
                    },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithContentDescription(app.getString(R.string.send)).assertIsNotEnabled()

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        val baseline = outerAccessoryCompositions
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performTextInput(" there")
        composeRule.waitForIdle()
        assertEquals(
            "Blocked-gate typing must not recompose outer composer chrome",
            baseline,
            outerAccessoryCompositions,
        )
        composeRule.onNodeWithContentDescription(app.getString(R.string.send)).assertIsNotEnabled()
    }

    /** Production rememberComposerAgentChrome keeps its model gate stable and ComposerBar flat while typing. */
    @Test
    fun productionAgentModelGateTypingDoesNotRecomposeComposerBar() {
        val appState = WhiteNoiseAppState(app)
        val group = StateRecords.groupRecord(groupIdHex = "bb".repeat(32), nostrGroupIdHex = "cc".repeat(32))
        val controller = ConversationController(appState = appState, initialGroup = group)
        val agentTarget = AgentRequestTarget("row-1", "a".repeat(64), isSession = true)
        controller.retainedAgentRequestProgress().beginModelChange(
            AgentModelChange(agentTarget, "sess-1", "m2", "tok-1"),
        )
        var hostCompositions = 0
        var outerAccessoryCompositions = 0
        var latestGate: ComposerModelGate? = null
        val attachmentSlot: @Composable () -> Unit = {
            SideEffect { outerAccessoryCompositions += 1 }
            Text("Staged")
        }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                hostCompositions += 1
                val textState = rememberComposerTextState("jank-5401-prod-gate", TextFieldValue(""))
                val chrome =
                    rememberComposerAgentChrome(controller, null, textState, false, { { true } }) {}
                latestGate = chrome.modelGate
                Column {
                    chrome.status()
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, onAccepted -> onAccepted() },
                        textState = textState,
                        attachmentContent = attachmentSlot,
                        agentModelGate = chrome.modelGate,
                        agentRecipientPreview = chrome.recipientPreview,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val editor = composeRule.onNode(hasSetTextAction())
        editor.performTextInput("h")
        composeRule.waitForIdle()
        val gateAfterFirst = requireNotNull(latestGate)
        val hostAfterFirst = hostCompositions
        val accessoryAfterFirst = outerAccessoryCompositions

        listOf("e", "l", "l", "o").forEach { ch ->
            editor.performTextInput(ch)
            composeRule.waitForIdle()
        }
        assertEquals("Typing must not recompose rememberComposerAgentChrome host", hostAfterFirst, hostCompositions)
        assertTrue(
            "Production modelGate callback identity must stay stable across keystrokes",
            latestGate === gateAfterFirst,
        )
        assertEquals(
            "Production modelGate typing must keep ComposerBar flat",
            accessoryAfterFirst,
            outerAccessoryCompositions,
        )
    }

    /** Scrolling GroupSystemRow triggers zero recompositions while preserving live bounds on long-press. */
    @Test
    fun groupSystemRowScrollPlacementTriggersZeroRecompositionsAndPreservesActionBounds() {
        val scrollY = mutableIntStateOf(20)
        val mounted = mutableStateOf(true)
        var reactionCompositions = 0
        var openedSummary: String? = null
        var openedBounds: IntRect? = null
        val appState = WhiteNoiseAppState(app)
        val (record, event) = groupSystemRowFixture()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize()) {
                    if (mounted.value) {
                        Box(Modifier.width(360.dp).offset { IntOffset(0, scrollY.intValue) }) {
                            GroupSystemRow(
                                record = record,
                                appState = appState,
                                groupSystem = event,
                                onOpenActions = { summary, bounds ->
                                    openedSummary = summary
                                    openedBounds = bounds
                                },
                                reactionContent = { SideEffect { reactionCompositions += 1 } },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val baseline = reactionCompositions

        repeat(8) { step ->
            composeRule.runOnIdle { scrollY.intValue = 30 + step * 15 }
            composeRule.waitForIdle()
        }
        assertEquals("Scrolling must not recompose GroupSystemRow", baseline, reactionCompositions)

        composeRule.onNodeWithText("Alice", substring = true).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertNotNull("Long-press must deliver summary text", openedSummary)
        assertNotNull("Long-press must deliver live window bounds", openedBounds)
        assertTrue(
            "Reported bounds must reflect the scrolled vertical position (was $openedBounds)",
            requireNotNull(openedBounds).top >= 100,
        )
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()

        val source = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/GroupSystemRow.kt")
        assertFalse("GroupSystemRow must not store summaryBounds in snapshot state", "var summaryBounds by" in source)
        assertTrue("GroupSystemRow must guard coordinate reads with isAttached", "takeIf { it.isAttached }" in source)
    }

    /** Moving a row across the reading band fires visible-draw telemetry without recomposing the row. */
    @Test
    fun membershipVisibleDrawTracksVisibilityWithoutRecomposingOnScroll() {
        val scrollY = mutableIntStateOf(300)
        var rowCompositions = 0
        var visibleDraws = 0
        lateinit var rootView: View
        composeRule.setContent {
            rootView = LocalView.current
            WhiteNoiseTheme(darkTheme = false) {
                val listState = rememberLazyListState()
                val viewport = remember(listState) { ConversationTimelineViewport(listState) }
                Box(
                    Modifier
                        .size(300.dp, 200.dp)
                        .onGloballyPositioned(viewport::onPaintViewportMeasured),
                ) {
                    LazyColumn(state = listState, modifier = Modifier.matchParentSize()) {}
                    Box(
                        Modifier
                            .offset { IntOffset(0, scrollY.intValue) }
                            .size(200.dp, 40.dp)
                            .membershipVisibleDraw(viewport) { visibleDraws += 1 }
                            .testTag("membership-row"),
                    ) {
                        SideEffect { rowCompositions += 1 }
                        Text("Member joined")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        drawRootView(rootView)
        val baseline = rowCompositions
        assertEquals("Off-band row must not report visible draw", 0, visibleDraws)

        composeRule.runOnIdle { scrollY.intValue = 40 }
        composeRule.waitForIdle()
        drawRootView(rootView)
        assertEquals("Entering reading band must report visible draw once", 1, visibleDraws)
        assertEquals("Entering reading band must not recompose the row", baseline, rowCompositions)

        repeat(5) { step ->
            composeRule.runOnIdle { scrollY.intValue = 50 + step * 10 }
            composeRule.waitForIdle()
            drawRootView(rootView)
        }
        assertEquals("Continued scrolling must not recompose the row", baseline, rowCompositions)
        assertEquals("Continued draws must not re-fire one-shot visible draw", 1, visibleDraws)

        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/MembershipVisibleDraw.kt")
        assertFalse("MembershipVisibleDraw must not use mutableStateOf", "mutableStateOf" in source)
    }

    /** Uncovering a stationary row via reading-band resize invalidates draw and fires visible draw once. */
    @Test
    fun membershipVisibleDrawInvalidatesWhenReadingBandUncoversStationaryRow() {
        var visibleDraws = 0
        var rowPlacements = 0
        lateinit var rootView: View
        lateinit var viewport: ConversationTimelineViewport
        composeRule.setContent {
            rootView = LocalView.current
            WhiteNoiseTheme(darkTheme = false) {
                val listState = rememberLazyListState()
                viewport =
                    remember(listState) {
                        ConversationTimelineViewport(listState).apply { onPaddingMeasured(basePx = 0, overlapPx = 110) }
                    }
                Box(Modifier.size(300.dp, 200.dp).onGloballyPositioned(viewport::onPaintViewportMeasured)) {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        contentPadding = PaddingValues(bottom = 110.dp),
                        modifier = Modifier.matchParentSize(),
                    ) {}
                    Box(
                        Modifier
                            .offset(y = 120.dp)
                            .size(200.dp, 40.dp)
                            .onGloballyPositioned { rowPlacements += 1 }
                            .membershipVisibleDraw(viewport) { visibleDraws += 1 },
                    ) { Text("Stationary member row") }
                }
            }
        }
        composeRule.waitForIdle()
        drawRootView(rootView)
        val placementsBeforeResize = rowPlacements
        assertEquals("Row covered by bottom overlap must not report visible draw", 0, visibleDraws)

        composeRule.runOnIdle { viewport.onPaddingMeasured(basePx = 0, overlapPx = 0) }
        composeRule.waitForIdle()
        drawRootView(rootView)
        assertEquals("Stationary row must not require repositioning", placementsBeforeResize, rowPlacements)
        assertEquals("Reading-band uncover must fire visible draw once without repositioning", 1, visibleDraws)
        drawRootView(rootView)
        assertEquals("Subsequent draws must not re-fire visible draw", 1, visibleDraws)
    }

    /**
     * Shared scroll containers default to masked fades (no ambient scaffold backdrop leakage over nested dark
     * surfaces), while verified full-screen hosts explicitly pass their matching opaque surface backdrop.
     */
    @Test
    fun sharedScrollContainersDefaultToMaskedFadeAndExplicitHostsPassBackdrop() {
        lateinit var rootView: View
        composeRule.setContent {
            rootView = LocalView.current
            WhiteNoiseTheme(darkTheme = false) {
                WhiteNoiseScaffold(containerColor = Color.White) {
                    Column(Modifier.size(200.dp).background(Color.Black)) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .testTag("masked.black.viewport")
                                .fadingVerticalScroll(rememberScrollState()),
                        ) {
                            repeat(20) { Box(Modifier.fillMaxWidth().height(40.dp).background(Color.Green)) }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val bounds = composeRule.onNodeWithTag("masked.black.viewport").fetchSemanticsNode().boundsInRoot
        val edgePixel = sampleRootPixel(composeRule, rootView, bounds.center.x.toInt(), (bounds.bottom - 3f).toInt())
        val (red, green, blue) =
            Triple(
                AndroidColor.red(edgePixel) / 255f,
                AndroidColor.green(edgePixel) / 255f,
                AndroidColor.blue(edgePixel) / 255f,
            )
        assertTrue(
            "Bottom edge over Color.Black must fade toward black, not paint white (r=$red, g=$green, b=$blue)",
            red < 0.1f && blue < 0.1f && green < 0.5f,
        )
        val containers =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseScrollContainers.kt")
        assertEquals(3, Regex("""backdrop:\s*\(\(\)\s*->\s*Color\)\?\s*=\s*null""").findAll(containers).count())
        assertFalse(
            "ScrollEdgeFade must not expose an ambient CompositionLocal backdrop",
            "LocalScrollEdgeFadeBackdrop" in
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/ScrollEdgeFade.kt"),
        )
        listOf(
            "src/main/java/dev/ipf/whitenoise/android/ui/settings/SettingsLayout.kt",
            "src/main/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedMediaTileGrid.kt",
            "src/main/java/dev/ipf/whitenoise/android/ui/medialibrary/MonthSectionedColumn.kt",
            "src/main/java/dev/ipf/whitenoise/android/ui/group/GroupDetailsOverview.kt",
            "src/main/java/dev/ipf/whitenoise/android/ui/group/GroupDetailsMembersPage.kt",
        ).forEach { path ->
            assertTrue(
                "$path must explicitly pass rememberSurfaceContainerLowBackdrop()",
                "rememberSurfaceContainerLowBackdrop()" in appModuleSource(path),
            )
        }
        assertTrue(
            "GlobalAttachmentBrowser must explicitly pass rememberThemeBackdrop()",
            "backdrop = rememberThemeBackdrop()" in
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/GlobalAttachmentBrowser.kt"),
        )
    }

    /** Video/pending grid tiles decode at bucketed tile sizes and SharedMediaTileGrid emits distinct content types. */
    @Test
    fun videoAndPendingTilesUseBucketedDecodeSizesAndDistinctGridContentTypes() {
        val ratio16x9 = aspectRatioFromDim("1920x1080")
        val tileRequest = ThumbnailDecodeRequest(ratio16x9)
        tileRequest.onSizeChanged(IntSize(100, 100))
        assertTrue(
            "100px square grid tile must decode well below 1280px (got ${tileRequest.maxEdgePx})",
            tileRequest.maxEdgePx in 128 until MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
        )
        val largeBubbleRequest = ThumbnailDecodeRequest(ratio16x9)
        largeBubbleRequest.onSizeChanged(IntSize(900, 506))
        assertTrue(
            "Large bubble decode must stay crisp above small grid buckets (got ${largeBubbleRequest.maxEdgePx})",
            largeBubbleRequest.maxEdgePx >= 1024,
        )

        val photoTile = sharedMediaTileFixture(messageIdHex = "m1", isVideo = false)
        val videoTile = photoTile.copy(messageIdHex = "m2", isVideo = true)
        assertEquals(SharedMediaGridContentType.PhotoTile, sharedMediaGridContentType(photoTile))
        assertEquals(SharedMediaGridContentType.VideoTile, sharedMediaGridContentType(videoTile))
        assertNotEquals(SharedMediaGridContentType.MonthHeader, sharedMediaGridContentType(photoTile))
        assertNotEquals(SharedMediaGridContentType.MonthHeader, sharedMediaGridContentType(videoTile))

        val videoPoster =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedVideoPoster.kt")
        val mediaPending =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaPending.kt")
        val tileGrid =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedMediaTileGrid.kt")
        assertTrue("probeVideoPoster must accept maxEdgePx", "maxEdgePx: Int" in videoPoster)
        assertTrue("MediaPending must use ThumbnailDecodeRequest", "ThumbnailDecodeRequest(" in mediaPending)
        assertFalse(
            "MediaPending must not hardcode THUMBNAIL_MAX_EDGE_PX for still decodes",
            "decodeChatAttachmentStill(bytes, MediaPipeline.THUMBNAIL_MAX_EDGE_PX)" in mediaPending,
        )
        assertTrue(
            "MediaPending must retain an existing preview bitmap when a larger re-decode returns null",
            "if (decoded != null)" in mediaPending.functionBody("rememberPendingVisualPreview"),
        )
        assertTrue(
            "SharedMediaTileGrid must set contentType on headers and tiles",
            "contentType = SharedMediaGridContentType.MonthHeader" in tileGrid &&
                "contentType = ::sharedMediaGridContentType" in tileGrid,
        )
    }

    /** Startup flags avoid blocking Main, drawn reporting fires once, and baseline profiles scroll chats. */
    @Test
    fun startupPersistenceReportDrawnAndBaselineProfileAreWired() {
        val delegate = app.getSharedPreferences("hot_path_jank_5401_test", Context.MODE_PRIVATE)
        delegate.edit().clear().apply()
        val spyPrefs = CommitTrackingSharedPreferences(delegate)
        val moment = NotificationAskMoment(spyPrefs)
        moment.noteReady()
        assertEquals("NotificationAskMoment.noteReady must never call blocking commit()", 0, spyPrefs.commitCalls)
        assertEquals(
            "NotificationAskMoment.noteReady must persist asynchronously with apply()",
            1,
            spyPrefs.applyCalls,
        )
        assertTrue(
            "FIRST_READY_SEEN_KEY must be immediately visible in SharedPreferences",
            delegate.getBoolean(NotificationAskMoment.FIRST_READY_SEEN_KEY, false),
        )

        val appStateSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        listOf("markDefaultNotificationsEnableAttempted", "markDisappearingTooltipShown").forEach { fn ->
            val body = appStateSource.functionBody(fn)
            assertFalse("$fn must not call synchronous commit()", ".commit()" in body)
            assertTrue("$fn must persist with apply()", ".apply()" in body)
        }

        val baselineProfile =
            repositoryFile("benchmark/src/main/java/dev/ipf/whitenoise/android/benchmark/BaselineProfileGenerator.kt")
                .readText()
                .functionBody("generateCriticalUserJourneys")
        assertTrue(
            "BaselineProfileGenerator.generateCriticalUserJourneys must exercise scrollChatList()",
            "scrollChatList()" in baselineProfile,
        )
    }

    /** WarmResumeUsefulSurface reports drawn only once its predicate holds and tolerates a missing owner. */
    @Test
    fun warmResumeUsefulSurfaceReportsDrawnOnlyWhenPredicateHolds() {
        var fullyDrawnReports = 0
        val reporter = FullyDrawnReporter(executor = { it.run() }, reportFullyDrawn = { fullyDrawnReports += 1 })
        val owner =
            object : FullyDrawnReporterOwner {
                override val fullyDrawnReporter: FullyDrawnReporter = reporter
            }
        val ready = mutableStateOf(false)
        val predicateReady = mutableStateOf(false)
        val provideOwner = mutableStateOf(true)
        composeRule.setContent {
            val body: @Composable () -> Unit = {
                WhiteNoiseTheme(darkTheme = false) {
                    if (!ready.value) {
                        StartupLoadingScreen()
                    } else {
                        WarmResumeUsefulSurface(reportDrawnReady = { predicateReady.value }) { Text("Usable surface") }
                    }
                }
            }
            if (provideOwner.value) {
                CompositionLocalProvider(LocalFullyDrawnReporterOwner provides owner, content = body)
            } else {
                body()
            }
        }
        composeRule.waitForIdle()
        assertEquals("Loading screen must not report fully drawn", 0, fullyDrawnReports)

        composeRule.runOnIdle { ready.value = true }
        composeRule.waitForIdle()
        assertEquals("Held predicate must prevent premature drawn report", 0, fullyDrawnReports)

        composeRule.runOnIdle { predicateReady.value = true }
        composeRule.waitForIdle()
        assertEquals("First usable surface must report fully drawn once predicate turns true", 1, fullyDrawnReports)

        composeRule.runOnIdle { provideOwner.value = false }
        composeRule.waitForIdle()
        assertEquals("Missing FullyDrawnReporterOwner must remain a safe no-op", 1, fullyDrawnReports)
    }

    /** Notification cold start with a delayed preload holds ReportDrawn until the destination becomes usable. */
    @Test
    fun notificationColdStartDelaysReportDrawnUntilPreloadCompletes() {
        var fullyDrawnReports = 0
        val reporter = FullyDrawnReporter(executor = { it.run() }, reportFullyDrawn = { fullyDrawnReports += 1 })
        val owner =
            object : FullyDrawnReporterOwner {
                override val fullyDrawnReporter: FullyDrawnReporter = reporter
            }
        val inboundRoutePending = mutableStateOf(true)
        val notificationRouteOwnsShell = mutableStateOf(true)
        val notificationDestinationCommitted = mutableStateOf(false)
        val notificationFirstFramePending = mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalFullyDrawnReporterOwner provides owner) {
                WhiteNoiseTheme(darkTheme = false) {
                    WarmResumeUsefulSurface(
                        reportDrawnReady = {
                            mainShellReportDrawnReady(
                                inboundRoutePending = inboundRoutePending.value,
                                notificationRouteOwnsShell = notificationRouteOwnsShell.value,
                                notificationDestinationCommitted = notificationDestinationCommitted.value,
                                notificationFirstFramePending = notificationFirstFramePending.value,
                                visibleShareRequest = false,
                            )
                        },
                    ) {
                        if (inboundRoutePending.value || notificationFirstFramePending.value) {
                            NotificationRoutePlaceholderSurface()
                        } else {
                            Text("Conversation destination")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals("Blank notification preload placeholder must not report fully drawn", 0, fullyDrawnReports)

        composeRule.runOnIdle { inboundRoutePending.value = false }
        composeRule.waitForIdle()
        assertEquals("Pending conversation first-frame gate must keep holding fully drawn", 0, fullyDrawnReports)

        composeRule.runOnIdle {
            notificationDestinationCommitted.value = true
            notificationFirstFramePending.value = false
        }
        composeRule.waitForIdle()
        assertEquals(
            "Committed notification destination must report drawn even while notificationRouteOwnsShell stays true",
            1,
            fullyDrawnReports,
        )

        val appSource = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/WhiteNoiseApp.kt")
        assertTrue(
            "WhiteNoiseApp must gate MainShell's WarmResumeUsefulSurface on notificationFirstFrame.isReportDrawnReady",
            "notificationFirstFrame.isReportDrawnReady(" in appSource,
        )
    }

    /** Drives a real Android View draw traversal so draw modifiers execute after layout invalidation. */
    private fun drawRootView(view: View) = drawViewOffscreen(composeRule, view)
}

/** Builds a system message record and member-added event for [GroupSystemRow] tests. */
private fun groupSystemRowFixture() =
    StateRecords.messageRecord(
        messageIdHex = "cc".repeat(32),
        direction = "system",
        groupIdHex = "bb".repeat(32),
        sender = "a".repeat(64),
        plaintext = "",
        kind = 1210uL,
    ) to
        ShotsFixtures.groupSystemEvent(
            systemType = "member_added",
            actorAccountIdHex = "a".repeat(64),
            subjectAccountIdHex = "b".repeat(64),
            actorDisplayName = "Alice",
            subjectDisplayName = "Bob",
        )

/** Builds a [SharedMediaTile] fixture for grid content-type checks. */
private fun sharedMediaTileFixture(
    messageIdHex: String,
    isVideo: Boolean,
): SharedMediaTile =
    SharedMediaTile(
        messageIdHex = messageIdHex,
        attachmentIndex = 0,
        reference =
            MediaAttachmentReferenceFfi(
                locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://cdn.example.test/p")),
                ciphertextSha256 = "a".repeat(64),
                plaintextSha256 = "b".repeat(64),
                nonceHex = "c".repeat(48),
                fileName = "photo.jpg",
                mediaType = "image/jpeg",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = "1920x1080",
                thumbhash = null,
            ),
        mine = true,
        recordedAt = 1uL,
        sender = "a".repeat(64),
        isVideo = isVideo,
    )

/** Draws [view] into a temporary bitmap and returns the ARGB pixel at ([x], [y]). */
private fun sampleRootPixel(
    composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    view: View,
    x: Int,
    y: Int,
): Int {
    var pixel = 0
    composeRule.runOnUiThread {
        val bitmap =
            Bitmap.createBitmap(
                view.width.coerceAtLeast(1),
                view.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
        try {
            view.draw(Canvas(bitmap))
            pixel = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
        } finally {
            bitmap.recycle()
        }
    }
    return pixel
}

/** Drives a real Android View draw traversal so draw modifiers execute after layout invalidation. */
private fun drawViewOffscreen(
    composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    view: View,
) {
    composeRule.runOnUiThread {
        val bitmap =
            Bitmap.createBitmap(
                view.width.coerceAtLeast(1),
                view.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
        try {
            view.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
    }
}

/** Delegating [SharedPreferences] that counts [SharedPreferences.Editor.commit] and [apply] calls. */
private class CommitTrackingSharedPreferences(
    private val delegate: SharedPreferences,
) : SharedPreferences by delegate {
    var commitCalls = 0
        private set
    var applyCalls = 0
        private set

    /** Wraps the delegate editor to record commit vs apply persistence calls. */
    override fun edit(): SharedPreferences.Editor {
        val editor = delegate.edit()
        return object : SharedPreferences.Editor by editor {
            /** Preserves the spy wrapper across chained boolean edits. */
            override fun putBoolean(
                key: String?,
                value: Boolean,
            ): SharedPreferences.Editor {
                editor.putBoolean(key, value)
                return this
            }

            /** Counts a blocking commit call. */
            override fun commit(): Boolean {
                commitCalls += 1
                return editor.commit()
            }

            /** Counts an asynchronous apply call. */
            override fun apply() {
                applyCalls += 1
                editor.apply()
            }
        }
    }
}
