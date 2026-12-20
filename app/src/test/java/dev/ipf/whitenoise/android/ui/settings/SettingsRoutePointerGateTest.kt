package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.ControlMorphSurface
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphCard
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphGeometry
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Regression tests for Settings route entering pointer gating across bubble, AMOLED, and borderless entries. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsRoutePointerGateTest {
    @get:Rule val rule = createComposeRule()

    /** Verifies bubble arrival hit gating matches draw alpha and moving landing-card clip. */
    @Test fun surfaceArrivalPointerVisibilityMatchesDrawOpacityAndMovingOutline() {
        val cardBounds = Rect(16f, 520f, 344f, 700f)
        val landing = bubbleGeometry(Rect(300f, 700f, 348f, 748f), cardBounds)
        val backButton = Offset(24f, 24f)
        val clippedCardCorner = Offset(40f, 550f)
        val insideMovingOutline = Offset(260f, 660f)
        assertTrue(
            "Frame 0 hides Back overlapping the Chats avatar",
            surfaceArrivalPointIsHidden(backButton, landing, presence = 0f, ink = 1f),
        )
        assertTrue(
            "Frame 0 hides landing card body",
            surfaceArrivalPointIsHidden(insideMovingOutline, landing, presence = 0f, ink = 1f),
        )
        assertFalse(
            "Once page alpha > 0, Back outside the moving bubble accepts taps",
            surfaceArrivalPointIsHidden(backButton, landing, presence = 0.1f, ink = 1f),
        )
        assertTrue(
            "Landing card stays hidden while card alpha is still zero",
            surfaceArrivalPointIsHidden(insideMovingOutline, landing, presence = 0.1f, ink = 1f),
        )
        assertTrue(
            "Destination card point outside moving outline stays blocked even with positive card alpha",
            surfaceArrivalPointIsHidden(clippedCardCorner, landing, presence = 0.4f, ink = 1f),
        )
        assertFalse(
            "Point inside both destination card and moving outline accepts taps once card alpha > 0",
            surfaceArrivalPointIsHidden(insideMovingOutline, landing, presence = 0.4f, ink = 1f),
        )
    }

    /** Verifies bubble arrival blocks controls covered by the moving origin bubble or hidden page alpha. */
    @Test fun surfaceArrivalBlocksOriginBubbleOverlapAndPageFadeFallback() {
        val cardBounds = Rect(16f, 520f, 344f, 700f)
        val backButton = Offset(24f, 24f)
        val coveredByOrigin = Offset(32f, 40f)
        val overlappingBack = bubbleGeometry(Rect(8f, 8f, 56f, 56f), cardBounds)
        assertTrue(
            "Back button covered by moving origin bubble stays blocked at early presence",
            surfaceArrivalPointIsHidden(coveredByOrigin, overlappingBack, presence = 0.05f, ink = 1f),
        )
        assertFalse(
            "Back button accepts taps once the moving bubble leaves it",
            surfaceArrivalPointIsHidden(coveredByOrigin, overlappingBack, presence = 0.5f, ink = 1f),
        )
        assertTrue(
            "Without a landing bubble, page stays hidden until PAGE_FADE_START",
            surfaceArrivalPointIsHidden(backButton, landing = null, presence = 0.35f, ink = 1f),
        )
        assertFalse(
            "Without a landing bubble, page accepts taps past PAGE_FADE_START",
            surfaceArrivalPointIsHidden(backButton, landing = null, presence = 0.4f, ink = 1f),
        )
        assertTrue(
            "Zero ink hides all regions on a pictureless reopen",
            surfaceArrivalPointIsHidden(backButton, overlappingBack, presence = 0.5f, ink = 0f),
        )
    }

    /** Verifies borderless container hit gating keeps headers live and guards hidden or shrinking body regions. */
    @Test fun borderlessContainerPointerVisibilityMatchesHeaderAndBodyDraw() {
        val origin = Rect(16f, 200f, 344f, 256f)
        val headerPoint = Offset(32f, 24f)
        val insideOrigin = Offset(180f, 228f)
        val farCorner = Offset(350f, 760f)
        val growing = SettingsContainerResume(shrinking = false)
        val shrinking = SettingsContainerResume(shrinking = true, shrinkFrom = 0.5f)
        assertFalse(
            "Header stays interactive from Frame 0 while growing",
            settingsBorderlessPointIsHidden(headerPoint, 0.05f, origin, 80f, 360f, 780f, growing),
        )
        assertFalse(
            "Header stays interactive while shrinking back",
            settingsBorderlessPointIsHidden(headerPoint, 0.2f, origin, 80f, 360f, 780f, shrinking),
        )
        assertTrue(
            "Body blocks accidental double-taps while body alpha is zero",
            settingsBorderlessPointIsHidden(insideOrigin, 0.1f, origin, 80f, 360f, 780f, growing),
        )
        assertFalse(
            "Body inside expanding container accepts taps once body alpha > 0",
            settingsBorderlessPointIsHidden(insideOrigin, 0.5f, origin, 80f, 360f, 780f, growing),
        )
        assertTrue(
            "Body outside expanding container bounds stays blocked",
            settingsBorderlessPointIsHidden(farCorner, 0.4f, origin, 80f, 360f, 780f, growing),
        )
        assertTrue(
            "Shrinking container blocks body taps until settled",
            settingsBorderlessPointIsHidden(insideOrigin, 0.4f, origin, 80f, 360f, 780f, shrinking),
        )
        assertFalse(
            "Settled route accepts all taps",
            settingsBorderlessPointIsHidden(farCorner, 1f, origin, 80f, 360f, 780f, growing),
        )
    }

    /** Verifies AMOLED entry accepts header taps, blocks hidden body presses through release, and blocks closes. */
    @Test fun amoledContourEntryAcceptsHeaderTapsBlocksHiddenBodyAndKeepsBlockedPointerConsumed() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var time by mutableStateOf(1f)
        var headerTaps = 0
        var bodyTaps = 0
        morph.time = { time }
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors)) {
                HeaderAndBodyBoxes(onHeader = { headerTaps++ }, onBody = { bodyTaps++ })
            }
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle { reportAmoledGroup(page, morph.hostBounds, "g1") }
        rule.onRoot().captureToImage()
        rule.runOnIdle { startAmoledTransition(morph, "child", forward = true) }
        rule.runOnIdle {
            reportAmoledGroup(page, morph.hostBounds, "g2")
            assertTrue(page.admitDestination())
            time = 0.05f
        }
        rule.onNodeWithTag("header").performClick()
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle {
            assertEquals("Header must accept taps during entry", 1, headerTaps)
            assertEquals("Hidden body before handoff must block taps", 0, bodyTaps)
        }
        rule.onNodeWithTag("body").performTouchInput { down(center) }
        rule.runOnIdle { time = 0.8f }
        rule.onNodeWithTag("body").performTouchInput { up() }
        rule.runOnIdle { assertEquals("Blocked press must stay consumed through release", 0, bodyTaps) }
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle { assertEquals("Visible body after handoff accepts taps", 1, bodyTaps) }
        rule.runOnIdle {
            time = 1f
            morph.finish()
            startAmoledTransition(morph, "parent", forward = false)
            time = 0.5f
        }
        rule.onNodeWithTag("header").performClick()
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle {
            assertEquals("Closing blocks header taps", 1, headerTaps)
            assertEquals("Closing blocks body taps", 1, bodyTaps)
        }
    }

    /** Verifies top-level bubble open accepts visible Back taps while blocking frame-0 and clipped card controls. */
    @Test fun topLevelBubbleOpenAcceptsVisibleBackTapAndBlocksClippedCardRegions() {
        var progress by mutableStateOf(0f)
        var backTaps = 0
        var clippedCardTaps = 0
        var visibleCardTaps = 0
        val landing = bubbleGeometry(Rect(300f, 700f, 348f, 748f), Rect(16f, 520f, 344f, 700f))
        rule.setUiOtherContent(darkTheme = false) {
            Box(
                Modifier.fillMaxSize().settingsBubbleArrivalPointerGate(
                    opening = true,
                    motion = true,
                    progress = { progress },
                    landing = { landing },
                    resume = null,
                ),
            ) {
                BubbleTapTarget(Modifier.padding(8.dp).size(48.dp), "back") { backTaps++ }
                BubbleTapTarget(Modifier.offset(x = 24.dp, y = 532.dp).size(48.dp), "card.clipped") {
                    clippedCardTaps++
                }
                BubbleTapTarget(Modifier.offset(x = 236.dp, y = 640.dp).size(48.dp), "card.visible") {
                    visibleCardTaps++
                }
            }
        }
        rule.onNodeWithTag("back").performClick()
        rule.onNodeWithTag("card.visible").performClick()
        rule.runOnIdle {
            assertEquals("Frame 0 blocks Back overlapping Chats avatar", 0, backTaps)
            assertEquals("Frame 0 blocks landing card", 0, visibleCardTaps)
            progress = 0.1f
        }
        rule.onNodeWithTag("back").performClick()
        rule.onNodeWithTag("card.visible").performClick()
        rule.runOnIdle {
            assertEquals("Visible Back accepts tap during bubble open", 1, backTaps)
            assertEquals("Undrawn landing card stays blocked before fade start", 0, visibleCardTaps)
            progress = 0.4f
        }
        rule.onNodeWithTag("card.clipped").performClick()
        rule.onNodeWithTag("card.visible").performClick()
        rule.runOnIdle {
            assertEquals("Card control clipped outside moving outline stays blocked", 0, clippedCardTaps)
            assertEquals("Card control inside moving outline accepts tap once card alpha > 0", 1, visibleCardTaps)
        }
    }

    /** Verifies Light borderless entry accepts header taps immediately and blocks early body double-taps. */
    @Test fun lightBorderlessContainerEntryAcceptsHeaderTapAndBlocksEarlyBodyDoubleTap() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var progress by mutableStateOf(0.1f)
        var headerTaps = 0
        var bodyTaps = 0
        val origin = Rect(16f, 200f, 344f, 256f)
        val colors = SettingsMorphColors(Color.White, Color.White, Color.Unspecified)
        rule.setUiOtherContent(darkTheme = false) {
            CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .settingsCardMorphHost(morph, colors)
                        .settingsBorderlessPointerGate(morph, origin, { progress }, SettingsContainerResume()),
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(80.dp)
                                .testTag("header")
                                .clickable { headerTaps++ },
                        )
                        SettingsNativeViewport { viewportModifier ->
                            Box(Modifier.fillMaxSize().then(viewportModifier)) {
                                Box(
                                    Modifier
                                        .offset(x = 16.dp, y = 120.dp)
                                        .size(328.dp, 56.dp)
                                        .background(Color.LightGray, RoundedCornerShape(16.dp))
                                        .testTag("body")
                                        .clickable { bodyTaps++ },
                                )
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("header").performClick()
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle {
            assertTrue("Viewport reported bodyTop below header", page.bodyTop > morph.hostBounds.top)
            assertEquals("Visible header accepts taps immediately in Light container entry", 1, headerTaps)
            assertEquals("Undrawn body blocks early double-tap before fade start", 0, bodyTaps)
            progress = 0.5f
        }
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle { assertEquals("Visible body inside container accepts taps", 1, bodyTaps) }
    }

    /** Verifies a tall AMOLED outlined group blocks taps on lower rows until the moving contour reaches them. */
    @Test
    @Suppress("LongMethod")
    fun amoledOutlinedBodyBlocksLowerRowOutsideMovingContourAfterHandoff() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = requireNotNull(morph.page)
        var time by mutableStateOf(1f)
        var headerTaps = 0
        var upperTaps = 0
        var lowerTaps = 0
        morph.time = { time }
        val colors = SettingsMorphColors(Color.Black, Color.Black, Color.White)
        rule.setUiOtherContent(darkTheme = true, amoled = true) {
            Box(Modifier.fillMaxSize().settingsCardMorphHost(morph, colors)) {
                Column(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(80.dp)
                            .testTag("header")
                            .clickable { headerTaps++ },
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .testTag("upper")
                            .clickable { upperTaps++ },
                    )
                    Box(Modifier.fillMaxWidth().height(360.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .testTag("lower")
                            .clickable { lowerTaps++ },
                    )
                }
            }
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            val top = morph.hostBounds.top
            reportAmoledGroupRect(page, morph.hostBounds, "src", Rect(16f, top + 80f, 344f, top + 200f))
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            val top = morph.hostBounds.top
            page.pendingOrigin = Rect(16f, top + 80f, 344f, top + 200f)
            assertTrue(morph.beginPage("child", forward = true, animate = true))
            page.removeDestination("src")
            reportAmoledGroupRect(page, morph.hostBounds, "tall", Rect(16f, top + 80f, 344f, top + 680f))
            assertTrue(page.admitDestination())
            // Right after handoff, incoming body is visible but the moving contour has not reached the lower row yet.
            time = 0.28f
            assertTrue("Incoming body must be visible right after handoff", page.incomingBodyVisible(time))
        }
        rule.onNodeWithTag("header").performClick()
        rule.onNodeWithTag("upper").performClick()
        rule.onNodeWithTag("lower").performClick()
        rule.runOnIdle {
            assertEquals("Header stays actionable right after handoff", 1, headerTaps)
            assertEquals("Upper row inside moving contour accepts taps", 1, upperTaps)
            assertEquals("Lower row outside moving contour stays blocked until uncovered", 0, lowerTaps)
            time = 1f
        }
        rule.onNodeWithTag("lower").performClick()
        rule.runOnIdle { assertEquals("Settled lower row accepts taps", 1, lowerTaps) }
    }

    /** Verifies entering routes hide clipped controls from TalkBack semantics while keeping visible touch live. */
    @Test fun enteringTransitionsGateTalkBackSemanticsUntilControlsSettle() {
        val morph = SettingsCardMorph(fullScreen = true)
        var target by mutableStateOf("parent")
        var headerTaps = 0
        var bodyTaps = 0
        rule.setUiOtherContent(darkTheme = false) {
            CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                val (_, host) = rememberSettingsCardMorphHost(morph, target, Unit, motion = true, forward = true)
                Box(Modifier.fillMaxSize().then(host)) {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(80.dp)
                                .testTag("header")
                                .clickable { headerTaps++ },
                        )
                        SettingsNativeViewport { vp ->
                            Box(Modifier.fillMaxSize().then(vp)) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(120.dp)
                                        .testTag("body")
                                        .clickable { bodyTaps++ },
                                )
                            }
                        }
                    }
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.runOnIdle {
            val top = morph.hostBounds.top
            requireNotNull(morph.page).pendingOrigin = Rect(16f, top + 100f, 344f, top + 160f)
            target = "child"
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(16L)
        // Clipped controls are hidden from TalkBack semantic clicks during entry.
        rule.onNodeWithTag("body").assertDoesNotExist()
        // Physical touch on the visible header remains actionable during entry.
        rule.onRoot().performTouchInput { click(Offset(40f, 40f)) }
        rule.runOnIdle {
            assertEquals("Visible header accepts touch while semantics are gated", 1, headerTaps)
            assertEquals("Clipped body cannot activate during entry", 0, bodyTaps)
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithTag("body").performClick()
        rule.runOnIdle { assertEquals("Settled body restores semantics and accepts click", 1, bodyTaps) }
    }

    /** Reports one outlined AMOLED group with explicit [groupBounds] and a full body viewport. */
    private fun reportAmoledGroupRect(
        page: SettingsPageMorph,
        host: Rect,
        token: String,
        groupBounds: Rect,
    ) {
        val roundRect = RoundRect(Rect(0f, 0f, groupBounds.width, groupBounds.height), 20f, 20f)
        page.reportDestination(
            token,
            SettingsRouteEndpoint(token, "child", groupBounds, roundRect, Color.Black, Color.White, true, true),
        )
        page.reportViewport("v1", Rect(0f, host.top + 80f, host.right, host.bottom))
    }

    /** Builds one top-level bubble landing geometry for pointer visibility tests. */
    private fun bubbleGeometry(
        origin: Rect,
        cardBounds: Rect,
    ): SurfaceMorphGeometry =
        SurfaceMorphGeometry(
            origin = origin,
            card = SurfaceMorphCard(cardBounds, cardBounds, 16f, Color.Black, Color.White, 1f),
            control = ControlMorphSurface(Color.Gray, Color.White, 16f, 1f, 1f),
        )

    /** Reports one outlined AMOLED group and body viewport below the 80 px header. */
    private fun reportAmoledGroup(
        page: SettingsPageMorph,
        host: Rect,
        token: String,
    ) {
        val group = Rect(16f, host.top + 80f, 344f, host.top + 480f)
        val roundRect = RoundRect(Rect(0f, 0f, group.width, group.height), 20f, 20f)
        page.reportDestination(
            token,
            SettingsRouteEndpoint(token, "child", group, roundRect, Color.Black, Color.White, true, true),
        )
        page.reportViewport("v1", Rect(0f, host.top + 80f, 360f, host.bottom))
    }

    /** Begins an animated AMOLED page transition from a measured in-host origin rectangle. */
    private fun startAmoledTransition(
        morph: SettingsCardMorph,
        target: String,
        forward: Boolean,
    ) {
        val host = morph.hostBounds
        requireNotNull(morph.page).pendingOrigin = Rect(16f, host.top + 100f, 344f, host.top + 160f)
        assertTrue(morph.beginPage(target, forward = forward, animate = true))
    }
}

/** Stacked 80 dp header and 400 dp body tap targets for contour entry pointer tests. */
@androidx.compose.runtime.Composable
@Suppress("FunctionNaming")
private fun HeaderAndBodyBoxes(
    onHeader: () -> Unit,
    onBody: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(80.dp)
                .testTag("header")
                .clickable(onClick = onHeader),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(400.dp)
                .testTag("body")
                .clickable(onClick = onBody),
        )
    }
}

/** Tagged clickable box used by top-level bubble pointer gate tests. */
@androidx.compose.runtime.Composable
@Suppress("FunctionNaming")
private fun BubbleTapTarget(
    modifier: Modifier,
    tag: String,
    onClick: () -> Unit,
) {
    Box(modifier.testTag(tag).clickable(onClick = onClick))
}
