package dev.ipf.whitenoise.android.ui.screenshot

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_TIMESTAMP_DATE_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTimestampPickerContent
import org.junit.Test
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

@Config(qualifiers = "en-rUS-w360dp-h1000dp-mdpi")
class ComposerTimestampPickerScreenshotTest : ShotsComposeTest() {
    @Test fun timestampPickerLight() {
        render(ShotsLook())
        capture("composer_timestamp_picker_light")
    }

    @Test fun timestampPickerAmoledRtl() {
        render(ShotsLook(darkTheme = true, amoled = true, rtl = true))
        capture("composer_timestamp_picker_amoled_rtl")
    }

    /** The native calendar uses the app's AMOLED selection tint. */
    @Test fun expandedCalendarAmoled() {
        // The native calendar highlights the current year independently of the selected date.
        check(SystemClock.setCurrentTimeMillis(Instant.parse("2026-01-01T12:00:00Z").toEpochMilli()))
        render(ShotsLook.Amoled)
        // Invoke the accessible actions directly so the snapshots exclude transient touch ripples.
        composeRule.onNodeWithTag(COMPOSER_TIMESTAMP_DATE_BUTTON_TAG).performSemanticsAction(SemanticsActions.OnClick)
        capture("composer_timestamp_calendar_amoled")
        composeRule.onNodeWithText("June 2026").performSemanticsAction(SemanticsActions.OnClick)
        capture("composer_timestamp_calendar_year_amoled")
    }

    @Test fun timestampPickerLargeFont() {
        render(ShotsLook(fontScale = 2.0f))
        capture("composer_timestamp_picker_large_font")
    }

    private fun render(look: ShotsLook) {
        val zone = ZoneId.of("America/New_York")
        val initial = ZonedDateTime.of(2026, 6, 15, 14, 30, 0, 0, zone)
        val now = initial.minusHours(2).toEpochSecond()
        composeRule.setScaledSurface(
            look = look,
            modifier = Modifier.width(360.dp).height(900.dp).testTag(TAG),
        ) {
            Surface {
                Box(Modifier.width(360.dp)) {
                    ComposerTimestampPickerContent(
                        onDismiss = {},
                        onInsert = {},
                        zoneId = zone,
                        initialDateTime = initial,
                        nowEpochSeconds = now,
                        locale = Locale.US,
                        display = DateTimeDisplay.LocaleDefault.copy(use24Hour = false),
                    )
                }
            }
        }
    }

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    private companion object {
        const val TAG = "composer-timestamp-picker"
    }
}
