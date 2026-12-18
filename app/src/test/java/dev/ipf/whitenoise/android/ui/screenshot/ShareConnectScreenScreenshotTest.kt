package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.ShareConnectContent
import dev.ipf.whitenoise.android.ui.settings.shareConnectFixture
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Share & connect pinned in every theme plus RTL at 200 %, with the invalid-scan message, the Share menu
 * holding Save to gallery, and the busy state while a gallery export runs.
 */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ShareConnectScreenScreenshotTest : ShotsComposeTest() {
    @Test fun shareConnectLight() {
        render(darkTheme = false)
        capture("light")
    }

    /** Display the root domain alongside the existing identity and QR code. */
    @Test fun shareConnectRootDomain() {
        render(darkTheme = false, address = "_@example.com")
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        capture("root_domain")
    }

    @Test fun shareConnectDark() {
        render(darkTheme = true)
        capture("dark")
    }

    /** RTL at a 200 % font scale keeps the abbreviated key readable. */
    @Test fun shareConnectRtlLargeFont() {
        render(darkTheme = false, fontScale = 2f, layoutDirection = LayoutDirection.Rtl)
        capture("rtl_large_font")
    }

    @Test fun shareConnectCopiedWithInvalidScan() {
        render(darkTheme = false, copied = true, scanInvalid = true)
        composeRule.onNodeWithTag("share_connect.copy_public_key").performClick()
        assertInvalidScanAndRetryVisible()
        capture("copied_invalid_scan")
    }

    /** The invalid-scan message and retry stay on screen in RTL at a 200 % font scale. */
    @Test fun shareConnectInvalidScanRtlLargeFont() {
        render(darkTheme = false, fontScale = 2f, layoutDirection = LayoutDirection.Rtl, scanInvalid = true)
        assertInvalidScanAndRetryVisible()
    }

    private fun assertInvalidScanAndRetryVisible() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithText(app.getString(R.string.error_not_white_noise_profile_qr)).assertIsDisplayed()
        composeRule.onNodeWithTag("share_connect.open_scanner").assertIsDisplayed()
    }

    /** The share menu makes the URL, picture and Save to gallery paths explicit. */
    @Test fun shareConnectMenu() {
        render(darkTheme = false)
        composeRule.onNodeWithTag("share_connect.share").performClick()
        composeRule.onNode(isPopup()).assertExists()
        captureScreenRoboImage("src/test/snapshots/share_connect_menu_light.png")
    }

    /** A gallery export in flight keeps the Share trigger disabled. */
    @Test fun shareConnectSavingDisablesShare() {
        render(darkTheme = false, saving = true)
        composeRule.onNodeWithTag("share_connect.share").assertIsNotEnabled()
    }

    /**
     * RTL at 200 % keeps the last menu entry, Save to gallery, displayed. The popup window reads the platform font
     * scale, not the composition's density override, so the platform scale is set before launch as well.
     */
    @Config(fontScale = 2f)
    @Test
    fun shareConnectMenuRtlLargeFont() {
        render(darkTheme = false, fontScale = 2f, layoutDirection = LayoutDirection.Rtl)
        composeRule.onNodeWithTag("share_connect.share").performClick()
        composeRule.onNode(isPopup()).assertExists()
        composeRule.onNodeWithTag("share_connect.save_to_gallery").assertIsDisplayed()
    }

    /** Render a synthetic profile with the address supplied by the test. */
    private fun render(
        darkTheme: Boolean,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        copied: Boolean = false,
        scanInvalid: Boolean = false,
        saving: Boolean = false,
        address: String = shareConnectFixture.nostrAddress,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                amoled = false,
                fontScale = fontScale,
                layoutDirection = layoutDirection,
            ) {
                ShareConnectContent(
                    profile = shareConnectFixture.copy(nostrAddress = address),
                    qrContent = "marmot://profile/${shareConnectFixture.npub}?from=qr",
                    copied = copied,
                    scanInvalid = scanInvalid,
                    gallerySaveInProgress = saving,
                    onBack = {},
                    onShareUrl = {},
                    onSharePicture = {},
                    onCopy = {},
                    onOpenScanner = {},
                )
            }
        }
    }

    private fun capture(variant: String) {
        composeRule
            .onNodeWithTag("share_connect.screen")
            .captureRoboImage("src/test/snapshots/share_connect_$variant.png")
    }
}
