package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import android.widget.FrameLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** Returning through the signer row drops scan feedback and validates a subsequent submission. */
    @Test fun signerRowReturnThenSubmitInvalidDraft() {
        returnFromPairing("invalid draft", viaLink = false)
        submit.performClick()
        input.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    /** Opening a retained link after a bad scan must not turn its warning into a draft error on Back. */
    @Test fun submitSignerLinkThenReturn() {
        returnFromPairing("bunker://test?relay=wss://signer.example", viaLink = true)
    }

    /** Clear disappears with the last character, so focus must land back on the editable field. */
    @Test fun clearReturnsFocusToEmptyField() {
        val field = SignInFieldState("fixture draft")
        composeRule.setUiOtherContent {
            SignInContent(
                identity = "fixture draft",
                busy = false,
                errorRes = null,
                onIdentityChange = {},
                onErrorChange = {},
                onBack = {},
                onSignIn = { error("Unexpected import") },
                signInField = field,
            )
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithContentDescription(context.getString(R.string.clear)).performClick()
        input.assertIsFocused()
        composeRule.runOnIdle { assertEquals("", field.key.text.toString()) }
    }

    /** Repeat submissions from both the keyboard and the button need feedback even when the error is unchanged. */
    @Test fun invalidDraftReturnsFocusAndRepeatsHint() {
        checkRepeatedHint("invalid draft", R.string.sign_in_error_invalid_key)
    }

    /** A public key has a different explanation, including on repeat submission. */
    @Test fun publicKeyReturnsFocusAndRepeatsHint() {
        checkRepeatedHint("npub1" + "q".repeat(58), R.string.sign_in_error_public_key)
    }

    /** A recognized encrypted backup cannot be used for direct sign-in. */
    @Test fun encryptedBackupNeverStartsImport() {
        checkRepeatedHint("ncryptsec1" + "q".repeat(80), R.string.sign_in_error_encrypted)
    }

    /** Capture only explicit repeat announcements. The first rejection uses the live region. */
    private fun checkRepeatedHint(
        draft: String,
        expected: Int,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val announcements = mutableListOf<String>()
        val view =
            object : FrameLayout(context) {
                /** Record the request without relying on a device screen reader. */
                @Suppress("DEPRECATION")
                override fun announceForAccessibility(text: CharSequence) {
                    announcements.add(text.toString())
                }
            }
        val notice = mutableStateOf<Int?>(null)
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalView provides view) {
                SignInContent(
                    identity = draft,
                    busy = false,
                    errorRes = notice.value,
                    onIdentityChange = { error("Unexpected edit") },
                    onErrorChange = { notice.value = it },
                    onBack = {},
                    onSignIn = { error("Unexpected import") },
                )
            }
        }
        submit.performClick()
        input.assertIsFocused()
        val message = context.getString(expected)
        composeRule.onNodeWithText(message).assertExists()
        composeRule.runOnIdle { assertEquals(emptyList<String>(), announcements) }
        input.performImeAction()
        submit.performClick()
        input.assertIsFocused()
        composeRule.runOnIdle { assertEquals(listOf(message, message), announcements) }
    }

    /** The long-lived text observer must read the latest scan notice when the user types. */
    @Test fun editAfterRejection() {
        val notice = mutableStateOf<Int?>(null)
        val field = SignInFieldState()
        composeRule.setUiOtherContent {
            SignInContent(
                identity = "",
                busy = false,
                errorRes = notice.value,
                onIdentityChange = {},
                onErrorChange = { notice.value = it },
                onBack = {},
                onSignIn = {},
                signInField = field,
            )
        }
        composeRule.runOnIdle { notice.value = R.string.sign_in_scan_public }
        input.performTextInput("draft")
        composeRule.runOnIdle { assertNull(notice.value) }
        input.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
    }

    /** Both Amber prompts update the same announcement target from idle onwards. */
    @Test fun amberAnnouncesBothStages() {
        val stage = mutableStateOf<Int?>(null)
        val notice = mutableStateOf<Int?>(R.string.sign_in_scan_invalid)
        composeRule.setUiOtherContent {
            SignInContent(
                identity = "",
                busy = stage.value != null,
                errorRes = notice.value,
                onIdentityChange = {},
                onErrorChange = { notice.value = it },
                onBack = {},
                onSignIn = {},
                amberSignerAvailable = true,
                loggingInWithAmber = stage.value != null,
                amberSignInStage = stage.value,
                onLoginWithAmber = { stage.value = 1 },
            )
        }
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        composeRule.onNodeWithTag("onboarding.sign_in.amber").performClick()
        val first = composeRule.onNodeWithText("step 1 of 2", substring = true).assert(polite).fetchSemanticsNode()
        composeRule.runOnIdle {
            assertNull(notice.value)
            stage.value = 2
        }
        val second = composeRule.onNodeWithText("step 2 of 2", substring = true).assert(polite).fetchSemanticsNode()
        assertEquals(first.id, second.id)
    }

    /** Simulate the parent retaining the field while pairing is open. */
    private fun returnFromPairing(
        draft: String,
        viaLink: Boolean,
    ) {
        val field = SignInFieldState(draft)
        val notice = mutableStateOf<Int?>(R.string.sign_in_scan_invalid)
        val pairing = mutableStateOf(false)
        composeRule.setUiOtherContent {
            if (!pairing.value) {
                SignInContent(
                    identity = draft,
                    busy = false,
                    errorRes = notice.value,
                    onIdentityChange = { error("Unexpected edit") },
                    onErrorChange = { notice.value = it },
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
        val warning = composeRule.onNodeWithText("Scan a QR code with a private key or signer link.")
        warning.assertExists()
        val action = if (viaLink) submit else composeRule.onNodeWithTag("onboarding.sign_in.remote_signer")
        action.performClick()
        input.assertDoesNotExist()
        composeRule.runOnIdle { pairing.value = false }
        input.assert(noFieldError)
        warning.assertDoesNotExist()
        composeRule.runOnIdle {
            assertNull(notice.value)
            assertEquals(draft, field.key.text.toString())
        }
    }
}
