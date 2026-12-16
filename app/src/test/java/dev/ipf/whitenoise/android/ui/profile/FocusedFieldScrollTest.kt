package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.FocusedFieldScroll
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.formViewport
import dev.ipf.whitenoise.android.ui.common.rememberFocusedFieldScroll
import dev.ipf.whitenoise.android.ui.common.trackedField
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Replays footer movement one frame at a time so a delayed caret scroll cannot hide a clipped field. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FocusedFieldScrollTest {
    @get:Rule val composeRule = createComposeRule()
    private val height = mutableStateOf(420.dp)
    private val viewportFocus = FocusRequester()
    private lateinit var form: FocusedFieldScroll

    /** Save can rise in small or large steps and pause between steps. No extra scroll should follow. */
    @Test fun focusedNameStaysWholeOnEveryResizeFrame() {
        showForm()
        val name = composeRule.onNodeWithTag("name").performClick().assertIsFocused()
        val initial = name.fetchSemanticsNode().boundsInRoot
        composeRule.mainClock.autoAdvance = false
        for (next in listOf(300.dp, 238.dp, 225.dp, 160.dp, 159.dp)) {
            resize(next)
            val visible = name.fetchSemanticsNode().boundsInRoot
            val bottom =
                composeRule
                    .onNodeWithTag("viewport")
                    .fetchSemanticsNode()
                    .boundsInRoot.bottom
            assertEquals(initial.height, visible.height, 1f)
            assertEquals(minOf(initial.bottom, bottom), visible.bottom, 1f)
        }
        val settled = name.fetchSemanticsNode().boundsInRoot
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(settled, name.fetchSemanticsNode().boundsInRoot)
        resize(420.dp)
        assertEquals(settled, name.fetchSemanticsNode().boundsInRoot)
    }

    /** Keyboard Next changes the field that must move with the footer. */
    @Test fun resizingTracksTheNewFocusOwner() {
        showForm()
        composeRule.onNodeWithTag("name").performClick().assertIsFocused()
        val address = composeRule.onNodeWithTag("address").performClick().assertIsFocused()
        val full = address.fetchSemanticsNode().boundsInRoot.height
        composeRule.mainClock.autoAdvance = false
        resize(235.dp)
        assertEquals(full, address.fetchSemanticsNode().boundsInRoot.height, 1f)
    }

    /** With focus gone, shrinking the form leaves the reader's scroll position alone. */
    @Test fun losingFocusReleasesTheAnchor() {
        showForm()
        val name = composeRule.onNodeWithTag("name").performClick().assertIsFocused()
        // In this Robolectric fixture the Name field stays focused after clearFocus() and idle.
        // Move focus outside the scroll to exercise the production loss of the anchor.
        composeRule.runOnIdle { viewportFocus.requestFocus() }
        composeRule.onNodeWithTag("viewport").assertIsFocused()
        name.assertIsNotFocused()
        val before = composeRule.runOnIdle { form.state.value }
        resize(155.dp)
        composeRule.runOnIdle { assertEquals(before, form.state.value) }
    }

    /** Advance just the frame that applies the new available height. */
    private fun resize(next: Dp) {
        composeRule.runOnUiThread { height.value = next }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** A profile with two decorated fields and enough content below them for a full scroll. */
    private fun showForm() {
        composeRule.setUiOtherContent {
            form = rememberFocusedFieldScroll()
            Box(
                Modifier
                    .height(height.value)
                    .testTag("viewport")
                    .focusRequester(viewportFocus)
                    .focusable(),
            ) {
                val viewport = Modifier.fillMaxSize().formViewport(form)
                Column(viewport.whiteNoiseVerticalScroll(form.state, fadeEnabled = false)) {
                    Spacer(Modifier.height(180.dp))
                    WhiteNoiseTextField(
                        state = rememberTextFieldState("Alice"),
                        modifier = Modifier.trackedField(form).testTag("name"),
                        label = { Text("Name") },
                        emojiAction = true,
                        lineLimits = TextFieldLineLimits.SingleLine,
                    )
                    Spacer(Modifier.height(24.dp))
                    WhiteNoiseTextField(
                        state = rememberTextFieldState("alice@example.org"),
                        modifier = Modifier.trackedField(form).testTag("address"),
                        label = { Text("Address") },
                        supportingText = { Text("Verification") },
                        lineLimits = TextFieldLineLimits.SingleLine,
                    )
                    Spacer(Modifier.height(350.dp))
                }
            }
        }
    }
}
