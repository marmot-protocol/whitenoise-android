package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies AMOLED-aware styling and semantics for filter icon buttons and compact destructive buttons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WhiteNoiseFilterControlsTest {
    @get:Rule val composeRule = createComposeRule()

    /** Active and inactive filter icon states preserve semantics and clicks on AMOLED and Light themes. */
    @Test fun filterIconButtonTogglesActiveStateAcrossThemes() {
        var active by mutableStateOf(false)
        var amoled by mutableStateOf(true)
        var clicks = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                WhiteNoiseFilterIconButton(
                    active = active,
                    description = if (active) "Filter, 1 active" else "Filter",
                    onClick = {
                        clicks++
                        active = !active
                    },
                    modifier = Modifier.testTag(FILTER_TAG),
                )
            }
        }
        composeRule
            .onNodeWithContentDescription("Filter")
            .assertIsDisplayed()
            .assertIsNotSelected()
            .performClick()
        composeRule
            .onNodeWithContentDescription("Filter, 1 active")
            .assertIsDisplayed()
            .assertIsSelected()
        assertEquals(1, clicks)

        composeRule.runOnIdle { amoled = false }
        composeRule
            .onNodeWithTag(FILTER_TAG)
            .assertIsSelected()
            .performClick()
        composeRule
            .onNodeWithTag(FILTER_TAG)
            .assertIsNotSelected()
        assertEquals(2, clicks)
    }

    /** Destructive compact buttons use black fill + error outline on AMOLED and filled error styling elsewhere. */
    @Test fun compactDestructiveButtonUsesAmoledOutlineAndStandardFillElsewhere() {
        var amoledBorder: BorderStroke? = null
        var amoledColors: ButtonColors? = null
        var amoledSurface: Color = Color.Unspecified
        var amoledError: Color = Color.Unspecified
        var lightBorder: BorderStroke? = null
        var lightColors: ButtonColors? = null
        var lightError: Color = Color.Unspecified
        var lightOnError: Color = Color.Unspecified
        var clicks = 0

        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                amoledSurface = MaterialTheme.colorScheme.surface
                amoledError = MaterialTheme.colorScheme.error
                amoledBorder = WhiteNoiseButtonDefaults.destructiveBorder(enabled = true)
                amoledColors = WhiteNoiseButtonDefaults.destructiveColors()
                WhiteNoiseCompactButton(
                    onClick = { clicks++ },
                    destructive = true,
                    modifier = Modifier.testTag(DESTRUCTIVE_TAG),
                ) {
                    Text("Set timer")
                }
            }
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                lightError = MaterialTheme.colorScheme.error
                lightOnError = MaterialTheme.colorScheme.onError
                lightBorder = WhiteNoiseButtonDefaults.destructiveBorder(enabled = true)
                lightColors = WhiteNoiseButtonDefaults.destructiveColors()
            }
        }
        composeRule.onNodeWithTag(DESTRUCTIVE_TAG).assertIsDisplayed().performClick()
        assertEquals(1, clicks)
        assertNotNull(amoledBorder)
        assertEquals(amoledSurface, amoledColors?.containerColor)
        assertEquals(amoledError, amoledColors?.contentColor)
        assertNull(lightBorder)
        assertEquals(lightError, lightColors?.containerColor)
        assertEquals(lightOnError, lightColors?.contentColor)
    }

    private companion object {
        const val FILTER_TAG = "test.filter_icon"
        const val DESTRUCTIVE_TAG = "test.destructive_compact"
    }
}
