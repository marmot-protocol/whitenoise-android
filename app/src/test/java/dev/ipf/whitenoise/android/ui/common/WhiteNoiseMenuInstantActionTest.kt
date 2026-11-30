package dev.ipf.whitenoise.android.ui.common

import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A menu row acts on the tap: its action does not wait for the exit, and the open animation does not drop it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class WhiteNoiseMenuInstantActionTest {
    @get:Rule val rule = createComposeRule()
    private val expanded = mutableStateOf(false)
    private val calls = mutableListOf<String>()

    private fun show() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    Box {
                        WhiteNoiseDropdownMenu(
                            expanded = expanded.value,
                            onDismissRequest = {
                                calls += "dismiss"
                                expanded.value = false
                            },
                            items =
                                listOf(
                                    WhiteNoiseMenuItem("Archive", onClick = { calls += "archive" }),
                                    WhiteNoiseMenuItem("Delete", onClick = { calls += "delete" }),
                                ),
                        )
                    }
                }
            }
        }
    }

    private fun open() =
        rule.runOnIdle {
            expanded.value = true
            androidx.compose.runtime.snapshots.Snapshot
                .sendApplyNotifications()
        }

    @Test fun actionRunsOnTheTapWhileTheMenuExitsAndOnlyOnce() {
        show()
        open()
        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithText("Archive").performClick()
        // The close animation is 230 ms; the click itself advances the paused clock by a single input frame.
        rule.runOnIdle { assertEquals(listOf("dismiss", "archive"), calls) }
        rule.mainClock.advanceTimeByFrame()
        rule.onAllNodes(isRoot()).assertCountEquals(2)
        rule.mainClock.advanceTimeBy(800)
        rule.onAllNodes(isRoot()).assertCountEquals(1)
        rule.runOnIdle { assertEquals(listOf("dismiss", "archive"), calls) }
    }

    private fun popupWindowFlags(): Int {
        val popup = checkNotNull(rule.onNode(isPopup()).fetchSemanticsNode().root as? View).rootView
        return (popup.layoutParams as WindowManager.LayoutParams).flags
    }

    @Test fun exitingMenuReturnsFocusAndTouchesToTheScreen() {
        show()
        open()
        rule.mainClock.advanceTimeBy(400)
        val retired = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        assertEquals(0, popupWindowFlags() and retired)
        rule.onNodeWithText("Archive").performClick()
        rule.mainClock.advanceTimeByFrame()
        // The action already runs, so a field it focuses and taps under the fading menu must not wait 230 ms for it.
        rule.onAllNodes(isRoot()).assertCountEquals(2)
        assertEquals(retired, popupWindowFlags() and retired)
    }

    @Test fun tapDuringTheOpenAnimationReachesTheRow() {
        show()
        open()
        // About a third of the 280 ms open curve: the menu is still scaling, so the lower row is drawn above its
        // settled place. The tap lands where it is drawn and reaches that row, not its neighbour.
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Delete").performClick()
        rule.runOnIdle { assertEquals(listOf("dismiss", "delete"), calls) }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle { assertEquals(listOf("dismiss", "delete"), calls) }
    }
}
