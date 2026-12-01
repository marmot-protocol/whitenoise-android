package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationVibrationPatternDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** Every pattern is listed with its own labelled preview button. */
    @Test
    fun pickerShowsEveryChoiceAndAccessiblePreviewActions() {
        render()

        ConversationVibrationPattern.entries.forEach { pattern ->
            val label = label(pattern)
            composeRule.onNodeWithText(label).assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.preview_vibration_pattern, label))
                .assertIsDisplayed()
        }
    }

    /** Choosing a pattern and pressing Save returns that pattern. */
    @Test
    fun saveReturnsTheNewSelection() {
        var selected: ConversationVibrationPattern? = null
        render { selected = it }

        composeRule.onNodeWithText(label(ConversationVibrationPattern.DOUBLE)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.save)).performClick()

        composeRule.runOnIdle { assertEquals(ConversationVibrationPattern.DOUBLE, selected) }
    }

    /** In a short landscape window at 200% text the last pattern and its preview scroll into reach and save. */
    @Test
    @Config(qualifiers = "en-w640dp-h320dp")
    fun shortWindowAtLargeTextScrollsToTheLastPattern() {
        var selected: ConversationVibrationPattern? = null
        render(fontScale = 2f) { selected = it }
        val last = label(ConversationVibrationPattern.LONG)

        composeRule
            .onNodeWithContentDescription(context.getString(R.string.preview_vibration_pattern, last))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(last)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText(context.getString(R.string.save)).performClick()

        composeRule.runOnIdle { assertEquals(ConversationVibrationPattern.LONG, selected) }
    }

    /** Shows the dialog with Short selected at [fontScale], reporting Save through [onSelect]. */
    private fun render(
        fontScale: Float = 1f,
        onSelect: (ConversationVibrationPattern) -> Unit = {},
    ) {
        composeRule.setContent {
            // The dialog window has its own density, so text scales through the theme's typography.
            WhiteNoiseTheme(fontScale = fontScale) {
                VibrationPatternDialog(
                    currentPattern = ConversationVibrationPattern.SHORT,
                    onDismiss = {},
                    onSelect = onSelect,
                )
            }
        }
    }

    /** The English label the dialog shows for [pattern]. */
    private fun label(pattern: ConversationVibrationPattern): String =
        context.getString(
            when (pattern) {
                ConversationVibrationPattern.SYSTEM_DEFAULT -> R.string.vibration_pattern_system_default
                ConversationVibrationPattern.SHORT -> R.string.vibration_pattern_short
                ConversationVibrationPattern.DOUBLE -> R.string.vibration_pattern_double
                ConversationVibrationPattern.LONG -> R.string.vibration_pattern_long
            },
        )
}
