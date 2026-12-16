package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.media.REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.DataUsageScreen
import dev.ipf.whitenoise.android.ui.settings.ERASE_ALL_APP_DATA_TAG
import org.junit.Test
import org.robolectric.annotation.Config

/** Data Usage at the shipped defaults: media rows with their network summaries, queue action and media quality. */
@Config(qualifiers = "w360dp-h1000dp-mdpi")
class DataUsageScreenScreenshotTest : ShotsComposeTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun dataUsageLight() = capture("data_usage_light")

    /** RTL at 200 %: wrapping summaries and mirrored chevrons. */
    @Test fun dataUsageRtlLargeFont() = capture("data_usage_rtl_large_font", ShotsLook.LargeRtl)

    /** Restricted audience with zero trusted people clearly warns that auto-downloads are blocked (#3375). */
    @Test fun dataUsageTrustedOnlyEmptyLight() =
        capture(
            name = "data_usage_trusted_only_empty_light",
            scrollToTag = "data_usage.trusted_people.group",
            senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
        )

    @Test fun dataUsagePreviewLight() = capture("data_usage_preview_light", scrollToTag = PREVIEW_TAG)

    /** The final Data & storage group in light theme. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun eraseAllAppDataRowLight() = capture("erase_all_app_data_row_light", scrollToTag = ERASE_ALL_APP_DATA_TAG)

    /** Videos' network dialog at the defaults: Wi-Fi on with a filled row, the other networks off. */
    @Test fun dataUsageNetworkDialogLight() = capture("data_usage_network_dialog_light", networkDialog = true)

    /**
     * Renders the screen for one account on cleared preferences and records the window, or, with [networkDialog],
     * opens Videos' network dialog and records the dialog.
     */
    private fun capture(
        name: String,
        look: ShotsLook = ShotsLook.Light,
        scrollToTag: String? = null,
        networkDialog: Boolean = false,
        senderAudience: AutoFetchSenderAudienceFfi = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
    ) {
        val appState = testAppState(name, senderAudience)
        composeRule.setThemedContent(look) { DataUsageScreen(appState = appState, onBack = {}) }
        composeRule.waitForIdle()
        if (scrollToTag != null) {
            composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag(scrollToTag))
            composeRule.onNodeWithTag(scrollToTag).assertIsDisplayed()
        }
        if (networkDialog) {
            composeRule.onNodeWithText(context.getString(R.string.download_videos)).performClick()
            composeRule.waitForIdle()
            composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
            return
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun testAppState(
        name: String,
        senderAudience: AutoFetchSenderAudienceFfi,
    ): WhiteNoiseAppState {
        ShotsSettingsFixtures.clearedPrefs(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, context)
        ShotsSettingsFixtures.clearedPrefs(REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME, context)
        val preferences = ShotsSettingsFixtures.clearedPrefs("data-usage-screenshot-$name", context)
        return ShotsSettingsFixtures
            .settingsAppState(
                activeAccountRef = ACCOUNT_REF,
                accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, "ab".repeat(32))),
                context = context,
                preferences = preferences,
            ).also { state ->
                state.runtimeMirrors.trustedFetch.installForTest(
                    accountRef = ACCOUNT_REF,
                    senderAudience = senderAudience,
                )
            }
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val PREVIEW_TAG = "data_usage.public_jpeg_previews"
    }
}
