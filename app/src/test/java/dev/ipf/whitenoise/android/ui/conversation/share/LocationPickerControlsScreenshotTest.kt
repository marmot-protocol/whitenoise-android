package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Production map chrome over deterministic bright and dark tiles. */
@Config(qualifiers = "en-rUS-w360dp-h430dp-mdpi")
class LocationPickerControlsScreenshotTest : ShotsComposeV2Test() {
    @Test fun locatingAmoled() = capture("locating_amoled", ShotsLook.Amoled, locating = true)

    @Test fun selectedAmoled() = capture("selected_amoled", ShotsLook.Amoled, locating = false)

    @Test fun selectedLight() = capture("selected_light", ShotsLook.Light, locating = false)

    @Test fun selectedDark() = capture("selected_dark", ShotsLook.Dark, locating = false)

    @Test fun locatingLight() = capture("locating_light", ShotsLook.Light, locating = true)

    @Test fun locatingDark() = capture("locating_dark", ShotsLook.Dark, locating = true)

    /** Wrapped map labels remain visible at large text sizes. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h600dp-mdpi")
    fun selectedAmoledLargeRtl() = capture("selected_amoled_large_rtl", ShotsLook.AmoledLargeRtl, locating = false)

    /** Exercises both the disabled Send action and the accessible recenter state while searching. */
    private fun capture(
        variant: String,
        look: ShotsLook,
        locating: Boolean,
    ) {
        val context = RuntimeEnvironment.getApplication()
        composeRule.setThemedContent(look) {
            Box(Modifier.fillMaxSize().testTag("location-controls")) {
                Canvas(Modifier.fillMaxSize()) {
                    val tile = Size(size.width / 2f, size.height / 3f)
                    repeat(3) { row ->
                        repeat(2) { column ->
                            val color = if ((row + column) % 2 == 0) Color(0xFF242424) else Color(0xFFDBDBDB)
                            drawRect(color, Offset(tile.width * column, tile.height * row), tile)
                        }
                    }
                }
                LocationPickerHeader(onClose = {})
                LocationPickerFooter(
                    selectedCenter = if (locating) null else SharedLocation(45.514, -73.56, null),
                    locating = locating,
                    onRecenter = {},
                    onSend = {},
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.location_use_current))
            .assertHasClickAction()
        val send = composeRule.onNodeWithText(context.getString(R.string.location_send_this))
        if (locating) send.assertIsNotEnabled() else send.assertIsEnabled()
        composeRule
            .onNodeWithTag("location-controls")
            .captureRoboImage("src/test/snapshots/location_controls_$variant.png")
    }
}
