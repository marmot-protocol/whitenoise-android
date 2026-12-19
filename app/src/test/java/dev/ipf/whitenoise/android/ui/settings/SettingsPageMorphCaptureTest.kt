package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A full-page host records its settled frame into a Picture only when a leaving contour transition can
 * replay it: never in the borderless light and dark themes.
 */
@RunWith(RobolectricTestRunner::class)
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
}
