package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The warning a reader confirms before a received APK goes to the system installer, across light, dark, AMOLED and
 * large RTL text, with each button wired to exactly one callback.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ReceivedApkInstallWarningDialogScreenshotTest : ShotsComposeTest() {
    /** The sender, the file name and both answers in the light dialog surface. */
    @Test fun installWarningLight() = capture("light", dark = false)

    /** The warning stays legible on the dark dialog surface. */
    @Test fun installWarningDark() = capture("dark", dark = true)

    /** AMOLED keeps the dialog outline against the black background. */
    @Test fun installWarningAmoled() = capture("amoled", dark = true, amoled = true)

    /** Outside a chat the sender is not named, and the warning still explains what installing allows. */
    @Test fun installWarningWithoutSenderLight() = capture("no_sender_light", dark = false, sender = null)

    /** At 200% RTL text the warning wraps, a long file name stops at two lines, and both answers stay reachable. */
    @Test fun installWarningLargeRtl() = capture("large_rtl", dark = true, largeRtl = true)

    /** Renders the dialog, records its baseline, and checks that each answer reaches only its own callback. */
    private fun capture(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        sender: String? = "Alice",
    ) {
        val lifetime = mutableStateOf(0)
        var confirmed = 0
        var dismissed = 0
        val fileName = if (largeRtl) LONG_FILE_NAME else FILE_NAME
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                key(lifetime.value) {
                    ReceivedApkInstallWarningDialog(
                        ownerKey = "message#0",
                        fileName = fileName,
                        senderDisplayName = sender,
                        onConfirm = { confirmed++ },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        composeRule.onNodeWithText("Install an app from this chat?").assertIsDisplayed()
        val opening = if (sender == null) "This file is an Android app." else "$sender sent this Android app."
        composeRule.onNodeWithText(opening, substring = true).assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/received_apk_install_warning_$name.png")
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).performClick()
        composeRule.runOnIdle { assertEquals(0 to 1, confirmed to dismissed) }
        composeRule.runOnIdle { lifetime.value++ }
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).performClick()
        composeRule.runOnIdle { assertEquals(1 to 1, confirmed to dismissed) }
    }

    private companion object {
        const val FILE_NAME = "wallet-update.apk"
        const val LONG_FILE_NAME = "official-wallet-security-update-please-install-now-before-friday-v2.4.1-release.apk"
    }
}
