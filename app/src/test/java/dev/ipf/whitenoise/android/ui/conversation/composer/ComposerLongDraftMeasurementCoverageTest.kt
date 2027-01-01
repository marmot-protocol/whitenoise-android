package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val REPORTED_DRAFT_CHARS = 75_000

/** Sizing the composer never lays out more of a very long draft than the window can show (#6461). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerLongDraftMeasurementCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val style = TextStyle(fontSize = 16.sp, lineHeight = 24.sp)
    private val windowHeightPx = 900
    private val measurer by lazy { realMeasurer() }
    private val words = AnnotatedString("some ordinary words ".repeat(REPORTED_DRAFT_CHARS / 20))

    /** The reported draft is sized from its beginning, in both the editing and the compact layout. */
    @Test
    fun reportedDraftIsSizedFromItsBeginning() {
        for (startsEditing in listOf(true, false)) {
            val measurement = measuredDraft(words, startsEditing)
            val measured = measurement.layout.layoutInput.text.length
            assertTrue("laid out $measured characters", measured <= COMPOSER_MEASURED_PREFIX_CHARS * 2)
            assertTrue(measurement.layout.size.height >= windowHeightPx)
            assertTrue(measurement.crossoverLineCount >= COMPOSER_MULTILINE_CONTROL_LINES)
        }
    }

    /** One unbroken word and a draft of single-letter lines are bounded the same way. */
    @Test
    fun unbrokenAndLineHeavyDraftsAreBoundedToo() {
        for (text in listOf("x".repeat(REPORTED_DRAFT_CHARS), "a\n".repeat(REPORTED_DRAFT_CHARS / 2))) {
            val measurement = measuredDraft(AnnotatedString(text), startsEditing = true)
            assertTrue(measurement.layout.layoutInput.text.length <= COMPOSER_MEASURED_PREFIX_CHARS * 2)
            assertTrue(measurement.layout.size.height >= windowHeightPx)
        }
    }

    /** A draft of ordinary length is still laid out whole, so its height and line count are exact. */
    @Test
    fun ordinaryDraftIsLaidOutWhole() {
        val draft = words.subSequence(0, COMPOSER_MEASURED_PREFIX_CHARS)
        val measurement = measuredDraft(draft, startsEditing = true)
        assertEquals(draft, measurement.layout.layoutInput.text)
    }

    /** A beginning that leaves room keeps growing, up to the whole draft when nothing shorter fills it. */
    @Test
    fun beginningGrowsUntilItFillsTheHeight() {
        val lengths = mutableListOf<Int>()
        val measure = { shown: AnnotatedString ->
            measurer.measure(shown, style, constraints = Constraints(maxWidth = 2_000))
        }
        val whole = measure(words)
        val result =
            composerBoundedTextLayout(words, enoughHeightPx = whole.size.height + 1) { shown ->
                measure(shown).also { lengths += shown.length }
            }
        assertEquals(listOf(4_000, 8_000, 16_000, 32_000, 64_000, words.length), lengths)
        assertEquals(whole.size, result.size)
    }

    /** Runs the production measurement for a phone-width composer in a window [windowHeightPx] tall. */
    private fun measuredDraft(
        text: AnnotatedString,
        startsEditing: Boolean,
    ): ComposerDraftMeasurement =
        composerDestinationTextLayout(
            measurer = measurer,
            text = text,
            style = style,
            editingWidthPx = 300,
            compactWidthPx = 220,
            startsEditing = startsEditing,
            multilineControlsSuppressed = false,
            enoughHeightPx = windowHeightPx,
        )

    /** Returns a measurer backed by the platform text engine. */
    private fun realMeasurer(): TextMeasurer {
        lateinit var measurer: TextMeasurer
        composeRule.setContent { measurer = rememberTextMeasurer(cacheSize = 0) }
        composeRule.waitForIdle()
        return measurer
    }
}
