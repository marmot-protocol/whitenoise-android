package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerEntry
import dev.ipf.whitenoise.android.ui.profile.AddAccountSheetContent
import dev.ipf.whitenoise.android.ui.profile.AddProfileSession
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A saved profile's recovery notice outlives the completed import and is cleared by the next real edit. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class SavedProfileSignInMessageTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun onboardingKeepsTheSavedProfileNoticeAfterClearingTheSubmittedKey() {
        val field = SignInFieldState()
        val signingIn = mutableStateOf(true)
        val busy = mutableStateOf(false)
        val feedback = mutableStateOf<Int?>(null)
        composeRule.setUiOtherContent {
            OnboardingContent(
                creatingIdentity = false,
                signingInBusy = busy.value,
                onIdentityChange = { feedback.value = null },
                onCreateIdentity = {},
                onImportIdentity = { busy.value = true },
                importErrorRes = feedback.value,
                onImportErrorChange = { feedback.value = it },
                signInField = field,
                signingInState = signingIn,
            )
        }
        submitKey()
        composeRule.runOnIdle {
            assertEquals(true, busy.value)
            field.replaceText("")
            feedback.value = R.string.sign_in_profile_saved_not_opened
            busy.value = false
        }
        assertNoticeUntilUserEdits(field)
    }

    @Test
    fun addProfileKeepsTheSavedProfileNoticeAfterClearingTheSubmittedKey() {
        val session = AddProfileSession(ownerAvailable = { true }, onDismiss = {})
        val signingIn = mutableStateOf(true)
        composeRule.setUiOtherContent {
            AddAccountSheetContent(
                amberSignerAvailable = false,
                inFlightAction = session.action,
                identity = "",
                importErrorRes = session.errorRes,
                onCreate = {},
                onLoginWithAmber = {},
                onIdentityChange = session::edit,
                onErrorChange = session::error,
                onImport = { session.begin(OnboardingAction.Importing) },
                signInField = session.signInField,
                signingInState = signingIn,
            )
        }
        submitKey()
        composeRule.runOnIdle {
            assertEquals(OnboardingAction.Importing, session.action)
            session.signInField.replaceText("")
            session.error(R.string.sign_in_profile_saved_not_opened)
            session.finish(OnboardingAction.Importing)
        }
        assertNoticeUntilUserEdits(session.signInField)
    }

    @Test
    fun onboardingBackDoesNotCarryTheSavedProfileNoticeIntoAnotherSignIn() {
        renderSavedFeedback()
        composeRule.onNodeWithContentDescription(string(R.string.back)).performClick()
        composeRule.onNodeWithTag("onboarding.welcome.sign_in").performScrollTo().performClick()
        composeRule.onNodeWithTag(KEY_FIELD).assertIsDisplayed()
        savedProfileNotice().assertDoesNotExist()
    }

    @Test
    fun onboardingAmberLoginDismissesThePriorSavedProfileNotice() {
        var starts = 0
        renderSavedFeedback(onAmber = { starts++ })
        composeRule.onNodeWithTag("onboarding.sign_in.amber").performClick()
        composeRule.runOnIdle { assertEquals(1, starts) }
        savedProfileNotice().assertDoesNotExist()
    }

    @Test
    fun onboardingRemoteSignerDoesNotCarryThePriorSavedProfileNotice() {
        var starts = 0
        renderSavedFeedback(onRemoteSigner = { starts++ })
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").performClick()
        composeRule.runOnIdle { assertEquals(1, starts) }
        savedProfileNotice().assertDoesNotExist()
    }

    private fun renderSavedFeedback(
        onAmber: () -> Unit = {},
        onRemoteSigner: ((RemoteSignerEntry) -> Unit)? = null,
    ) {
        val feedback = mutableStateOf<Int?>(R.string.sign_in_profile_saved_not_opened)
        val signInField = SignInFieldState()
        val signingIn = mutableStateOf(true)
        composeRule.setUiOtherContent {
            OnboardingContent(
                creatingIdentity = false,
                signingInBusy = false,
                onIdentityChange = {},
                onCreateIdentity = {},
                onImportIdentity = {},
                importErrorRes = feedback.value,
                onImportErrorChange = { feedback.value = it },
                signInField = signInField,
                signingInState = signingIn,
                amberSignerAvailable = true,
                onLoginWithAmber = onAmber,
                onUseRemoteSigner = onRemoteSigner,
            )
        }
        savedProfileNotice().assertIsDisplayed()
    }

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private fun savedProfileNotice() = composeRule.onNodeWithText(string(R.string.sign_in_profile_saved_not_opened))

    private fun submitKey() {
        composeRule.onNodeWithTag(KEY_FIELD).performTextInput("nsec1" + "q".repeat(58))
        composeRule.onNodeWithTag(SUBMIT).performClick()
    }

    private fun assertNoticeUntilUserEdits(field: SignInFieldState) {
        val notice = savedProfileNotice()
        notice.assertIsDisplayed()
        composeRule.onNodeWithTag(SUBMIT).assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals("", field.key.text.toString()) }
        composeRule.onNodeWithTag(KEY_FIELD).performTextInput("a")
        notice.assertDoesNotExist()
    }

    private companion object {
        const val KEY_FIELD = "onboarding.sign_in.private_key"
        const val SUBMIT = "onboarding.sign_in.action"
    }
}
