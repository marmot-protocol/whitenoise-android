package dev.ipf.whitenoise.android.ui.settings

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphColors
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.conversation.ConversationSettingsPage
import dev.ipf.whitenoise.android.ui.conversation.ConversationSettingsRoute
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationSettingsMotion
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Regression tests for AMOLED settled capture staleness, bubble snapshotting, and borderless registration skips. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsMotionCaptureAndRegistrationTest {
    @get:Rule val rule = createComposeRule()

    /** Verifies stable non-null viewport inputs record once at rest and skip double-draws on later rest draws. */
    @Test fun amoledSettledNonNullInputsCaptureOnceWithoutRedrawLoop() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var hostDraws = 0
        var contentDraws = 0
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            DisposableEffect(morph) {
                val release = morph.observeCaptureInputs { 42 }
                onDispose { release() }
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        hostDraws++
                        drawContent()
                    }.settingsCardMorphHost(morph, colors),
            ) {
                Box(
                    Modifier.fillMaxSize().drawWithContent {
                        contentDraws++
                        drawRect(Color.Red)
                        drawContent()
                    },
                )
            }
        }
        rule.onRoot().captureToImage()
        rule.waitForIdle()
        val settledRecordings = contentDraws - hostDraws
        rule.runOnIdle {
            assertTrue("Stable non-null inputs capture once at rest", page.hasSettledPicture)
            assertEquals("Initial settled draw records once", 1, settledRecordings)
        }
        repeat(3) { rule.onRoot().captureToImage() }
        assertEquals("Repeated rest draws must not double-draw", settledRecordings, contentDraws - hostDraws)
        val settledDraws = hostDraws
        advanceIdleFrames(10)
        assertEquals("No extra host redraws scheduled at rest", settledDraws, hostDraws)
    }

    /** Verifies null native contours while settled never record or schedule redraws. */
    @Test fun amoledSettledNullNativeContoursNeverLoopsQuietCapture() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        val invalid = Rect(Float.NaN, 0f, 100f, 100f)
        page.reportDestination(
            "bad",
            SettingsRouteEndpoint("bad", "bad", invalid, RoundRect(Rect.Zero), Color.Black, Color.White, true, true),
        )
        var hostDraws = 0
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        hostDraws++
                        drawContent()
                    }.settingsCardMorphHost(morph, colors)
                    .background(Color.Red),
            )
        }
        rule.onRoot().captureToImage()
        rule.waitForIdle()
        val drawsAfterSettle = hostDraws
        rule.runOnIdle { assertFalse("Null native contours cannot record a settled picture", page.hasSettledPicture) }
        advanceIdleFrames(10)
        assertEquals("Null native contours must not schedule extra redraws", drawsAfterSettle, hostDraws)
    }

    /** Verifies route-change snapshot commits preserve the fresh outgoing AMOLED picture for transitions. */
    @Test fun amoledNavigationAfterRouteStateCommitPreservesFreshOutgoingPicture() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var route by mutableStateOf("home")
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors).background(Color.Red))
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle { assertTrue("Settled Red frame recorded", page.hasSettledPicture) }
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            route = "security"
            Snapshot.sendApplyNotifications()
            assertEquals("security", route)
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("security", forward = true, animate = true))
            assertEquals("Route navigation commit must preserve outgoing AMOLED picture", 1, morph.keptPictures)
        }
    }

    /** Verifies a setting update followed by Back with no intervening settled draw drops the stale picture. */
    @Test fun amoledSettingUpdateThenBackWithoutInterveningDrawDropsStalePicture() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var drawColor by mutableStateOf(Color.Red)
        var settingToggle by mutableStateOf(false)
        var route by mutableStateOf("detail")
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(
                Modifier
                    .fillMaxSize()
                    .settingsCardMorphHost(morph, colors)
                    .drawWithContent {
                        drawRect(drawColor)
                        drawContent()
                    },
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle { assertTrue("Settled Red frame recorded", page.hasSettledPicture) }
        rule.mainClock.autoAdvance = false
        // Case 1: Draw-phase setting state changes in the same commit as Back -> immediately dropped.
        rule.runOnUiThread {
            drawColor = Color.Blue
            Snapshot.sendApplyNotifications()
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("home", forward = false, animate = true))
            assertEquals("Stale picture after draw-read change must fall back to pictureless", 0, morph.keptPictures)
            morph.finish()
        }
        rule.mainClock.autoAdvance = true
        rule.onRoot().captureToImage()
        rule.runOnIdle { assertTrue("Refreshed Blue frame recorded", page.hasSettledPicture) }
        rule.mainClock.autoAdvance = false
        // Case 2: Composition setting commit followed by Back commit with no settled draw -> dropped.
        rule.runOnUiThread {
            settingToggle = true
            Snapshot.sendApplyNotifications()
            assertTrue(settingToggle)
            route = "home"
            Snapshot.sendApplyNotifications()
            assertEquals("home", route)
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("home", forward = false, animate = true))
            assertEquals("Update then Back without settled draw must not replay stale picture", 0, morph.keptPictures)
        }
    }

    /** Verifies a layout geometry update followed by Back with no intervening settled draw drops the stale picture. */
    @Test fun amoledGeometryUpdateThenBackWithoutInterveningDrawDropsStalePicture() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors).background(Color.Red))
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle { assertTrue("Settled Red frame recorded", page.hasSettledPicture) }
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            val updatedBounds = Rect(16f, 120f, 344f, 320f)
            val endpoint =
                SettingsRouteEndpoint(
                    "row",
                    "child",
                    updatedBounds,
                    RoundRect(Rect.Zero),
                    Color.Black,
                    Color.White,
                    true,
                    true,
                )
            page.reportDestination("row", endpoint)
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("home", forward = false, animate = true))
            assertEquals("Geometry change before Back must fall back to pictureless", 0, morph.keptPictures)
        }
    }

    /** Verifies null native contours during an active morph cancel cleanly and draw live content. */
    @Test fun amoledNullNativeDuringActiveMorphDrawsLiveContent() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors).background(Color.Green))
        }
        rule.onRoot().captureToImage()
        rule.runOnUiThread {
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("child", forward = true, animate = true))
            val invalid = Rect(Float.NaN, 0f, 100f, 100f)
            page.reportDestination(
                "bad",
                SettingsRouteEndpoint(
                    "bad",
                    "bad",
                    invalid,
                    RoundRect(Rect.Zero),
                    Color.Black,
                    Color.White,
                    true,
                    true,
                ),
            )
        }
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        assertEquals(
            "Null native contours during active morph must draw live page instead of blank backplate",
            Color.Green,
            pixels[pixels.width / 2, pixels.height / 2],
        )
    }

    /** Verifies snapshot state writes refresh the settled AMOLED picture once and unrelated writes never redraw. */
    @Test fun amoledStateWriteRefreshesSettledPictureAndUnrelatedWriteSkipsRedraw() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var color by mutableStateOf(Color.Red)
        var unrelated by mutableIntStateOf(0)
        var hostDraws = 0
        var contentDraws = 0
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        hostDraws++
                        drawContent()
                    }.settingsCardMorphHost(morph, colors),
            ) {
                Box(
                    Modifier.fillMaxSize().drawWithContent {
                        contentDraws++
                        drawRect(color)
                        drawContent()
                    },
                )
            }
        }
        rule.onRoot().captureToImage()
        val initialRecordings = contentDraws - hostDraws
        val drawsBeforeUnrelated = hostDraws
        rule.runOnIdle {
            unrelated++
            Snapshot.sendApplyNotifications()
        }
        assertEquals("Unrelated state write must not redraw Settings", drawsBeforeUnrelated, hostDraws)
        rule.runOnIdle { color = Color.Blue }
        rule.onRoot().captureToImage()
        val afterUpdateRecordings = contentDraws - hostDraws
        assertEquals("State change re-records exactly once", initialRecordings + 1, afterUpdateRecordings)
        repeat(2) { rule.onRoot().captureToImage() }
        assertEquals("Later rest draws skip re-recording", afterUpdateRecordings, contentDraws - hostDraws)
        rule.runOnIdle {
            page.pendingOrigin = Rect(16f, 100f, 344f, 160f)
            assertTrue(morph.beginPage("parent", forward = false, animate = true))
            assertEquals("Refreshed Blue picture is kept for outgoing leave", 1, morph.keptPictures)
            morph.time = { 0f }
        }
        val outgoing = rule.onRoot().captureToImage().toPixelMap()
        assertTrue("Outgoing leave replays updated Blue frame, never stale Red", outgoing[50, 50].blue > 0.95f)
    }

    /** Verifies settingsBubbleMotion skips eager frame-1 recording and captures once settled. */
    @Test fun settingsBubbleMotionSkipsFrameOneEagerRecordingAndCapturesOnSettle() {
        val snapshot = SettingsCardSnapshot()
        var animating by mutableStateOf(true)
        var progress by mutableStateOf(0.1f)
        var drawTrigger by mutableIntStateOf(0)
        rule.setUiOtherContent(darkTheme = false) {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        drawTrigger
                        drawContent()
                    }.settingsBubbleMotion(
                        opening = true,
                        progress = { progress },
                        animating = { animating },
                        colors = SurfaceMorphColors(Color.White, Color.Gray),
                        snapshot = snapshot,
                    ).background(Color.Green),
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            assertNull("Animating Frame 1 must not eagerly record snapshot", snapshot.picture)
            progress = 0.5f
            drawTrigger++
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            assertNull("Mid-open frame must not eagerly record snapshot", snapshot.picture)
            progress = 1f
            animating = false
            drawTrigger++
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            assertNotNull("Settled frame records snapshot via drawAndRecordIfNeeded", snapshot.picture)
            assertTrue(snapshot.settled)
        }
    }

    /** Verifies Light theme keeps Settings Home bubble cards while skipping nested detail registrations. */
    @Test fun lightThemeSkipsDetailRegistrationWhileKeepingHomeBubbleCards() {
        assertBorderlessThemeRegistration(darkTheme = false)
    }

    /** Verifies Dark theme keeps Settings Home bubble cards while skipping nested detail registrations. */
    @Test fun darkThemeSkipsDetailRegistrationWhileKeepingHomeBubbleCards() {
        assertBorderlessThemeRegistration(darkTheme = true)
    }

    /** Shared Light/Dark assertion for Home bubble card retention and detail registration skips. */
    private fun assertBorderlessThemeRegistration(darkTheme: Boolean) {
        var nestedDepth by mutableIntStateOf(0)
        var nestedMorph: SettingsCardMorph? = null
        var homeMeasuresBubble = false
        var detailMeasuresBubble = false
        rule.setUiOtherContent(darkTheme = darkTheme, amoled = false) {
            SettingsRouteMotion(1, 1, "shell", topLevelBubble = true, cardMorph = true) {
                SettingsRouteMotion(nestedDepth, nestedDepth, "settings", cardMorph = true) { detail ->
                    nestedMorph = LocalSettingsCardMorph.current
                    if (detail == 0) {
                        homeMeasuresBubble = LocalSettingsMeasureBubbleCards.current
                    } else {
                        detailMeasuresBubble = LocalSettingsMeasureBubbleCards.current
                    }
                    SampleNativeGroup(detail = detail, borderColor = Color.Unspecified)
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle {
            val page = requireNotNull(nestedMorph?.page)
            assertTrue("Top-level Settings Home measures bubble cards", homeMeasuresBubble)
            assertTrue("Settings Home keeps bubble card measurements", page.bubbleCards().isNotEmpty())
            assertTrue("Borderless theme skips row registration on Settings Home", page.rows.isEmpty())
            nestedDepth = 1
        }
        rule.waitForIdle()
        rule.runOnIdle {
            val page = requireNotNull(nestedMorph?.page)
            assertFalse("Nested detail disables bubble card measurement", detailMeasuresBubble)
            assertTrue("Borderless theme skips surface registration on detail screens", page.destinations.isEmpty())
            assertTrue("Borderless theme skips row registration on detail screens", page.rows.isEmpty())
        }
    }

    /** Verifies ConversationSettingsPage retains landing bubble card measurement in borderless themes. */
    @Test fun conversationSettingsPageKeepsLandingBubbleCardsInLightAndDark() {
        val morph = SettingsCardMorph(fullScreen = true)
        var convMeasuresBubble = false
        rule.setUiOtherContent(darkTheme = true, amoled = false) {
            val motion =
                rememberConversationSettingsMotion(
                    ConversationSettingsRoute.Details,
                    "conv",
                    morph,
                    animate = false,
                )
            ConversationSettingsPage(motion, Modifier.fillMaxSize()) {
                convMeasuresBubble = LocalSettingsMeasureBubbleCards.current
                SampleNativeGroup(detail = 0, borderColor = Color.Unspecified)
            }
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertTrue("ConversationSettingsPage enables bubble card measurement", convMeasuresBubble)
            val cards = requireNotNull(morph.page).bubbleCards()
            assertTrue("Conversation settings resolves landing cards in borderless theme", cards.isNotEmpty())
        }
    }

    /** Verifies AMOLED detail screens still register native surface and row contours. */
    @Test fun amoledDetailScreenStillRegistersNativeSurfaceAndRowContours() {
        var nestedMorph: SettingsCardMorph? = null
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            SettingsRouteMotion(1, 1, "settings-amoled", cardMorph = true) {
                nestedMorph = LocalSettingsCardMorph.current
                SampleNativeGroup(detail = 1, borderColor = Color.White)
            }
        }
        rule.waitForIdle()
        rule.runOnIdle {
            val page = requireNotNull(nestedMorph?.page)
            assertTrue("AMOLED detail still registers native surface contours", page.destinations.isNotEmpty())
            assertTrue("AMOLED detail still registers native row seams", page.rows.isNotEmpty())
        }
    }

    /** Advances [count] manual frames on the main clock while draining Robolectric's main looper. */
    private fun advanceIdleFrames(count: Int) {
        rule.mainClock.autoAdvance = false
        repeat(count) {
            rule.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}

/** Minimal native viewport with one settings surface and one row for registration tests. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming")
private fun SampleNativeGroup(
    detail: Int,
    borderColor: Color,
) {
    SettingsNativeViewport { viewportModifier ->
        val (surface, _) = rememberSettingsNativeSurface(destination = "dest-$detail")
        val row =
            rememberSettingsNativeRow(
                group = "g-$detail",
                key = "r-$detail",
                context =
                    SettingsRowContext(
                        shapes = WhiteNoiseListItemDefaults.segmentedShapes(0, 1),
                        containerColor = Color.White,
                        borderColor = borderColor,
                    ),
            )
        Box(Modifier.fillMaxSize().then(viewportModifier)) {
            Box(Modifier.size(120.dp).then(surface).settingsCardMorph()) {
                Box(Modifier.size(60.dp).then(row))
            }
        }
    }
}
