package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class OnboardingSavedAccountRecoveryScreenshotTest : ShotsComposeTest() {
    /** Captures the explicit acknowledgement required before replacing an unreadable checkpoint. */
    @Test fun unreadableCheckpointRequiresExplicitRecoveryAcknowledgement() {
        composeRule.setContent {
            WhiteNoiseTheme {
                androidx.compose.material3.Surface(modifier = Modifier.width(360.dp)) {
                    OnboardingSavedAccountActions(
                        accounts =
                            listOf(
                                OnboardingSavedAccountUi(
                                    label = "account",
                                    accountIdHex = "account-id",
                                    displayName = "Marmot User",
                                    shortIdentity = "npub1marmot",
                                    avatarUrl = null,
                                    recoveryRequired = true,
                                ),
                            ),
                        reactivatingAccountLabel = null,
                        enabled = true,
                        onContinue = {},
                        onRecover = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("Recover sign-in setup for Marmot User").performClick()
        composeRule.onNodeWithText("Recover sign-in setup?").assertExists()
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/onboarding_saved_account_recovery_confirmation_light.png",
        )
    }
}
