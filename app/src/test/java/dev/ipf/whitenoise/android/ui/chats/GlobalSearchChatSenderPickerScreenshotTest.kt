package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Captures the real multi-select sheet with pending and unavailable identities. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GlobalSearchChatSenderPickerScreenshotTest : ShotsComposeTest() {
    /** A selected sender keeps the badge while the chat list is still loading. */
    @Test fun officialSenderAmoled() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val state =
            GlobalSearchState(
                isOpen = true,
                openFilterCategory = GlobalSearchFilterCategory.Sender,
                senderFilters = setOf(GlobalSearchSenderFilter(hex, "White Noise Support")),
            )
        val options =
            GlobalSearchFilterOptions(
                senders = listOf(WhiteNoisePickerItem.person("self", "You")),
                loading = true,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                Surface { GlobalSearchFilterPicker(state, options, {}) }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("sheet.surface").captureRoboImage(
            "src/test/snapshots/global_search_picker_official_amoled.png",
        )
    }

    @Test fun pendingLight() = capture("pending_light", pending = true)

    @Test fun unavailableDark() = capture("unavailable_dark", dark = true)

    @Test fun unavailableAmoled() = capture("unavailable_amoled", dark = true, amoled = true)

    @Test
    @Config(sdk = [36], qualifiers = "ar-w320dp-h780dp-mdpi")
    fun unavailableLargeRtl() = capture("unavailable_large_rtl", largeRtl = true)

    private fun capture(
        name: String,
        pending: Boolean = false,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val state =
            GlobalSearchState(
                isOpen = true,
                openFilterCategory = GlobalSearchFilterCategory.Sender,
                senderFilters = setOf(GlobalSearchSenderFilter("selected", if (largeRtl) "ليلى" else "Alice")),
            )
        val options =
            GlobalSearchFilterOptions(
                senders = listOf(WhiteNoisePickerItem("self", if (largeRtl) "أنت" else "You")),
                membersPending = pending,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                Surface { GlobalSearchFilterPicker(state, options, {}) }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sheet.surface").captureRoboImage(
            "src/test/snapshots/global_search_picker_$name.png",
        )
    }
}
