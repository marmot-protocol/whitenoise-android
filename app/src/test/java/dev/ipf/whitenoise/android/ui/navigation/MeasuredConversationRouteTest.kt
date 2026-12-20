package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise the live route renderer, not a second animation or screenshot implementation. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MeasuredConversationRouteTest {
    @get:Rule val rule = createComposeRule()

    /** Interrupted conversation entry accepts taps on the entering route and reverses cleanly on Back. */
    @Test
    // Keep the interrupted transition and its input/visual assertions in one chronological fixture.
    @Suppress("LongMethod")
    fun interruptedEntranceRetainsItsVisibleContainerAndAcceptsEnteringTaps() {
        val route = mutableStateOf<String?>(null)
        val clickedDestinations = mutableListOf<String?>()
        var committedRoute: String? = "not committed"
        rule.mainClock.autoAdvance = false
        rule.setContent {
            SideEffect { committedRoute = route.value }
            ConversationRouteAnimatedContent(
                transition = rememberConversationRouteTransition(route.value, suppressMotion = false),
                routeForwardDirection = 1,
                suppressMotion = false,
                contentKey = { it ?: "list" },
                activatingBounds = { if (it != null) Rect(210f, 340f, 330f, 392f) else null },
            ) { destination ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(if (destination == null) Color.Red else Color.Blue)
                        .clickable { clickedDestinations += destination },
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(PaddingValues(top = 80.dp))
                            .conversationRouteBodyMotion(),
                    )
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle {
            route.value = "chat"
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(64)
        val before = bluePixels()
        assertTrue(
            "Incoming conversation must grow above the live list (blue pixels=$before)",
            before in 1 until 360 * 780,
        )
        // Entering destination accepts taps immediately; the departing list never receives them.
        rule.onRoot().performTouchInput { click(Offset(2f, 2f)) }
        rule.runOnIdle { assertEquals(listOf("chat"), clickedDestinations) }
        // Input injection advances the main clock for its event timestamps, even when
        // autoAdvance is false. Reverse from the actually rendered pre-Back area.
        val immediatelyBeforeBack = bluePixels()
        rule.runOnIdle {
            route.value = null
            Snapshot.sendApplyNotifications()
        }
        // A clock tick delivers animation work before the pending composition commits.
        // Start the reversal assertion at the observed Back commit, not that last entry tick.
        repeat(4) { if (committedRoute != null) rule.mainClock.advanceTimeByFrame() }
        assertEquals("Back must commit", null, committedRoute)
        var previous = bluePixels()
        assertTrue(
            "Back must retain a partial conversation (before=$immediatelyBeforeBack, after=$previous)",
            previous in 1 until 360 * 780,
        )
        repeat(6) {
            rule.mainClock.advanceTimeByFrame()
            val after = bluePixels()
            assertTrue("Committed Back must never keep growing (before=$previous, after=$after)", after <= previous)
            previous = after
        }
        rule.mainClock.advanceTimeBy(400)
        assertEquals(0, bluePixels())
    }

    /**
     * Pressing Back from a conversation opened from a chat row keeps incoming Chats rows inert while they are still
     * transparent behind the fading transcript, then accepts a tap at the same position as soon as the rows appear.
     */
    @Test
    fun backFromConversationIgnoresTapsWhileIncomingChatsBodyIsTransparentThenAcceptsOnceVisible() {
        val route = mutableStateOf<String?>("chat-a")
        val clickedBodyRoutes = mutableListOf<String?>()
        lateinit var transition: ConversationRouteTransition<String?>
        rule.mainClock.autoAdvance = false
        rule.setContent {
            transition = rememberConversationRouteTransition(route.value, suppressMotion = false)
            ConversationRouteAnimatedContent(
                transition = transition,
                routeForwardDirection = 1,
                suppressMotion = false,
                contentKey = { it ?: "list" },
                activatingBounds = { if (it != null) Rect(0f, 200f, 360f, 272f) else null },
            ) { destination ->
                Box(Modifier.fillMaxSize().background(if (destination == null) Color.Red else Color.Blue)) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(PaddingValues(top = 80.dp))
                            .conversationRouteBodyMotion()
                            .clickable { clickedBodyRoutes += destination },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        assertEquals(1f, transition.visibility.value, 0f)
        rule.runOnIdle {
            route.value = null
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(16)
        val earlyVisibility = transition.visibility.value
        assertTrue(
            "Expected departing transcript still visible (visibility=$earlyVisibility)",
            earlyVisibility > 0.5f && nativePageBodyPresence(earlyVisibility, destination = false) <= 0f,
        )
        // Tapping over the still-visible transcript must not trigger a transparent Chats row underneath.
        val bodyTapPoint = Offset(180f, 320f)
        rule.onRoot().performTouchInput { click(bodyTapPoint) }
        rule.runOnIdle { assertEquals(emptyList<String?>(), clickedBodyRoutes) }
        // Advance until the incoming Chats body becomes visible (still before full settlement), then tap again.
        repeat(20) {
            if (nativePageBodyPresence(transition.visibility.value, destination = false) <= 0f) {
                rule.mainClock.advanceTimeByFrame()
            }
        }
        val visiblePresence = nativePageBodyPresence(transition.visibility.value, destination = false)
        assertTrue(
            "Incoming Chats rows must become visible during Back (visibility=${transition.visibility.value})",
            visiblePresence > 0f && transition.visibility.value > 0f,
        )
        rule.onRoot().performTouchInput { click(bodyTapPoint) }
        rule.runOnIdle { assertEquals(listOf<String?>(null), clickedBodyRoutes) }
    }

    private fun bluePixels(): Int {
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        var blue = 0f
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                blue += pixels[x, y].blue
            }
        }
        return blue.toInt()
    }
}
