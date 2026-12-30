package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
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
        composeRule.onNodeWithTag(ONBOARDING_SAVED_ACCOUNT_TAG).performClick()
        composeRule.onNode(hasText("Reset setup") and hasAnyAncestor(isDialog())).assertExists()
        composeRule.onNode(isRoot() and hasAnyDescendant(hasText("Can’t open this profile"))).captureRoboImage(
            "src/test/snapshots/onboarding_saved_account_recovery_confirmation_light.png",
        )
    }

    /** Keeps the reset action visible while the disclosure scrolls on a short screen with large text. */
    @Test
    @Config(qualifiers = "en-w320dp-h480dp-mdpi")
    fun largeTextRecoveryDisclosureScrolls() {
        RuntimeEnvironment.setFontScale(2f)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                SavedAccountConsentDialog(ownerKey = "account", unlinked = false, onDismiss = {}, onConfirm = {})
            }
        }
        composeRule.onNodeWithText("Reset setup").assertIsDisplayed()
        composeRule.onNode(isRoot() and hasAnyDescendant(hasText("Can’t open this profile"))).captureRoboImage(
            "src/test/snapshots/onboarding_saved_account_recovery_confirmation_large_text.png",
        )
        val disclosure = composeRule.onNode(hasScrollAction()).fetchSemanticsNode()
        assertTrue(disclosure.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
    }
}
