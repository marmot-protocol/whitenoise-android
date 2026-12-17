package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class TtsRatePickerTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun decimalInputAppliesEditedRate() {
        var appliedRate: Float? = null
        composeRule.setUiOtherContent(darkTheme = false) {
            TtsCustomRateEditor(initialRate = 1.0f, onDismiss = {}, onRateSelected = { appliedRate = it })
        }
        composeRule.onNode(hasSetTextAction()).performTextReplacement("1.2")
        composeRule.onNodeWithText(app.getString(R.string.tts_rate_apply)).performClick()
        composeRule.runOnIdle { assertEquals(1.2f, appliedRate) }
    }

    /** A custom speed must remain legible on a black surface at large font sizes. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun customRateOnAmoled() {
        composeRule.setUiOtherContent(darkTheme = true, amoled = true, fontScale = 1.3f) {
            Surface {
                TtsCustomRateEditor(initialRate = 1.2f, onDismiss = {}, onRateSelected = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/tts_custom_rate_amoled.png")
    }

    /** Done follows the same validation as the Apply button. */
    @Test fun keyboardDoneAppliesOnlyAValidRate() {
        val applied = mutableListOf<Float>()
        composeRule.setUiOtherContent(darkTheme = false) {
            TtsCustomRateEditor(initialRate = 1.0f, onDismiss = {}, onRateSelected = { applied.add(it) })
        }
        val field = composeRule.onNode(hasSetTextAction())
        field.performTextReplacement("")
        field.performImeAction()
        field.performTextReplacement("1.2")
        field.performImeAction()
        composeRule.runOnIdle { assertEquals(listOf(1.2f), applied) }
    }

    @Test fun clearedCustomRateShowsInlineAndAccessibilityError() {
        composeRule.setUiOtherContent(darkTheme = false) {
            TtsCustomRateEditor(initialRate = 1.0f, onDismiss = {}, onRateSelected = {})
        }
        val input = composeRule.onNode(hasSetTextAction())
        input.performTextReplacement("")
        val errorMessage = app.getString(R.string.tts_rate_custom_error)
        composeRule.onNodeWithText(errorMessage).assertIsDisplayed()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, errorMessage))
        composeRule.onNodeWithText(app.getString(R.string.tts_rate_apply)).assertIsNotEnabled()
    }
}
