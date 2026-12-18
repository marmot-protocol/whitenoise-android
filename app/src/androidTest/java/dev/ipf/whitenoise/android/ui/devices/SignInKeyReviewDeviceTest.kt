package dev.ipf.whitenoise.android.ui.devices

import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Exercises the live sign-in review on a phone without changing a real account or its links. */
class SignInKeyReviewDeviceTest {
    @get:Rule val compose = createComposeRule()

    /** If a sibling links the sign-in mid-confirmation, Android must not submit a stale rejection. */
    @Test
    fun linkedElsewhereWithdrawsThePendingRejection() {
        val signIn =
            mutableStateOf(
                UnrecognizedSignInFfi(
                    slotIdHex = "ab".repeat(32),
                    client = "White Noise",
                    appearedAt = 1_790_000_000uL,
                    lastSeenAt = 1_790_000_000uL,
                    beforeThisDevice = false,
                    signedIn = true,
                    state = UnrecognizedSignInStateFfi.PROMPT,
                    linkedBySlotIdHex = null,
                    previouslyLinkedHere = false,
                    otherPqKey = true,
                ),
            )
        val answers = mutableListOf<SignInResponseFfi>()
        compose.setContent {
            WhiteNoiseTheme { SignInReviewDialog(signIn.value, onAnswer = { answers += it }, onClose = {}) }
        }
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).assertIsDisplayed()
        val window = dialogWindow(SIGN_IN_LINK_TAG)
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertIsDisplayed()
        assertSame(window, dialogWindow(SIGN_IN_REJECT_CONFIRM_TAG))
        compose.runOnIdle {
            assertTrue(answers.isEmpty())
            signIn.value =
                signIn.value.copy(
                    state = UnrecognizedSignInStateFfi.LINKED_ELSEWHERE,
                    linkedBySlotIdHex = "cd".repeat(32),
                    otherPqKey = false,
                )
        }
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).assertDoesNotExist()
        assertSame(window, dialogWindow(SIGN_IN_DISMISS_TAG))
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.DISMISS), answers) }
    }

    /** Follow the native window across steps even when the displayed controls change. */
    private fun dialogWindow(tag: String): View {
        val root = compose.onNodeWithTag(tag).fetchSemanticsNode().root as View
        return compose.runOnIdle { root.rootView }
    }
}
