package dev.ipf.whitenoise.android.ui.common

import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                            items = listOf(WhiteNoiseMenuItem("Archive", onClick = { calls += "archive" })),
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

    /** The menu popup's window flags; the activity window is the other root. */
    private fun menuWindowFlags(): Int =
        rule
            .onAllNodes(isRoot())
            .fetchSemanticsNodes()
            .map { ((it.root as ViewRootForTest).view.rootView.layoutParams as WindowManager.LayoutParams) }
            .single { it.type == WindowManager.LayoutParams.TYPE_APPLICATION_PANEL }
            .flags

    @Test fun exitingMenuReturnsFocusAndTouchesToTheScreen() {
        show()
        open()
        rule.mainClock.advanceTimeBy(400)
        assertEquals(0, menuWindowFlags() and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        rule.onNodeWithText("Archive").performClick()
        rule.mainClock.advanceTimeByFrame()
        // The action already runs, so a field it focuses must not wait 230 ms for the fading menu's window.
        rule.onAllNodes(isRoot()).assertCountEquals(2)
        assertTrue(menuWindowFlags() and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
    }

    @Test fun tapDuringTheOpenAnimationReachesTheRow() {
        show()
        open()
        // About a third of the 280 ms open curve: the row is drawn under the finger but the motion has not settled.
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Archive").performClick()
        rule.runOnIdle { assertEquals(listOf("dismiss", "archive"), calls) }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle { assertEquals(listOf("dismiss", "archive"), calls) }
    }
}
