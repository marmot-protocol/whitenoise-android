package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The profile's published addresses with the NIP-05 look-up action across its states, themes, large text and RTL. */
@Config(qualifiers = "en-w360dp-h320dp-mdpi")
class ProfileNip05LookupScreenshotTest : ShotsComposeTest() {
    /** A non-contact's address offers a look-up that names the domain it contacts. */
    @Test fun offeredLight() = capture("offered_light", ProfileNip05Status.Offered)

    /** The offer keeps the monochrome text-button treatment in the dark theme. */
    @Test fun offeredDark() = capture("offered_dark", ProfileNip05Status.Offered, dark = true)

    /** The tapped action shows progress and cannot be tapped again. */
    @Test fun checkingLight() = capture("checking_light", ProfileNip05Status.Checking)

    /** A failed look-up says so and offers another one. */
    @Test fun failedLight() = capture("failed_light", ProfileNip05Status.NotVerified)

    /** A verified address shows the check mark and no action. */
    @Test fun verifiedLight() = capture("verified_light", ProfileNip05Status.Verified)

    /** Double-size text wraps the action inside a narrow RTL profile. */
    @Test
    @Config(qualifiers = "en-w320dp-h480dp-mdpi")
    fun offeredLargeRtl() = capture("offered_large_rtl", ProfileNip05Status.Offered, scale = 2f, rtl = true)

    /** The failure message and action both wrap at double size in RTL. */
    @Test
    @Config(qualifiers = "en-w320dp-h480dp-mdpi")
    fun failedLargeRtl() = capture("failed_large_rtl", ProfileNip05Status.NotVerified, scale = 2f, rtl = true)

    /** Renders the production address section with a fixed lookup state and no network. */
    private fun capture(
        name: String,
        status: ProfileNip05Status,
        dark: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val check = ProfileNip05Check("alice@example.com").also { it.status = status }
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, fontScale = scale, rtl = rtl) {
                Surface {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PersonProfileAddresses(
                            person(verified = status == ProfileNip05Status.Verified, check),
                            onCopyLightning = {},
                        )
                    }
                }
            }
        }
        composeRule.mainClock.autoAdvance = false
        // Long enough for the indeterminate progress arc to be visible in the checking state.
        composeRule.mainClock.advanceTimeBy(PROGRESS_SETTLE_MILLIS)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/person_profile_nip05_$name.png")
    }

    /** Stable synthetic public metadata keeps the render independent of account state. */
    private fun person(
        verified: Boolean,
        check: ProfileNip05Check,
    ) = PersonProfilePresentation(
        title = "Alice",
        publishedName = "Alice",
        seed = "public-person",
        pictureUrl = null,
        bannerUrl = null,
        avatarClickable = false,
        about = null,
        publicKey = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaasyujmmd",
        nip05 = "alice@example.com",
        nip05Verified = verified,
        lightningAddress = "alice@example.com",
        hasTarget = true,
        self = false,
        nip05Check = check,
    )

    private companion object {
        const val PROGRESS_SETTLE_MILLIS = 400L
    }
}
