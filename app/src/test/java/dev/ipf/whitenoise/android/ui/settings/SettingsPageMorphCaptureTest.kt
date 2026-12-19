package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.setUiOtherContent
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

/**
 * A full-page host records its settled frame into a Picture only when a leaving contour transition can
 * replay it: never in the borderless light and dark themes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp-mdpi")
class SettingsPageMorphCaptureTest {
    @get:Rule val rule = createComposeRule()

    /** How often the host read the page's viewport inputs while drawing. */
    private var inputReads = 0

    /** Mounts a page in a full-screen morph host that observes a viewport input the way Group details does. */
    private fun mount(
        morph: SettingsCardMorph,
        dark: Boolean,
        amoled: Boolean,
        motion: Boolean,
    ) {
        rule.setUiOtherContent(darkTheme = dark, amoled = amoled) {
            DisposableEffect(morph) {
                val release = morph.observeCaptureInputs { inputReads += 1 }
                onDispose { release() }
            }
            val (_, host) = rememberSettingsCardMorphHost(morph, "details", Unit, motion = motion)
            Box(Modifier.fillMaxSize().then(host).background(Color.Red))
        }
    }

    /** The light theme has no contour transition: it neither records the page nor reads its viewport. */
    @Test fun lightThemeNeverRecordsOrReadsTheViewport() = assertRecords(dark = false, amoled = false, expected = false)

    /** The dark theme has no contour transition: it neither records the page nor reads its viewport. */
    @Test fun darkThemeNeverRecordsOrReadsTheViewport() = assertRecords(dark = true, amoled = false, expected = false)

    /** The AMOLED contour transition replays the settled page, so it reads the viewport and records the page. */
    @Test fun amoledContourMotionRecordsTheSettledPage() = assertRecords(dark = true, amoled = true, expected = true)

    /** A route entered without motion in AMOLED still records, because its next leave may run the contour motion. */
    @Test fun amoledRouteEnteredWithoutMotionStillRecords() {
        assertRecords(dark = true, amoled = true, motion = false, expected = true)
    }

    /** A secure window never records in AMOLED either, nor watches the viewport for a recording it can't make. */
    @Test fun amoledSecureWindowNeverRecordsOrReadsTheViewport() {
        assertRecords(dark = true, amoled = true, secure = true, expected = false)
    }

    /** Checks whether a settled page draw reads the viewport and records a Picture for the given theme. */
    private fun assertRecords(
        dark: Boolean,
        amoled: Boolean,
        motion: Boolean = true,
        secure: Boolean = false,
        expected: Boolean,
    ) {
        val morph = SettingsCardMorph(fullScreen = true)
        val release = if (secure) morph.holdSecure() else null
        mount(morph, dark, amoled, motion)
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            assertEquals("recorded", expected, requireNotNull(morph.page).hasSettledPicture)
            assertEquals("viewport read while drawing", expected, inputReads > 0)
            release?.invoke()
        }
    }

    private object Anchor : SettingsMorphAnchor

    // One clock scenario compares the real entry and Back input admission boundaries.

    @Test
    @Suppress("LongMethod")
    fun fullScreenBackUsesCloseClockWhileEntryKeepsOpenClock() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var target by mutableStateOf("parent")
        var forward by mutableStateOf(true)
        var measuredOrigin: Rect? = null
        var measuredHost: Rect? = null
        var beganTarget: String? = null
        var beginAdmitted = false
        var beginActive = false
        var measuredTarget: String? = null
        rule.setContent {
            dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                    val view = LocalView.current
                    val (admitted, host) =
                        rememberSettingsCardMorphHost(morph, target, Unit, motion = true, forward = forward)
                    // Capture begin separately from destination admission and drawing cancellation.
                    if (beganTarget != target) {
                        beganTarget = target
                        beginAdmitted = admitted
                        beginActive = page.active
                    }
                    val renderedTarget = target
                    val (native, _) = rememberSettingsNativeSurface(target, strokeColor = Color.White)
                    Box(
                        Modifier.fillMaxSize().then(host).onGloballyPositioned {
                            measuredHost =
                                it.motionBoundsOnScreen(view)
                        },
                    ) {
                        // Distinct native pages must lay out their destination before admission.
                        Box(
                            Modifier
                                .size(
                                    if (renderedTarget == "child") {
                                        240.dp
                                    } else {
                                        120.dp
                                    },
                                ).then(native)
                                .onGloballyPositioned {
                                    measuredOrigin = it.motionBoundsOnScreen(view)
                                    measuredTarget = renderedTarget
                                },
                        )
                    }
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.runOnIdle {
            val host = requireNotNull(measuredHost)
            val native = requireNotNull(page.presentedContours(host, 1f))
            assertEquals("Initial route must report its outlined native group", 1, native.size)
            assertEquals(requireNotNull(measuredOrigin), native.single().bounds)
            assertTrue(
                "Measured origin must lie inside host: origin=$measuredOrigin host=$host",
                host.contains(requireNotNull(measuredOrigin).center),
            )
            assertEquals("parent", measuredTarget)
            // Match the screen coordinates used by the host and native surface, including window insets.
            page.pendingOrigin = requireNotNull(measuredOrigin).also { assertFalse(it.isEmpty) }
            target = "child"
            Snapshot.sendApplyNotifications()
        }
        // One frame commits the route, one admits the measured destination, one starts animateTo.
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            assertEquals("child", beganTarget)
            assertTrue(
                "Entry begin rejected: activeAtBegin=$beginActive host=$measuredHost origin=$measuredOrigin " +
                    "captureInputs=${page.captureInputs?.invoke()}",
                beginAdmitted && beginActive,
            )
            assertEquals("Destination layout must report child before admission", "child", measuredTarget)
            assertTrue(
                "Entry must admit a measured transition; time=${morph.time()} native=${page.presentedContours(
                    requireNotNull(measuredHost),
                    1f,
                )}",
                page.active && morph.animating && !morph.blocksPointerInput,
            )
        }
        rule.mainClock.advanceTimeBy(240)
        rule.runOnIdle {
            assertTrue("280 ms entry must still animate at 240 ms", page.active && morph.animating)
            assertFalse("entering route must not block pointer input during open", morph.blocksPointerInput)
        }
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle {
            forward = false
            target = "parent"
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertTrue("Back must admit a return transition", page.active && morph.blocksPointerInput) }
        rule.mainClock.advanceTimeBy(240)
        rule.runOnIdle {
            assertFalse("230 ms Back must release input by the next 16 ms frame", morph.blocksPointerInput)
        }
    }

    @Test fun foldingCardsHoldBackTapsUntilTheyAreGone() {
        val morph = SettingsCardMorph().apply { anchor = Anchor }
        var routeOpen by mutableStateOf(true)
        var taps = 0
        rule.setContent {
            CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                val colors = SettingsMorphColors(Color.Black, Color.Black, Color.Unspecified)
                Column(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors)) {
                    if (routeOpen) {
                        repeat(2) { Box(Modifier.settingsCardMorph().size(120.dp)) }
                    } else {
                        Box(
                            Modifier
                                .settingsCardMorph(Anchor)
                                .size(120.dp)
                                .testTag("send")
                                .clickable { taps++ },
                        )
                    }
                }
            }
        }
        rule.runOnIdle {
            morph.time = { 0.5f }
            morph.begin(animate = true)
            routeOpen = false
        }
        rule.onNodeWithTag("send").performClick()
        rule.runOnIdle { assertEquals(0, taps) }
        rule.runOnIdle { morph.time = { 1f } }
        rule.onNodeWithTag("send").performClick()
        rule.runOnIdle { assertEquals(1, taps) }
    }

    /**
     * Toggling a switch at rest on AMOLED invalidates and recaptures the settled picture for the next Back
     * transition, while repeated draw-only frames at rest (ripples, cursor blinks) still skip double-drawing.
     */
    @Test fun amoledSwitchToggleInvalidatesSettledCaptureWhileRestDrawsSkipDoubleDraw() {
        val morph = SettingsCardMorph(fullScreen = true)
        val tick = mutableIntStateOf(0)
        val checked = mutableStateOf(false)
        val draws = IntArray(2)
        mountAmoledToggleHost(morph, tick, checked, draws)

        // Prime a return target for Back so we never clear settled between the toggle and the Back replay.
        rule.runOnIdle {
            requireNotNull(morph.page).pendingOrigin = Rect(16f, 16f, 200f, 80f)
            assertTrue(morph.beginPage("detail", forward = true, animate = true))
            morph.finish()
        }
        val beforeToggle = rule.onRoot().captureToImage().asAndroidBitmap()
        val afterFirstSettle = draws[1] - draws[0]
        assertEquals("initial settled frame records once", 1, afterFirstSettle)

        repeat(4) {
            rule.runOnIdle { tick.intValue++ }
            rule.onRoot().captureToImage()
        }
        assertEquals("draw-only frames at rest must not double-draw", afterFirstSettle, draws[1] - draws[0])

        rule.onNodeWithTag("amoled.toggle").performClick()
        rule.waitForIdle()
        val afterToggleLive = rule.onRoot().captureToImage().asAndroidBitmap()
        assertFalse("toggling switch must change live pixels", beforeToggle.sameAs(afterToggleLive))
        val afterToggleSettle = draws[1] - draws[0]
        assertTrue("toggling switch must recapture settled frame", afterToggleSettle > afterFirstSettle)

        repeat(4) {
            rule.runOnIdle { tick.intValue++ }
            rule.onRoot().captureToImage()
        }
        assertEquals("draw-only frames after toggle must not double-draw", afterToggleSettle, draws[1] - draws[0])

        rule.runOnIdle {
            assertTrue(morph.beginPage("home", forward = false, animate = true))
            morph.time = { 0f }
            checked.value = false
        }
        val outgoing = rule.onRoot().captureToImage().asAndroidBitmap()
        assertFalse("replayed outgoing picture must not show stale pre-toggle frame", beforeToggle.sameAs(outgoing))
    }

    /** Mounts an AMOLED SettingsSwitch inside a morph host while counting host and content draws in [draws]. */
    private fun mountAmoledToggleHost(
        morph: SettingsCardMorph,
        tick: androidx.compose.runtime.MutableIntState,
        checked: androidx.compose.runtime.MutableState<Boolean>,
        draws: IntArray,
    ) {
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                    val (_, host) = rememberSettingsCardMorphHost(morph, "detail", Unit, motion = true)
                    Box(
                        Modifier
                            .fillMaxSize()
                            .drawWithContent {
                                tick.intValue
                                draws[0]++
                                drawContent()
                            }.then(host),
                    ) {
                        Column(
                            Modifier.fillMaxSize().drawWithContent {
                                draws[1]++
                                drawContent()
                            },
                        ) {
                            SettingsGroup(destination = "detail", surface = "toggle-group") {
                                row("toggle") { ctx ->
                                    SettingsSwitch(
                                        context = ctx,
                                        title = "Send on release",
                                        checked = checked.value,
                                        onCheckedChange = { checked.value = it },
                                        modifier = Modifier.testTag("amoled.toggle"),
                                        leading = null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * During AMOLED Settings entry, the fixed header stays responsive immediately while hidden destination body
     * controls cannot be activated until the handoff reveals them.
     */
    @Test fun amoledEntryKeepsHeaderResponsiveWhileGatingHiddenDestinationBody() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        val route = mutableStateOf("home")
        val taps = IntArray(2)
        val originHolder = arrayOfNulls<Rect>(1)
        mountAmoledEntryHost(morph, route, taps, originHolder)
        rule.onRoot().captureToImage()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle {
            page.pendingOrigin = requireNotNull(originHolder[0])
            route.value = "detail"
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            assertTrue("AMOLED forward entry must be active", page.active && page.opening)
            morph.time = { 0.1f }
        }
        rule.onNodeWithTag("entry.header").performClick()
        rule.onNodeWithTag("entry.body.detail").performClick()
        rule.runOnIdle {
            assertEquals("header must stay responsive during AMOLED entry", 1, taps[0])
            assertEquals("hidden destination body control must not activate before handoff", 0, taps[1])
            morph.time = { 0.85f }
        }
        rule.onNodeWithTag("entry.body.detail").performClick()
        rule.runOnIdle { assertEquals("visible destination body control must activate after handoff", 1, taps[1]) }
    }

    /** Mounts an AMOLED host with a clickable header above a viewport-scoped SettingsGroup body. */
    private fun mountAmoledEntryHost(
        morph: SettingsCardMorph,
        route: androidx.compose.runtime.MutableState<String>,
        taps: IntArray,
        originHolder: Array<Rect?>,
    ) {
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                    val view = LocalView.current
                    val current = route.value
                    val (_, host) = rememberSettingsCardMorphHost(morph, current, Unit, motion = true, forward = true)
                    Column(Modifier.fillMaxSize().then(host)) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .testTag("entry.header")
                                .clickable { taps[0]++ },
                        )
                        SettingsNativeViewport { viewport ->
                            Column(Modifier.fillMaxSize().then(viewport)) {
                                SettingsGroup(destination = current, surface = "group-$current") {
                                    row("action") { ctx ->
                                        SettingsAction(
                                            context = ctx,
                                            title = if (current == "home") "Open" else "Destination action",
                                            onClick = { if (current == "detail") taps[1]++ },
                                            modifier =
                                                Modifier
                                                    .testTag("entry.body.$current")
                                                    .onGloballyPositioned {
                                                        if (current == "home") {
                                                            originHolder[0] = it.motionBoundsOnScreen(view)
                                                        }
                                                    },
                                            leading = null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
