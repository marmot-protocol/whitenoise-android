package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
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
    private var draft by mutableStateOf(Triple(AnnotatedString(""), false, 300.dp))
    private var latest: Pair<ComposerDraftMeasurement, Int>? = null
    private val words = AnnotatedString("some ordinary words ".repeat(REPORTED_DRAFT_CHARS / 20))

    /** The reported draft is sized from its beginning, in both the editing and the compact layout. */
    @Test
    fun reportedDraftIsSizedFromItsBeginning() {
        for (startsEditing in listOf(true, false)) {
            val (measurement, windowHeight) = measuredDraft(words, startsEditing)
            val measured = measurement.layout.layoutInput.text.length
            assertTrue("laid out $measured characters", measured <= COMPOSER_MEASURED_PREFIX_CHARS * 2)
            assertTrue(measurement.layout.size.height >= windowHeight)
            assertTrue(measurement.crossoverLineCount >= COMPOSER_MULTILINE_CONTROL_LINES)
        }
    }

    /** One unbroken word and a draft of single-letter lines are bounded the same way. */
    @Test
    fun unbrokenAndLineHeavyDraftsAreBoundedToo() {
        for (text in listOf("x".repeat(REPORTED_DRAFT_CHARS), "a\n".repeat(REPORTED_DRAFT_CHARS / 2))) {
            val (measurement, windowHeight) = measuredDraft(AnnotatedString(text), startsEditing = true)
            assertTrue(measurement.layout.layoutInput.text.length <= COMPOSER_MEASURED_PREFIX_CHARS * 2)
            assertTrue(measurement.layout.size.height >= windowHeight)
        }
    }

    /** A draft of ordinary length is still laid out whole, so its height and line count are exact. */
    @Test
    fun ordinaryDraftIsLaidOutWhole() {
        val draft = words.subSequence(0, COMPOSER_MEASURED_PREFIX_CHARS)
        val (measurement, _) = measuredDraft(draft, startsEditing = true)
        assertEquals(draft, measurement.layout.layoutInput.text)
    }

    /** A beginning that leaves room keeps growing, up to the whole draft when nothing shorter fills it. */
    @Test
    fun beginningGrowsUntilItFillsTheHeight() {
        val lengths = mutableListOf<Int>()
        val measure = realMeasure(widthPx = 2_000)
        val whole = measure(words)
        val result =
            composerBoundedTextLayout(words, enoughHeightPx = whole.size.height + 1) { shown ->
                measure(shown).also { lengths += shown.length }
            }
        assertEquals(listOf(4_000, 8_000, 16_000, 32_000, 64_000, words.length), lengths)
        assertEquals(whole.size, result.size)
    }

    /** Composes the production measurement on a phone-width composer and returns it with the window height. */
    private fun measuredDraft(
        text: AnnotatedString,
        startsEditing: Boolean,
    ): Pair<ComposerDraftMeasurement, Int> {
        draft = Triple(text, startsEditing, 300.dp)
        if (latest == null) {
            composeRule.setContent {
                val (shown, editing, width) = draft
                latest =
                    rememberComposerDraftMeasurement(shown, style, width, width - 80.dp, editing, false) to
                    LocalWindowInfo.current.containerSize.height
            }
        }
        composeRule.waitForIdle()
        return checkNotNull(latest)
    }

    /** Returns a layout function backed by the platform text engine at [widthPx]. */
    private fun realMeasure(widthPx: Int): (AnnotatedString) -> TextLayoutResult {
        lateinit var measurer: TextMeasurer
        composeRule.setContent { measurer = rememberTextMeasurer(cacheSize = 0) }
        composeRule.waitForIdle()
        return { measurer.measure(it, style, constraints = Constraints(maxWidth = widthPx)) }
    }
}
