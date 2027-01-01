package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.OutgoingSecretKind
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Screenshot baselines and button wiring for the inline composer private-key warning banner and
 * high-friction send confirmation dialog across light, dark AMOLED, and 200% RTL large text.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerSecretWarningScreenshotTest : ShotsComposeTest() {
    /** Captures the nsec inline banner in light theme and checks its Remove key button. */
    @Test fun secretBannerLight() = captureBanner("light", dark = false)

    /** Captures the nsec inline banner in dark AMOLED theme with its outline border. */
    @Test fun secretBannerAmoled() = captureBanner("amoled", dark = true, amoled = true)

    /** Captures the ncryptsec inline banner at 200% font scale in RTL layout. */
    @Test fun secretBannerLargeRtl() =
        captureBanner(
            "large_rtl",
            dark = true,
            largeRtl = true,
            kind = OutgoingSecretKind.EncryptedPrivateKey,
        )

    /** Captures the nsec send confirmation dialog in light theme and checks all three actions. */
    @Test fun secretDialogLight() = captureDialog("light", dark = false)

    /** Captures the nsec send confirmation dialog in dark AMOLED theme. */
    @Test fun secretDialogAmoled() = captureDialog("amoled", dark = true, amoled = true)

    /** Captures the ncryptsec send confirmation dialog at 200% font scale in RTL layout. */
    @Test fun secretDialogLargeRtl() =
        captureDialog(
            "large_rtl",
            dark = true,
            largeRtl = true,
            kind = OutgoingSecretKind.EncryptedPrivateKey,
        )

    /** Renders the inline banner, records its baseline, and verifies Remove key triggers once. */
    private fun captureBanner(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        kind: OutgoingSecretKind = OutgoingSecretKind.PrivateKey,
    ) {
        var removed = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                Surface {
                    Box(Modifier.fillMaxWidth()) {
                        ComposerSecretWarningBanner(
                            kind = kind,
                            onRemoveKey = { removed++ },
                        )
                    }
                }
            }
        }
        val expectedTitle =
            if (kind == OutgoingSecretKind.PrivateKey) {
                "Private key detected"
            } else {
                "Encrypted private key detected"
            }
        val expectedBodySnippet =
            if (kind == OutgoingSecretKind.PrivateKey) {
                "your private key can take over your account"
            } else {
                "your encrypted key backup can try to unlock your account"
            }
        composeRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        composeRule.onNodeWithText(expectedBodySnippet, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("nsec", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("ncryptsec", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag(COMPOSER_SECRET_BANNER_TAG)
            .captureRoboImage("src/test/snapshots/composer_secret_banner_$name.png")
        composeRule.onNodeWithTag(COMPOSER_SECRET_BANNER_REMOVE_TAG).performClick()
        composeRule.runOnIdle { assertEquals(1, removed) }
    }

    /** Renders the confirmation dialog, records its baseline, and verifies each action hits only its callback. */
    private fun captureDialog(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        kind: OutgoingSecretKind = OutgoingSecretKind.PrivateKey,
    ) {
        val lifetime = mutableStateOf(0)
        var removed = 0
        var sentAnyway = 0
        var dismissed = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                key(lifetime.value) {
                    ComposerSecretSendDialog(
                        kind = kind,
                        ownerKey = "chat#0",
                        onRemoveKey = { removed++ },
                        onSendAnyway = { sentAnyway++ },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        val expectedTitle =
            if (kind == OutgoingSecretKind.PrivateKey) {
                "Message contains a private key"
            } else {
                "Message contains an encrypted key"
            }
        val expectedBodySnippet =
            if (kind == OutgoingSecretKind.PrivateKey) {
                "receives your private key"
            } else {
                "receives your encrypted key backup"
            }
        composeRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        composeRule.onNodeWithText(expectedBodySnippet, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("nsec", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("ncryptsec", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/composer_secret_dialog_$name.png")

        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_CANCEL_TAG).performClick()
        composeRule.runOnIdle { assertEquals(Triple(0, 0, 1), Triple(removed, sentAnyway, dismissed)) }

        composeRule.runOnIdle { lifetime.value++ }
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_REMOVE_TAG).performClick()
        composeRule.runOnIdle { assertEquals(Triple(1, 0, 1), Triple(removed, sentAnyway, dismissed)) }

        composeRule.runOnIdle { lifetime.value++ }
        composeRule.onNodeWithTag(COMPOSER_SECRET_DIALOG_SEND_ANYWAY_TAG).performClick()
        composeRule.runOnIdle { assertEquals(Triple(1, 1, 1), Triple(removed, sentAnyway, dismissed)) }
    }
}
