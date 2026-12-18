package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.group.GroupRelaySettingsScreen
import org.junit.Test
import org.robolectric.annotation.Config

/** Group relays: configured rows with a wrapped long URL, the configuration-only note and the route-control callout. */
@Config(qualifiers = "en-w360dp-h900dp-mdpi")
class GroupRelaySettingsScreenshotTest : ShotsComposeTest() {
    @Test fun memberLight() = capture("group_relays_member_light.png", dark = false)

    /** Admin view in the dark theme, explaining editing is not yet available. */
    @Test fun adminDark() = capture("group_relays_admin_dark.png", dark = true, isAdmin = true)

    @Test fun emptyLight() = capture("group_relays_empty_light.png", dark = false, relays = emptyList())

    /** Right-to-left at 200% text: long URLs wrap and copy actions stay reachable. */
    @Test fun memberRtlLargeFont() = capture("group_relays_member_rtl_large.png", dark = false, largeRtl = true)

    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean,
        isAdmin: Boolean = false,
        largeRtl: Boolean = false,
        relays: List<String> = RELAYS,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                GroupRelaySettingsScreen(relays = relays, isDm = false, isAdmin = isAdmin, onBack = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        val RELAYS =
            listOf(
                "wss://relay.us.whitenoise.chat",
                "wss://a-very-long-relay-hostname-that-keeps-going.example-relay-operator.example.com" +
                    "/nostr/v1/group-route?region=eu-central",
                "wss://relay.eu.whitenoise.chat",
            )
    }
}
