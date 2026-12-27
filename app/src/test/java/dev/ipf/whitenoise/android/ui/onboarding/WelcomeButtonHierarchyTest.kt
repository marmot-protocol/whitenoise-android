package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** Verifies Welcome CTA hierarchy across fresh installs, healthy saved-profile cards, and destructive recovery. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WelcomeButtonHierarchyTest {
    @get:Rule val composeRule = createComposeRule()

    /** Without saved accounts, Sign up uses the filled primary style while Sign in stays outlined and stacked. */
    @Test fun signUpIsPrimaryFilledWhenNoSavedAccountExists() {
        renderWelcome(savedAccounts = emptyList())
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        assertTrue(
            "Expected filled primary Sign up (lum=$signUpLum) darker than outlined Sign in (lum=$signInLum)",
            signUpLum < 0.3f && signInLum > 0.7f,
        )
        val signInBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_in").fetchSemanticsNode().boundsInRoot
        val signUpBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_up").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected stacked buttons on fresh install", signUpBounds.top > signInBounds.bottom)
    }

    /** With a healthy saved profile, the Saved Profile card is hero and Sign in / Sign up sit side-by-side outlined. */
    @Test fun savedProfileCardWithSideBySideSecondaryAuthButtons() {
        renderWelcome(savedAccounts = savedAlice())
        composeRule.onNodeWithTag(ONBOARDING_SAVED_PROFILE_CARD_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(ONBOARDING_SAVED_ACCOUNT_TAG).assertContentDescriptionEquals("Continue as Alice")
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("Continue").assertIsDisplayed()
        composeRule.onNodeWithTag(ONBOARDING_CHOOSE_PROFILE_TAG).assertDoesNotExist()
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected outlined Sign in ($signInLum) and Sign up ($signUpLum)",
            signInLum > 0.7f && signUpLum > 0.7f,
        )
        val signInBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_in").fetchSemanticsNode().boundsInRoot
        val signUpBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_up").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected side-by-side Sign in ($signInBounds) and Sign up ($signUpBounds)",
            abs(signInBounds.center.y - signUpBounds.center.y) < 2f && signInBounds.right < signUpBounds.left,
        )
    }

    /** Multiple saved accounts tuck Choose profile inside the same card and keep AMOLED card outline brighter. */
    @Test fun savedProfileCardHasBrighterPrimaryOutlineOnAmoled() {
        renderWelcome(
            savedAccounts = savedAlice() + savedAccount("bob", "Bob"),
            darkTheme = true,
            amoled = true,
        )
        composeRule.onNodeWithTag(ONBOARDING_CHOOSE_PROFILE_TAG).assertIsDisplayed()
        val cardStroke = topStrokeLuminance(ONBOARDING_SAVED_PROFILE_CARD_TAG)
        val signInStroke = topStrokeLuminance("onboarding.welcome.sign_in")
        val signUpStroke = topStrokeLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected card stroke ($cardStroke) brighter than Sign in ($signInStroke) and Sign up ($signUpStroke)",
            cardStroke > 0.85f && signInStroke < 0.45f && signUpStroke < 0.45f,
        )
    }

    /** When the sole saved account requires recovery, Sign up remains filled primary below the card. */
    @Test fun signUpStaysPrimaryWhenSavedAccountRequiresRecovery() {
        renderWelcome(savedAccounts = savedAlice(recoveryRequired = true))
        composeRule.onNodeWithTag(ONBOARDING_SAVED_ACCOUNT_TAG).assertContentDescriptionEquals("Reset setup for Alice")
        composeRule.onNodeWithText("Reset setup").assertIsDisplayed()
        val signInLum = interiorLuminance("onboarding.welcome.sign_in")
        val signUpLum = interiorLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected Sign up primary ($signUpLum) while Sign in ($signInLum) is outlined",
            signUpLum < 0.3f && signInLum > 0.7f,
        )
        val signInBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_in").fetchSemanticsNode().boundsInRoot
        val signUpBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_up").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected stacked buttons when recovery is required", signUpBounds.top > signInBounds.bottom)
    }

    /** When the sole saved account is unlinked, the card dims on AMOLED and Sign up keeps the bright primary stroke. */
    @Test fun signUpStaysPrimaryWhenSavedAccountIsUnlinked() {
        renderWelcome(savedAccounts = savedAlice(unlinked = true), darkTheme = true, amoled = true)
        composeRule.onNodeWithText("Remove profile").assertIsDisplayed()
        val cardStroke = topStrokeLuminance(ONBOARDING_SAVED_PROFILE_CARD_TAG)
        val signInStroke = topStrokeLuminance("onboarding.welcome.sign_in")
        val signUpStroke = topStrokeLuminance("onboarding.welcome.sign_up")
        assertTrue(
            "Expected Sign up bright ($signUpStroke) while card ($cardStroke) and Sign in ($signInStroke) dim",
            signUpStroke > 0.85f && cardStroke < 0.45f && signInStroke < 0.45f,
        )
    }

    /** Combined system and in-app font scales multiply past 1.5x and stack Sign in and Sign up vertically. */
    @Test fun combinedSystemAndAppFontScaleStacksAuthButtons() {
        renderWelcome(
            savedAccounts = savedAlice(),
            systemFontScale = 1.3f,
            appFontScale = AppFontScale.ExtraLarge.factor,
        )
        val signInBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_in").fetchSemanticsNode().boundsInRoot
        val signUpBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_up").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected stacked buttons when system x app font scale is 1.69x ($signInBounds vs $signUpBounds)",
            signUpBounds.top > signInBounds.bottom,
        )
    }

    /** Long Finnish button labels at compact 300 dp column width and ExtraLarge text stack instead of clipping. */
    @Test
    @Config(qualifiers = "fi-w332dp-h780dp-mdpi")
    fun finnishExtraLargeTextStacksAuthButtonsAtCompactWidth() {
        renderWelcome(
            savedAccounts = savedAlice(),
            appFontScale = AppFontScale.ExtraLarge.factor,
        )
        composeRule.onNodeWithText("Kirjaudu sisään").assertIsDisplayed()
        composeRule.onNodeWithText("Rekisteröidy").assertIsDisplayed()
        val signInBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_in").fetchSemanticsNode().boundsInRoot
        val signUpBounds = composeRule.onNodeWithTag("onboarding.welcome.sign_up").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected stacked Finnish buttons at 300 dp width + ExtraLarge ($signInBounds vs $signUpBounds)",
            signUpBounds.top > signInBounds.bottom,
        )
    }

    /** Busy Welcome dims the saved profile row when it is not the active loading account. */
    @Test fun savedProfileRowDimsWhenBusyWithoutLoading() {
        renderWelcome(savedAccounts = savedAlice(), busy = true, reactivatingAccountLabel = null)
        val idleBitmap = composeRule.onNodeWithTag(ONBOARDING_SAVED_ACCOUNT_TAG).captureToImage().asAndroidBitmap()
        assertTrue("Expected dimmed content on busy non-loading row", minLuminance(idleBitmap) > 0.15f)
    }

    /** Builds a single-entry Alice list for Welcome hierarchy tests. */
    private fun savedAlice(
        recoveryRequired: Boolean = false,
        unlinked: Boolean = false,
    ) = listOf(savedAccount("alice", "Alice", recoveryRequired = recoveryRequired, unlinked = unlinked))

    /** Builds one retained saved account fixture for Welcome button-hierarchy tests. */
    private fun savedAccount(
        label: String,
        displayName: String,
        recoveryRequired: Boolean = false,
        unlinked: Boolean = false,
    ) = OnboardingSavedAccountUi(
        label = label,
        accountIdHex = "aa".repeat(32),
        displayName = displayName,
        shortIdentity = "npub1…$label",
        avatarUrl = null,
        recoveryRequired = recoveryRequired,
        unlinked = unlinked,
    )

    /** Renders [WelcomeScreen] in the requested theme so primary and secondary styles can be sampled. */
    private fun renderWelcome(
        savedAccounts: List<OnboardingSavedAccountUi>,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        busy: Boolean = false,
        reactivatingAccountLabel: String? = null,
        systemFontScale: Float = 1f,
        appFontScale: Float = AppFontScale.Default.factor,
    ) {
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, systemFontScale)) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = appFontScale) {
                    WelcomeScreen(
                        busy = busy,
                        creatingIdentity = false,
                        onSignIn = {},
                        onSignUp = {},
                        savedAccounts = savedAccounts,
                        reactivatingAccountLabel = reactivatingAccountLabel,
                        onContinueWithSavedAccount = {},
                        onRecoverSavedAccount = {},
                        offlineErrorVisible = false,
                        onOfflineRetry = {},
                    )
                }
            }
        }
    }

    /** Returns the darkest pixel luminance in [bitmap] to verify disabled alpha dimming on light surfaces. */
    private fun minLuminance(bitmap: android.graphics.Bitmap): Float {
        var darkest = 1f
        for (y in 0 until bitmap.height step 2) {
            for (x in 0 until bitmap.width step 2) {
                val lum = Color(bitmap.getPixel(x, y)).luminance()
                if (lum < darkest) darkest = lum
            }
        }
        return darkest
    }

    /** Samples an interior background pixel inside the button's horizontal padding away from centered label text. */
    private fun interiorLuminance(tag: String): Float {
        val bitmap = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val sampleX = (bitmap.width * 0.12f).toInt().coerceIn(2, bitmap.width - 3)
        val sampleY = bitmap.height / 2
        return Color(bitmap.getPixel(sampleX, sampleY)).luminance()
    }

    /** Samples the brightest pixel along the centered top edge to measure AMOLED outline emphasis. */
    private fun topStrokeLuminance(tag: String): Float {
        val bitmap = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val x = bitmap.width / 2
        return (0 until minOf(6, bitmap.height)).maxOf { y -> Color(bitmap.getPixel(x, y)).luminance() }
    }
}
