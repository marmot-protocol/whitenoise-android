package dev.ipf.whitenoise.android.ui.devices

import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The review and its decisions share a window. Only the current question may finish a rejection. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SignInReviewMotionTest {
    @get:Rule val compose = createComposeRule()
    private val prompt = mutableStateOf(signIn("a").copy(otherPqKey = true))
    private val canLink = mutableStateOf(true)
    private val answers = mutableListOf<SignInResponseFfi>()
    private var closes = 0

    /** Mount the actual review dialog with motion enabled and a changed key. */
    private fun show(): ComponentDialog {
        compose.setUiOtherContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                SignInReviewDialog(prompt.value, { answers += it }, { closes++ }, canLink = canLink.value)
            }
        }
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).assertExists()
        return compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
    }

    /** Check the first confirmation frame for remnants of the original review or a second window. */
    @Test fun rejectionReusesTheVisibleReviewSurface() {
        val window = show()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertExists()
            compose.runOnIdle { assertSame(window, ShadowDialog.getLatestDialog()) }
            compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/sign_in_rejection_first_frame.png")
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** Exercise both directions without answering or recreating the dialog. */
    @Test fun cancelAndBackReturnToTheSameWindowAndCloseLeavesTheReview() {
        val window = show()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag("confirmation.cancel").performClick()
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).performClick()
        compose.onNodeWithText(window.context.getString(R.string.sign_in_link_instructions)).assertExists()
        compose.runOnIdle {
            assertSame(window, ShadowDialog.getLatestDialog())
            window.onBackPressedDispatcher.onBackPressed()
        }
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).performClick()
        compose.onNodeWithText(window.context.getString(R.string.close)).performClick()
        compose.runOnIdle {
            assertSame(window, ShadowDialog.getLatestDialog())
            assertEquals(1, closes)
            assertTrue(answers.isEmpty())
        }
    }

    /** A sign-in resolved elsewhere can only be dismissed. */
    @Test fun linkingElsewhereDuringExitWithdrawsTheRejection() {
        interruptRejection {
            prompt.value = prompt.value.copy(state = UnrecognizedSignInStateFfi.LINKED_ELSEWHERE, otherPqKey = false)
        }
        compose.onNodeWithTag(SIGN_IN_DISMISS_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.DISMISS), answers) }
    }

    /** Removing linking access invalidates a decision made with the previous permissions. */
    @Test fun losingPairingAccessDuringExitRequiresANewDecision() {
        interruptRejection { canLink.value = false }
        compose.onNodeWithTag(SIGN_IN_LINK_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).performClick()
        compose.runOnIdle { assertEquals(listOf(SignInResponseFfi.REJECT), answers) }
    }

    /** Replace the prompt during the exit and check the same window returns to full visibility. */
    private fun interruptRejection(change: () -> Unit) {
        val window = show()
        compose.onNodeWithTag(SIGN_IN_REJECT_TAG).performClick()
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertExists()
        val dim = compose.runOnIdle { checkNotNull(window.window).attributes.dimAmount }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.runOnIdle {
                val exiting = checkNotNull(window.window).attributes.dimAmount
                assertTrue("Expected a partial exit, dim $exiting of $dim", exiting > 0f && exiting < dim)
                change()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(500)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag(SIGN_IN_REJECT_CONFIRM_TAG).assertDoesNotExist()
        compose.runOnIdle {
            assertSame(window, ShadowDialog.getLatestDialog())
            assertEquals(dim, checkNotNull(window.window).attributes.dimAmount, 0.001f)
            assertTrue(answers.isEmpty())
            assertEquals(0, closes)
        }
    }
}
