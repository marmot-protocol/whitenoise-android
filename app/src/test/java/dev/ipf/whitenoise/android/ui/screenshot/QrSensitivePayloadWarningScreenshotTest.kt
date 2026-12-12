package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.ui.qr.QR_SCANNER_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.qr.QR_SENSITIVE_CLOSE_TAG
import dev.ipf.whitenoise.android.ui.qr.QR_SENSITIVE_SCAN_AGAIN_TAG
import dev.ipf.whitenoise.android.ui.qr.QR_SENSITIVE_WARNING_TAG
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialogContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for the QR scanner's anti-phishing warning across Light, Dark, AMOLED, and RTL 200% large font. */
@Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
class QrSensitivePayloadWarningScreenshotTest : ShotsComposeTest() {
    /** Private key QR warning in the default Light monochrome palette. */
    @Test fun privateKeyWarningLight() =
        capture(
            name = "qr_sensitive_warning_private_key_light",
            kind = SensitiveQrKind.PrivateKey,
            dark = false,
        )

    /** Remote signer account-access QR warning in AMOLED dark mode. */
    @Test fun accountAccessWarningAmoled() =
        capture(
            name = "qr_sensitive_warning_account_access_amoled",
            kind = SensitiveQrKind.RemoteSignerGrant,
            dark = true,
            amoled = true,
        )

    /** Reserved privileged marmot:// URI warning in standard dark mode. */
    @Test fun privilegedUriWarningDark() =
        capture(
            name = "qr_sensitive_warning_privileged_uri_dark",
            kind = SensitiveQrKind.PrivilegedAccountAction,
            dark = true,
        )

    /** Private key QR warning remains legible with reachable actions at 200% font scale in RTL. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h640dp-mdpi")
    fun privateKeyWarningRtlLarge() {
        capture(
            name = "qr_sensitive_warning_private_key_rtl_large",
            kind = SensitiveQrKind.PrivateKey,
            dark = true,
            rtlLarge = true,
        )
        composeRule.mainClock.autoAdvance = true
        composeRule.onNodeWithTag(QR_SENSITIVE_SCAN_AGAIN_TAG).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(QR_SENSITIVE_CLOSE_TAG).performScrollTo().assertIsDisplayed()
    }

    private fun capture(
        name: String,
        kind: SensitiveQrKind,
        dark: Boolean,
        amoled: Boolean = false,
        rtlLarge: Boolean = false,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (rtlLarge) 2f else 1f,
                rtl = rtlLarge,
            ) {
                QrScannerDialogContent(
                    permissionGranted = true,
                    scannerError = null,
                    blockedSensitivePayload = kind,
                    onDismiss = {},
                    onRequestPermission = {},
                    onScanAgain = {},
                    cameraPreview = { Box(Modifier.fillMaxSize().background(Color.DarkGray)) },
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithTag(QR_SENSITIVE_WARNING_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }
}
