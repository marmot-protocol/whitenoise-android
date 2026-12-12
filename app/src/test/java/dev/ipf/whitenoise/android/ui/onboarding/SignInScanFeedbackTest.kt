package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A rejected scan belongs to the scan action even when remote pairing replaces the sign-in form. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SignInScanFeedbackTest {
    @get:Rule val composeRule = createComposeRule()

    private val input get() = composeRule.onNodeWithTag("onboarding.sign_in.private_key", useUnmergedTree = true)
    private val submit get() = composeRule.onNodeWithTag("onboarding.sign_in.action")

    /** Returning through the signer row keeps the warning separate until the user submits the draft. */
    @Test fun signerRowReturnThenSubmitInvalidDraft() {
        returnFromPairing("invalid draft", viaLink = false)
        submit.performClick()
        input.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    /** Opening a retained link after a bad scan must not turn its warning into a draft error on Back. */
    @Test fun submitSignerLinkThenReturn() {
        returnFromPairing("bunker://test?relay=wss://signer.example", viaLink = true)
    }

    /** Simulate the parent retaining both the field and the rejected scan message while pairing is open. */
    private fun returnFromPairing(
        draft: String,
        viaLink: Boolean,
    ) {
        val field = SignInFieldState(draft)
        val invalid = R.string.identity_entry_error_invalid_key
        field.scanRejection.value = invalid
        val pairing = mutableStateOf(false)
        composeRule.setUiOtherContent {
            if (!pairing.value) {
                SignInContent(
                    identity = draft,
                    busy = false,
                    errorRes = invalid,
                    onIdentityChange = { error("Unexpected edit") },
                    onErrorChange = { assertEquals(invalid, it) },
                    onBack = {},
                    onSignIn = { error("Unexpected import") },
                    signInField = field,
                    onUseRemoteSigner = {
                        if (viaLink) assertEquals(draft, it.link)
                        pairing.value = true
                    },
                )
            }
        }
        val noFieldError = SemanticsMatcher.keyNotDefined(SemanticsProperties.Error)
        input.assert(noFieldError)
        val action = if (viaLink) submit else composeRule.onNodeWithTag("onboarding.sign_in.remote_signer")
        action.performClick()
        input.assertDoesNotExist()
        composeRule.runOnIdle { pairing.value = false }
        input.assert(noFieldError)
        composeRule.runOnIdle { assertEquals(draft, field.key.text.toString()) }
    }
}
