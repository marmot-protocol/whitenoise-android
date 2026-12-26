package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Verifies Welcome CTA hierarchy keeps exactly one filled primary button with or without saved accounts. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WelcomeButtonHierarchyTest {
    @get:Rule val composeRule = createComposeRule()

    /** Without saved accounts, Sign up uses the filled primary style while Sign in stays outlined. */
    @Test fun signUpIsPrimaryFilledWhenNoSavedAccountExists() {
        renderWelcome(savedAccounts = emptyList())
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        assertTrue(
            "Expected filled primary Sign up (lum=$signUpLum) to be darker than outlined Sign in (lum=$signInLum)",
            signUpLum < 0.3f && signInLum > 0.7f,
        )
    }

    /** With a saved account present, Continue is the sole filled primary CTA and Sign up demotes to outlined. */
    @Test fun continueIsSolePrimaryFilledWhenSavedAccountExists() {
        renderWelcome(savedAccounts = savedAlice())
        val continueLum = interiorLuminance(ONBOARDING_SAVED_ACCOUNT_TAG)
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        assertTrue("Expected filled primary Continue (lum=$continueLum)", continueLum < 0.3f)
        assertTrue("Expected outlined Sign in (lum=$signInLum)", signInLum > 0.7f)
        assertTrue("Expected demoted outlined Sign up (lum=$signUpLum)", signUpLum > 0.7f)
    }

    /** On AMOLED with a saved account, Continue keeps a bright primary stroke while Sign in and Sign up dim. */
    @Test fun continueHasBrighterPrimaryOutlineOnAmoledWhenSavedAccountExists() {
        renderWelcome(savedAccounts = savedAlice(), darkTheme = true, amoled = true)
        val continueStroke = topStrokeLuminance(ONBOARDING_SAVED_ACCOUNT_TAG)
        val signInStroke = topStrokeLuminance("onboarding.welcome.sign_in")
        val signUpStroke = topStrokeLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected Continue stroke ($continueStroke) > Sign in ($signInStroke) & Sign up ($signUpStroke)",
            continueStroke > 0.85f && signInStroke < 0.45f && signUpStroke < 0.45f,
        )
    }

    /** When the sole saved account requires recovery, Sign up remains primary and Reset setup stays outlined. */
    @Test fun signUpStaysPrimaryWhenSavedAccountRequiresRecovery() {
        renderWelcome(savedAccounts = savedAlice(recoveryRequired = true))
        val resetLum = interiorLuminance(ONBOARDING_SAVED_ACCOUNT_TAG)
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected Sign up primary ($signUpLum) while Reset setup ($resetLum) and Sign in ($signInLum) are outlined",
            signUpLum < 0.3f && resetLum > 0.7f && signInLum > 0.7f,
        )
    }

    /** When the sole saved account is unlinked, Sign up remains primary and Remove stays outlined. */
    @Test fun signUpStaysPrimaryWhenSavedAccountIsUnlinked() {
        renderWelcome(savedAccounts = savedAlice(unlinked = true), darkTheme = true, amoled = true)
        val removeStroke = topStrokeLuminance(ONBOARDING_SAVED_ACCOUNT_TAG)
        val signInStroke = topStrokeLuminance("onboarding.welcome.sign_in")
        val signUpStroke = topStrokeLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected Sign up bright ($signUpStroke) while Remove ($removeStroke) and Sign in ($signInStroke) dim",
            signUpStroke > 0.85f && removeStroke < 0.45f && signInStroke < 0.45f,
        )
    }

    /** Builds one retained saved account fixture for Welcome button-hierarchy tests. */
    private fun savedAlice(
        recoveryRequired: Boolean = false,
        unlinked: Boolean = false,
    ) = listOf(
        OnboardingSavedAccountUi(
            label = "alice",
            accountIdHex = "aa".repeat(32),
            displayName = "Alice",
            shortIdentity = "npub1…alice",
            avatarUrl = null,
            recoveryRequired = recoveryRequired,
            unlinked = unlinked,
        ),
    )

    /** Renders [WelcomeScreen] in the requested theme so primary and secondary styles can be sampled. */
    private fun renderWelcome(
        savedAccounts: List<OnboardingSavedAccountUi>,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled) {
                WelcomeScreen(
                    busy = false,
                    creatingIdentity = false,
                    onSignIn = {},
                    onSignUp = {},
                    savedAccounts = savedAccounts,
                    reactivatingAccountLabel = null,
                    onContinueWithSavedAccount = {},
                    onRecoverSavedAccount = {},
                    offlineErrorVisible = false,
                    onOfflineRetry = {},
                )
            }
        }
    }

    /** Samples an interior background pixel inside the button's horizontal padding away from centered label text. */
    private fun interiorLuminance(tag: String): Float {
        val bitmap = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val sampleX = (bitmap.width * 0.12f).toInt().coerceIn(2, bitmap.width - 3)
        val sampleY = bitmap.height / 2
        return Color(bitmap.getPixel(sampleX, sampleY)).luminance()
    }

    /** Samples the brightest pixel on the centered top border edge to measure AMOLED outline emphasis. */
    private fun topStrokeLuminance(tag: String): Float {
        val bitmap = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val x = bitmap.width / 2
        return (0 until minOf(6, bitmap.height)).maxOf { y -> Color(bitmap.getPixel(x, y)).luminance() }
    }
}
