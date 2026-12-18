package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingContent
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingSavedAccountUi
import dev.ipf.whitenoise.android.ui.onboarding.SignInContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Existing baseline names now capture Welcome, retained accounts and secure Sign In with offline recovery. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class OnboardingContentScreenshotTest : ShotsComposeV2Test() {
    @Test fun onboardingIdleLight() = captureOnboarding("onboarding_content_idle_light")

    @Test fun onboardingOfflineLight() {
        captureOnboarding("onboarding_content_offline_light", offlineErrorVisible = true, amberSignerAvailable = true)
    }

    @Test fun onboardingRetainedAccountLight() =
        captureOnboarding(
            "onboarding_content_saved_account_light",
            amberSignerAvailable = true,
            savedAccounts =
                listOf(
                    OnboardingSavedAccountUi(
                        label = "amber-account",
                        accountIdHex = "01".repeat(32),
                        displayName = "Amber User",
                        shortIdentity = "npub1amber…user",
                        avatarUrl = null,
                    ),
                ),
        )

    /** Secure Sign In shows offline recovery in dark theme at 1.5x font scale. */
    @Test fun signInOfflineDarkLargeText() {
        composeRule.setScaledSurface(ShotsLook(darkTheme = true, fontScale = 1.5f), modifier = Modifier.fillMaxSize()) {
            SignInContent(
                identity = "nsec1••••••••••••••••",
                busy = false,
                errorRes = null,
                offlineErrorVisible = true,
                onOfflineRetry = {},
                onIdentityChange = {},
                onErrorChange = {},
                onBack = {},
                onSignIn = {},
            )
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/onboarding_sign_in_offline_dark_large.png")
    }

    private fun captureOnboarding(
        name: String,
        offlineErrorVisible: Boolean = false,
        amberSignerAvailable: Boolean = false,
        savedAccounts: List<OnboardingSavedAccountUi> = emptyList(),
    ) {
        composeRule.setThemedSurface(modifier = Modifier.fillMaxSize()) {
            OnboardingContent(
                identity = "",
                creatingIdentity = false,
                signingInBusy = false,
                onIdentityChange = {},
                onCreateIdentity = {},
                onImportIdentity = {},
                offlineErrorVisible = offlineErrorVisible,
                onOfflineRetry = {},
                amberSignerAvailable = amberSignerAvailable,
                savedAccounts = savedAccounts,
            )
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
