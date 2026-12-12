package dev.ipf.whitenoise.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingAction
import dev.ipf.whitenoise.android.ui.onboarding.importIdentityErrorRes
import dev.ipf.whitenoise.android.ui.profile.AddAccountSheetContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AddAccountSheetContentTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun string(res: Int): String = ApplicationProvider.getApplicationContext<android.content.Context>().getString(res)

    /** Open Add profile at the requested step with the supplied signer and import state. */
    private fun setContent(
        amberSignerAvailable: Boolean,
        identity: String = "",
        inFlightAction: OnboardingAction = OnboardingAction.Idle,
        importErrorRes: Int? = null,
        startOnSignIn: Boolean = true,
        onCreate: () -> Unit = {},
        onLoginWithAmber: () -> Unit = {},
        onImport: () -> Unit = {},
        onBack: () -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            AddAccountSheetContent(
                amberSignerAvailable = amberSignerAvailable,
                inFlightAction = inFlightAction,
                identity = identity,
                importErrorRes = importErrorRes,
                onCreate = onCreate,
                onLoginWithAmber = onLoginWithAmber,
                onIdentityChange = {},
                onErrorChange = {},
                onImport = onImport,
                onBack = onBack,
                signingInState = remember { mutableStateOf(startOnSignIn) },
            )
        }
    }

    /** The prototype Sign Up entry invokes its form-opening callback once and never invokes import. */
    @Test fun signUpInvokesItsFormOpeningCallback() {
        var creates = 0
        var imports = 0
        setContent(
            amberSignerAvailable = true,
            startOnSignIn = false,
            onCreate = { creates++ },
            onImport = { imports++ },
        )
        composeRule.onNodeWithTag("onboarding.welcome.sign_up").performClick()
        assertEquals(1, creates)
        assertEquals(0, imports)
    }

    @Test fun amberRowOnlyOffersWhenSignerInstalled() {
        setContent(amberSignerAvailable = false)
        composeRule.onNodeWithText(string(R.string.onboarding_login_with_amber)).assertDoesNotExist()
    }

    @Test fun amberRowFiresLogin() {
        var amberTaps = 0
        setContent(amberSignerAvailable = true, onLoginWithAmber = { amberTaps++ })
        composeRule.onNodeWithText(string(R.string.onboarding_login_with_amber)).performClick()
        assertEquals(1, amberTaps)
    }

    @Test fun secretKeyFormHiddenUntilDisclosed() {
        setContent(amberSignerAvailable = true, startOnSignIn = false)
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").assertDoesNotExist()
        composeRule.onNodeWithTag("onboarding.welcome.sign_in").performClick()
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").assertExists()
    }

    @Test fun importButtonGatesOnIdentityText() {
        setContent(amberSignerAvailable = false, identity = "")
        // Opening Sign In does not grant import while the secure field is empty.
        composeRule.onNodeWithTag("onboarding.sign_in.action").assertIsNotEnabled()
    }

    @Test fun importButtonEnabledWithIdentityAndFiresImport() {
        var imports = 0
        setContent(amberSignerAvailable = false, identity = "nsec1" + "q".repeat(58), onImport = { imports++ })
        composeRule.onNodeWithTag("onboarding.sign_in.action").assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.action").performClick()
        assertEquals(1, imports)
    }

    @Test fun allRowsDisabledWhileBusy() {
        setContent(amberSignerAvailable = true, inFlightAction = OnboardingAction.Creating, startOnSignIn = false)
        composeRule.onNodeWithTag("onboarding.welcome.sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("onboarding.welcome.sign_up").assertIsNotEnabled()
    }

    @Test fun publicKeyImportFailureShowsDedicatedError() {
        val npub = "npub1" + "a".repeat(58)
        val errorRes = importIdentityErrorRes(npub)
        setContent(amberSignerAvailable = false, identity = npub, importErrorRes = errorRes)
        composeRule.onNodeWithText(string(R.string.sign_in_error_public_key)).assertExists()
    }

    /** Both Back controls dismiss Add profile once per press while an import is pending. */
    @Test fun bothBackControlsDismissDuringImport() = assertBusyBackDismisses(OnboardingAction.Importing)

    /** An in-flight Amber request exposes the same dismissal as key import. */
    @Test fun bothBackControlsDismissDuringAmberLogin() = assertBusyBackDismisses(OnboardingAction.AmberLogin)

    /** Keep the sheet mounted to exercise both paths against the same busy state. */
    private fun assertBusyBackDismisses(action: OnboardingAction) {
        var dismissals = 0
        setContent(amberSignerAvailable = true, inFlightAction = action, onBack = { dismissals++ })
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals(1, dismissals)
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(2, dismissals)
    }

    /** Sign in or restore opens on key entry, and Back closes the entry instead of showing Welcome. */
    @Test fun directSignInOpensOnKeyEntryAndBackDismisses() {
        var backs = 0
        val signingIn = mutableStateOf(true)
        composeRule.setUiOtherContent {
            AddAccountSheetContent(
                amberSignerAvailable = false,
                inFlightAction = OnboardingAction.Idle,
                identity = "",
                importErrorRes = null,
                onCreate = {},
                onLoginWithAmber = {},
                onIdentityChange = {},
                onErrorChange = {},
                onImport = {},
                onBack = { backs++ },
                signInBackDismisses = true,
                signingInState = signingIn,
            )
        }
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").assertExists()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        assertEquals(1, backs)
        assertEquals(true, signingIn.value)
    }
}
