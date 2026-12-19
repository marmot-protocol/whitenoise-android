package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.profile.ProfileGroupLastMessageRow
import dev.ipf.whitenoise.android.ui.profile.ProfileGroupLastMessageUiState
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for a group member profile's latest-message row (#4892). */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ProfileGroupLastMessageRowScreenshotTest : ShotsComposeTest() {
    /** The fixture stamp is 2023-11-14 22:13 UTC; an unpinned zone at UTC+2 or later renders the next day. */
    @get:Rule val clock = ShotsClockRule()

    @Test fun foundLight() = capture("profile_last_message_found_light", found())

    @Test fun foundDark() = capture("profile_last_message_found_dark", found(), dark = true)

    @Test fun foundAmoled() = capture("profile_last_message_found_amoled", found(), dark = true, amoled = true)

    @Test fun foundLargeRtl() =
        capture(
            "profile_last_message_found_large_rtl",
            found().copy(preview = "See you at eight by the main entrance after the group meeting"),
            rtl = true,
            fontScale = 2f,
        )

    @Test fun attachmentFallbackDark() =
        capture(
            "profile_last_message_attachment_dark",
            ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "", TIMELINE_AT_SECONDS),
            dark = true,
        )

    @Test fun exhaustedLight() =
        capture(
            "profile_last_message_exhausted_light",
            ProfileGroupLastMessageUiState.Exhausted,
        )

    @Test fun unavailableDark() =
        capture(
            "profile_last_message_unavailable_dark",
            ProfileGroupLastMessageUiState.Unavailable,
            dark = true,
        )

    @Suppress("LongParameterList") // One capture helper serves every state/theme combination below.
    private fun capture(
        name: String,
        state: ProfileGroupLastMessageUiState,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    ProfileGroupLastMessageRow(state = state, onOpen = {}, onRetry = {})
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun found() = ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "See you at eight", TIMELINE_AT_SECONDS)

    private companion object {
        const val TAG = "profile-group-last-message-row"
        const val MESSAGE_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TIMELINE_AT_SECONDS = 1_700_000_000uL
    }
}
