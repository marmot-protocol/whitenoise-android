package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Fading speech pages keep their visuals while only the visible destination can accept input. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SpeechChoicePageTransitionTest {
    @get:Rule val rule = createComposeRule()

    /** Entering pages start fading in immediately without an artificial entry delay. */
    @Test
    fun pageEntryFadeStartsWithoutEntryDelay() {
        assertEquals("PageEntryFade must not delay entering pages", 0, PageEntryFade.delay)
        val leaving = TargetBasedAnimation(PageExitFade, Float.VectorConverter, 1f, 0f)
        val entering = TargetBasedAnimation(PageEntryFade, Float.VectorConverter, 0f, 1f)
        assertEquals(1f, leaving.getValueFromNanos(0L), 0.001f)
        assertEquals(0f, entering.getValueFromNanos(0L), 0.001f)
        assertTrue(
            "Entering page must begin fading in immediately",
            entering.getValueFromNanos(16_000_000L) > 0f,
        )
        assertEquals(1f, entering.getValueFromNanos(APP_MOTION_OPEN_MILLIS * 1_000_000L), 0.001f)
    }

    /** Departing pages clear semantics and ignore clicks while the entering page becomes usable at once. */
    @Test
    fun outgoingChoiceListAndEditorPagesIgnoreClicksAndClearSemantics() {
        val showingEditor = mutableStateOf(false)
        var presetClicks = 0
        var dismissals = 0
        mountDialog(showingEditor, onPreset = { presetClicks++ }, onDismiss = { dismissals++ })
        rule.onNodeWithTag("speech.choice.0").assertIsDisplayed()
        rule.onNode(hasScrollAction()).assertExists()
        val dialogBounds = rule.onNode(isDialog()).fetchSemanticsNode().boundsInRoot
        val selectedRowBounds = rule.onNodeWithTag("speech.choice.0").fetchSemanticsNode().boundsInRoot
        val unselectedRowBounds = rule.onNodeWithTag("speech.choice.1").fetchSemanticsNode().boundsInRoot
        val presetLocal = selectedRowBounds.center - dialogBounds.topLeft
        val sampleX = (selectedRowBounds.right - dialogBounds.left - 16f).toInt()
        val selectedY = (selectedRowBounds.center.y - dialogBounds.top).toInt()
        val unselectedY = (unselectedRowBounds.center.y - dialogBounds.top).toInt()
        val restingPixels = rule.onNode(isDialog()).captureToImage().toPixelMap()
        val selectedFill = restingPixels[sampleX, selectedY]
        val unselectedFill = restingPixels[sampleX, unselectedY]
        assertNotEquals("selected choice row must render a distinct selection fill", unselectedFill, selectedFill)

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("speech.choice.1").performClick()
            val firstTransitionPixels = rule.onNode(isDialog()).captureToImage().toPixelMap()
            assertEquals(
                "departing selected row must keep its selection fill at the first transition frame",
                selectedFill,
                firstTransitionPixels[sampleX, selectedY],
            )
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag("speech.editor.body").assertIsDisplayed()
            rule.onNodeWithTag("speech.choice.0").assertDoesNotExist()
            rule.onNodeWithTag("speech.choice.list").assertDoesNotExist()
            rule.onNode(hasScrollAction()).assertDoesNotExist()
            rule.onNode(isDialog()).performTouchInput { click(presetLocal) }
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("departing preset row must not fire during transition", 0, presetClicks)
            assertEquals("departing preset tap must not dismiss dialog", 0, dismissals)
            rule.onNodeWithTag("speech.editor.body").assertIsDisplayed()

            rule.onNodeWithTag("speech.editor.back").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag("speech.editor.body").assertDoesNotExist()
            rule.onNodeWithTag("speech.choice.0").assertIsDisplayed()
            rule.onNode(hasScrollAction()).assertExists()
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            rule.onNodeWithTag("speech.choice.0").assertIsDisplayed()
            rule.onNode(hasScrollAction()).assertExists()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** A disabled transition must make the new page accessible on its first frame. */
    @Test
    fun motionDisabledExposesTheDestinationWithoutWaitingForTheFade() {
        mountDialog(mutableStateOf(false), onPreset = {}, onDismiss = {}, motion = false)
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("speech.choice.1").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag("speech.editor.body").assertIsDisplayed()
            rule.onNodeWithTag("speech.editor.back").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag("speech.choice.0").assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** A choice page without its own match rule finds an accented name by its plain spelling. */
    @Test
    fun defaultSearchIgnoresAccents() {
        rule.setContent {
            WhiteNoiseTheme {
                WhiteNoiseChoicePage(
                    title = "Voice",
                    choices = listOf("José", "Maria").map { WhiteNoisePageChoice(value = it, title = it) },
                    selected = "Maria",
                    onSelect = {},
                    onDismiss = {},
                    searchPlaceholder = "Search",
                )
            }
        }
        rule.onNodeWithTag(WHITE_NOISE_CHOICE_PAGE_SEARCH_TAG).performTextReplacement("jose")
        rule.onNodeWithTag("choice_page.row.1").assertDoesNotExist()
        rule.onNodeWithTag("choice_page.row.0").assertIsDisplayed()
    }

    private fun mountDialog(
        showingEditor: MutableState<Boolean>,
        onPreset: () -> Unit,
        onDismiss: () -> Unit,
        motion: Boolean = true,
    ) {
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                    val editor =
                        if (showingEditor.value) {
                            SpeechChoiceEditor(
                                title = "Custom speed",
                                onBack = { showingEditor.value = false },
                                content = {
                                    Box(Modifier.fillMaxWidth().height(48.dp).testTag("speech.editor.body")) {
                                        Text("Editor body")
                                    }
                                },
                                confirm = { TextButton(onClick = {}) { Text("Apply") } },
                            )
                        } else {
                            null
                        }
                    val extraChoices =
                        (2..13).map { idx ->
                            SpeechChoice(title = "Preset $idx", selected = false, onClick = onPreset)
                        }
                    SpeechChoiceDialog(
                        title = "Speech rate",
                        choices =
                            listOf(
                                SpeechChoice(title = "Normal", selected = true, onClick = onPreset),
                                SpeechChoice(
                                    title = "Custom",
                                    selected = false,
                                    keepOpen = true,
                                    onClick = { showingEditor.value = true },
                                ),
                            ) + extraChoices,
                        onDismiss = onDismiss,
                        editor = editor,
                    )
                }
            }
        }
        rule.waitForIdle()
    }
}
