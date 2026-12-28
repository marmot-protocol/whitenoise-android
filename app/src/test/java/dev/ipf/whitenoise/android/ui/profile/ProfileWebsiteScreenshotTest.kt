package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The actual person profile with one website action across themes, large text and RTL. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileWebsiteScreenshotTest : ShotsComposeTest() {
    /** A website belongs between About and the public addresses. */
    @Test fun light() = profile("light")

    /** The address uses the existing dark theme's readable foreground. */
    @Test fun dark() = profile("dark", dark = true)

    /** AMOLED keeps the website on a pure black background. */
    @Test fun amoled() = profile("amoled", dark = true, amoled = true)

    /** Double-size text wraps the authority without hiding the open action. */
    @Test fun large() = profile("large", scale = 2f)

    /** A long ASCII authority remains left to right inside a narrow RTL profile. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun rtl() = profile("rtl", rtl = true, scale = 2f)

    /** Uses the production identity layout and website row without native or network effects. */
    private fun profile(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val website =
            requireNotNull(
                sanitizeProfileWebsite(
                    if (rtl) {
                        "https://bücher.example:8443/projects?source=profile#about"
                    } else {
                        "https://example.com/projects?source=profile#about"
                    },
                ),
            )
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = scale) {
                    PersonProfileContent(
                        person = person(),
                        scroll = rememberScrollState(),
                        follow = ProfileFollowRowState(true, false, true),
                        busy = false,
                        fromGroup = false,
                        copied = false,
                        onBack = {},
                        onMessage = {},
                        onFollow = {},
                        onCopy = {},
                        onAvatar = {},
                        onBanner = {},
                        onCopyLightning = {},
                        website = { ProfileWebsiteRow(website, onOpen = {}) },
                    )
                }
            }
        }
        composeRule.onNodeWithTag(PROFILE_WEBSITE_TAG).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_MESSAGE_ACTION_TAG).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/person_profile_website_$name.png")
    }

    /** Stable synthetic public metadata keeps the rendered profile independent of account state. */
    private fun person() =
        PersonProfilePresentation(
            title = "Alice",
            publishedName = "Alice",
            seed = "public-person",
            pictureUrl = null,
            bannerUrl = null,
            avatarClickable = false,
            about = "Building useful things with friends.",
            publicKey = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaasyujmmd",
            nip05 = "alice@example.com",
            nip05Verified = true,
            lightningAddress = "alice@example.com",
            hasTarget = true,
            self = false,
        )
}
