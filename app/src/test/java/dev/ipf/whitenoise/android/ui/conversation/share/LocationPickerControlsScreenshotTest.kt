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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties.LiveRegion
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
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
    /** A running lookup shows its progress line on black. */
    @Test fun locatingAmoled() = capture("locating_amoled", ShotsLook.Amoled, lookup = LocationLookupState.Locating)

    /** A chosen point enables Send on black. */
    @Test fun selectedAmoled() = capture("selected_amoled", ShotsLook.Amoled)

    /** A chosen point enables Send on light. */
    @Test fun selectedLight() = capture("selected_light", ShotsLook.Light)

    /** A chosen point enables Send on dark. */
    @Test fun selectedDark() = capture("selected_dark", ShotsLook.Dark)

    /** A running lookup shows its progress line on light. */
    @Test fun locatingLight() = capture("locating_light", ShotsLook.Light, lookup = LocationLookupState.Locating)

    /** A running lookup shows its progress line on dark. */
    @Test fun locatingDark() = capture("locating_dark", ShotsLook.Dark, lookup = LocationLookupState.Locating)

    /** A lookup without a position explains what to do next on light. */
    @Test fun notFoundLight() = capture("not_found_light", ShotsLook.Light, lookup = LocationLookupState.NotFound)

    /** The same message stays readable on black. */
    @Test fun notFoundAmoled() = capture("not_found_amoled", ShotsLook.Amoled, lookup = LocationLookupState.NotFound)

    /** The failure message wraps beside the recenter button at large text sizes. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h600dp-mdpi")
    fun notFoundAmoledLargeRtl() {
        capture("not_found_amoled_large_rtl", ShotsLook.AmoledLargeRtl, lookup = LocationLookupState.NotFound)
    }

    /** Wrapped map labels remain visible at large text sizes. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h600dp-mdpi")
    fun selectedAmoledLargeRtl() = capture("selected_amoled_large_rtl", ShotsLook.AmoledLargeRtl)

    /** Checks Send and recenter in each lookup state; only an idle lookup here has a selected point. */
    private fun capture(
        variant: String,
        look: ShotsLook,
        lookup: LocationLookupState = LocationLookupState.Idle,
    ) {
        val selected = lookup == LocationLookupState.Idle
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
                    selectedCenter = if (selected) SharedLocation(45.514, -73.56, null) else null,
                    lookup = lookup,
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
        if (selected) send.assertIsEnabled() else send.assertIsNotEnabled()
        if (lookup == LocationLookupState.NotFound) {
            composeRule
                .onNodeWithText(context.getString(R.string.location_not_found))
                .assert(hasAnyAncestor(SemanticsMatcher.expectValue(LiveRegion, LiveRegionMode.Polite)))
        }
        composeRule
            .onNodeWithTag("location-controls")
            .captureRoboImage("src/test/snapshots/location_controls_$variant.png")
    }
}
