package dev.ipf.whitenoise.android.ui.navigation

import android.app.NotificationManager
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.StickyFormActionBar
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Uses a production footer so omitting its registration fails the shell placement contract. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class FloatingDictationBottomObstacleCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Releases an outgoing route obstacle while retaining its visible transition layout. */
    @Test fun retainedOutgoingAnchorReleasesObstacleOnOwnershipChange() {
        val anchor = FloatingDictationAnchor()
        val current = mutableStateOf(true)
        var incomingTop = 0f
        composeRule.setContent {
            CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                Box(Modifier.size(240.dp, 420.dp)) {
                    CompositionLocalProvider(LocalControlHandoffEndpointCurrent provides current.value) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .size(240.dp, 160.dp)
                                .testTag("retained.outgoing")
                                .floatingDictationAnchor(),
                        )
                    }
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .size(240.dp, 48.dp)
                            .floatingDictationAnchor()
                            .onPlaced { incomingTop = it.boundsInWindow().top },
                    )
                }
            }
        }
        val outgoing = composeRule.onNodeWithTag("retained.outgoing")
        val bounds = outgoing.fetchSemanticsNode().boundsInRoot
        composeRule.runOnIdle { assertTrue(requireNotNull(anchor.topInWindow) < incomingTop) }
        composeRule.runOnIdle { current.value = false }
        outgoing.assertIsDisplayed()
        assertEquals(bounds, outgoing.fetchSemanticsNode().boundsInRoot)
        composeRule.runOnIdle { assertEquals(incomingTop, requireNotNull(anchor.topInWindow), 0.5f) }
    }

    /** Retires an outgoing footer clip and scroll owner without removing its rendered layout. */
    @Test fun retainedOutgoingFooterKeepsLayoutButReleasesScrollOwnership() {
        val anchor = FloatingDictationAnchor()
        val current = mutableStateOf(true)
        var incomingTop = 0f
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.size(240.dp, 100.dp)) {
                        FloatingDictationLayout(
                            anchor = anchor,
                            content = {
                                Box(Modifier.fillMaxSize()) {
                                    CompositionLocalProvider(
                                        LocalControlHandoffEndpointCurrent provides current.value,
                                    ) {
                                        SettingsBottomAction(
                                            Modifier.align(Alignment.BottomCenter).testTag("retained.footer"),
                                        ) {
                                            repeat(3) { index ->
                                                Button(onClick = {}, modifier = Modifier.height(48.dp)) {
                                                    Text("Retained action $index")
                                                }
                                            }
                                        }
                                    }
                                    Box(
                                        Modifier
                                            .align(Alignment.BottomCenter)
                                            .size(240.dp, 8.dp)
                                            .floatingDictationAnchor()
                                            .onPlaced { incomingTop = it.boundsInWindow().top },
                                    )
                                }
                            },
                            control = { Box(Modifier.size(168.dp, 48.dp)) },
                        )
                    }
                }
            }
        }
        val footer = composeRule.onNodeWithTag("retained.footer")
        val bounds = footer.fetchSemanticsNode().boundsInRoot
        composeRule.runOnIdle {
            assertTrue(anchor.scrollingCapsule != null)
            assertTrue(anchor.scrollingState != null)
            current.value = false
        }
        footer.assertIsDisplayed()
        assertEquals(bounds, footer.fetchSemanticsNode().boundsInRoot)
        composeRule.runOnIdle {
            assertEquals(incomingTop, requireNotNull(anchor.topInWindow), 0.5f)
            assertNull(anchor.scrollingCapsule)
            assertNull(anchor.scrollingState)
        }
    }

    /** A tall/wrapped footer keeps its actual actions below the real measured capsule. */
    @Test fun productionFooterRegistersItsWholeAreaAndDisposesIt() {
        val anchor = FloatingDictationAnchor()
        val visible = mutableStateOf(true)
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.size(240.dp, 420.dp)) {
                        FloatingDictationLayout(
                            anchor = anchor,
                            content = {
                                Box(Modifier.fillMaxSize()) {
                                    if (visible.value) {
                                        SettingsBottomAction(Modifier.align(Alignment.BottomCenter)) {
                                            repeat(3) { index -> Button(onClick = {}) { Text("Action $index") } }
                                        }
                                    }
                                }
                            },
                            control = { Box(Modifier.size(168.dp, 48.dp).testTag("capsule")) },
                        )
                    }
                }
            }
        }
        val capsule = composeRule.onNodeWithTag("capsule").fetchSemanticsNode().boundsInRoot
        val firstAction = composeRule.onNodeWithText("Action 0").fetchSemanticsNode().boundsInRoot
        assertTrue(capsule.bottom <= firstAction.top)
        composeRule.runOnIdle { visible.value = false }
        composeRule.runOnIdle {
            assertNull(anchor.topInWindow)
            assertNull(anchor.scrollingCapsule)
        }
    }

    /** The Share-style footer registers its complete area and retires the obstacle when removed. */
    @Test fun stickyFormActionBarRegistersItsWholeAreaAndDisposesIt() {
        val anchor = FloatingDictationAnchor()
        val visible = mutableStateOf(true)
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.size(240.dp, 420.dp)) {
                        FloatingDictationLayout(
                            anchor = anchor,
                            content = {
                                Box(Modifier.fillMaxSize()) {
                                    if (visible.value) {
                                        StickyFormActionBar(
                                            Modifier.align(Alignment.BottomCenter).floatingDictationFooter(),
                                        ) { Button(onClick = {}) { Text("Save") } }
                                    }
                                }
                            },
                            control = { Box(Modifier.size(168.dp, 48.dp).testTag("capsule")) },
                        )
                    }
                }
            }
        }
        val capsule = composeRule.onNodeWithTag("capsule").fetchSemanticsNode().boundsInRoot
        val save = composeRule.onNodeWithText("Save").fetchSemanticsNode().boundsInRoot
        assertTrue(capsule.bottom <= save.top)
        composeRule.runOnIdle { visible.value = false }
        composeRule.runOnIdle {
            assertNull(anchor.topInWindow)
            assertNull(anchor.scrollingCapsule)
        }
    }

    /** The Share-style footer leaves the screen background visible beside the button and behind navigation. */
    @Test fun formRailLeavesNavigationInsetPaintToTheScreen() {
        assertInsetPaint(settings = false, expectedInsetColor = Color.Red)
    }

    /** The full-width settings rail continues to paint behind system navigation. */
    @Test fun settingsRailPaintIncludesTheConsumedNavigationInset() {
        assertInsetPaint(settings = true, expectedInsetColor = Color.Green)
    }

    /** Both rails keep the action above the inset, with independently checked paint ownership. */
    private fun assertInsetPaint(
        settings: Boolean,
        expectedInsetColor: Color,
    ) {
        lateinit var view: View
        val anchor = FloatingDictationAnchor()
        composeRule.setContent {
            view = LocalView.current
            MaterialTheme(colorScheme = lightColorScheme(surface = Color.Green, surfaceTint = Color.Green)) {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    // Paint is checked at the window edge where the synthetic navigation bar actually sits.
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.size(240.dp, 420.dp).background(Color.Red).testTag("paint")) {
                            FloatingDictationLayout(
                                anchor = anchor,
                                content = {
                                    Box(Modifier.fillMaxSize()) {
                                        if (settings) {
                                            SettingsBottomAction(Modifier.align(Alignment.BottomCenter)) {
                                                Button(onClick = {}) { Text("Save") }
                                            }
                                        } else {
                                            StickyFormActionBar(
                                                Modifier.align(Alignment.BottomCenter).floatingDictationFooter(),
                                            ) { Button(onClick = {}) { Text("Save") } }
                                        }
                                    }
                                },
                                control = { Box(Modifier.size(168.dp, 48.dp).testTag("capsule")) },
                            )
                        }
                    }
                }
            }
        }
        composeRule.runOnUiThread {
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 48))
                    .setVisible(WindowInsetsCompat.Type.navigationBars(), true)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        }
        composeRule.waitForIdle()
        val root = composeRule.onNodeWithTag("paint")
        val save = composeRule.onNodeWithText("Save").fetchSemanticsNode().boundsInRoot
        assertTrue(save.bottom <= root.fetchSemanticsNode().boundsInRoot.bottom - 48)
        val pixels = root.captureToImage().toPixelMap()
        val insetPixel = pixels[pixels.width / 2, pixels.height - 10]
        assertEquals("the expected surface must paint behind system navigation", expectedInsetColor, insetPixel)
        if (!settings) {
            val footerEdgePixel = pixels[2, pixels.height - 48 - 22]
            assertEquals("the button footer must show the screen background", Color.Red, footerEdgePixel)
        }
    }

    /** The shell-edge capsule stays painted and reachable when adaptive actions occupy a narrower centered pane. */
    @Test
    @Config(qualifiers = "en-w1200dp-h780dp-mdpi")
    fun wideShortSettingsFooterKeepsTheCapsuleInsideItsFullWidthViewport() {
        val anchor = FloatingDictationAnchor()
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.size(1200.dp, 100.dp).testTag("wide.root")) {
                        FloatingDictationLayout(
                            anchor = anchor,
                            content = {
                                Box(Modifier.fillMaxSize()) {
                                    SettingsBottomAction(Modifier.align(Alignment.BottomCenter)) {
                                        repeat(3) { index ->
                                            Button(onClick = {}, modifier = Modifier.height(48.dp)) {
                                                Text("Wide action $index")
                                            }
                                        }
                                    }
                                }
                            },
                            control = {
                                Box(Modifier.size(168.dp, 48.dp).background(Color.Green).testTag("wide.capsule"))
                            },
                        )
                    }
                }
            }
        }
        val root = composeRule.onNodeWithTag("wide.root")
        val rootBounds = root.fetchSemanticsNode().boundsInRoot
        val capsule =
            composeRule
                .onNodeWithTag("wide.capsule")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        composeRule.runOnIdle {
            assertEquals(rootBounds.width, requireNotNull(anchor.scrollingCapsule).second.width, 0.5f)
        }
        val pixels = root.captureToImage().toPixelMap()
        val painted =
            pixels[(capsule.center.x - rootBounds.left).toInt(), (capsule.center.y - rootBounds.top).toInt()]
        assertTrue(
            "the capsule must be painted outside the adaptive action pane",
            painted.green > 0.9f && painted.red < 0.1f,
        )
        composeRule.onNodeWithText("Wide action 2").performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(requireNotNull(anchor.scrollingState).value > 0) }
    }

    /** Notification recovery remains reachable without taking the entire compact action viewport. */
    @Test fun deniedNotificationsKeepBothTheActionAreaAndSettingsReachable() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.size(280.dp, 140.dp)) {
                    DictationNoticeRegion(showNotice = true) {
                        Box(Modifier.fillMaxSize().testTag("actionArea"))
                    }
                }
            }
        }
        composeRule.onNodeWithText("Open settings").performScrollTo().assertIsDisplayed()
        val area =
            composeRule
                .onNodeWithTag("actionArea")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val settings = composeRule.onNodeWithText("Open settings").fetchSemanticsNode().boundsInRoot
        assertTrue("keep a full-size action available", area.height >= 48f)
        assertTrue("settings must not cover selection", area.bottom <= settings.top)
    }

    /** A panel ending above the window bottom only loses the part the keyboard actually covers. */
    @Test fun partialKeyboardOverlapKeepsTheActionAboveTheKeyboardAndBelowTheCapsule() {
        lateinit var view: View
        val anchor = FloatingDictationAnchor()
        composeRule.setContent {
            view = LocalView.current
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(240.dp, 420.dp).testTag("panel")) {
                            FloatingDictationLayout(
                                anchor = anchor,
                                content = {
                                    Box(Modifier.fillMaxSize()) {
                                        SettingsBottomAction(Modifier.align(Alignment.BottomCenter)) {
                                            Button(onClick = {}, modifier = Modifier.height(48.dp)) { Text("Save") }
                                        }
                                    }
                                },
                                control = { Box(Modifier.size(168.dp, 48.dp).testTag("capsule")) },
                            )
                        }
                    }
                }
            }
        }
        val panel = composeRule.onNodeWithTag("panel").fetchSemanticsNode().boundsInWindow
        val keyboardTop = panel.bottom.toInt() - 80
        composeRule.runOnIdle {
            val bottom = view.rootView.height - keyboardTop
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, bottom))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        }
        val action =
            composeRule
                .onNodeWithText("Save")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val capsule =
            composeRule
                .onNodeWithTag("capsule")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        assertTrue("action must clear the keyboard", action.bottom <= keyboardTop)
        assertTrue("capsule must clear the action", capsule.bottom <= action.top)
        assertTrue("footer should use the visible panel", action.top > panel.center.y)
    }

    /** Short windows scroll full-size controls together instead of giving actions a zero-height viewport. */
    @Test fun shortWindowSharesScrollOwnershipAndKeepsLastActionReachable() {
        val anchor = FloatingDictationAnchor()
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    Box(Modifier.size(240.dp, 100.dp)) {
                        FloatingDictationLayout(
                            anchor = anchor,
                            content = {
                                Box(Modifier.fillMaxSize()) {
                                    SettingsBottomAction(Modifier.align(Alignment.BottomCenter)) {
                                        repeat(3) { index ->
                                            Button(onClick = {}, modifier = Modifier.height(48.dp)) {
                                                Text("Action $index")
                                            }
                                        }
                                    }
                                }
                            },
                            control = { Box(Modifier.size(168.dp, 48.dp).testTag("capsule")) },
                        )
                    }
                }
            }
        }
        composeRule.runOnIdle { assertTrue(anchor.scrollingState != null) }
        composeRule.onNodeWithText("Action 2").performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(requireNotNull(anchor.scrollingState).value > 0) }
    }
}
