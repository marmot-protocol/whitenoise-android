package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The recovery card's stopped-syncing notice: a parked chat with Retry, the retry in progress, and a retry that did
 * not help, across light, dark, AMOLED and large RTL text.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupConvergenceNoticeScreenshotTest : ShotsComposeTest() {
    /** A parked chat explains that sends wait and offers Retry in the light theme. */
    @Test fun parkedLight() = capture(State.PARKED, FeatureShotTheme.LIGHT)

    /** The parked notice and Retry stay legible on the dark recovery surface. */
    @Test fun parkedDark() = capture(State.PARKED, FeatureShotTheme.DARK)

    /** AMOLED keeps the notice outline and an outlined Retry. */
    @Test fun parkedAmoled() = capture(State.PARKED, FeatureShotTheme.AMOLED)

    /** At 200% RTL text the parked notice wraps and Retry stays reachable. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun parkedLargeRtl() = capture(State.PARKED, FeatureShotTheme.LARGE_RTL)

    /** A running retry shows progress in place of the Retry label, light theme. */
    @Test fun retryingLight() = capture(State.RETRYING, FeatureShotTheme.LIGHT)

    /** A running retry keeps its progress label visible on the dark surface. */
    @Test fun retryingDark() = capture(State.RETRYING, FeatureShotTheme.DARK)

    /** A running retry keeps its progress label visible on AMOLED. */
    @Test fun retryingAmoled() = capture(State.RETRYING, FeatureShotTheme.AMOLED)

    /** A running retry fits its progress label at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun retryingLargeRtl() = capture(State.RETRYING, FeatureShotTheme.LARGE_RTL)

    /** A retry that left the chat parked says why above a fresh Retry, light theme. */
    @Test fun failedLight() = capture(State.FAILED, FeatureShotTheme.LIGHT)

    /** The failure reason uses the error colour legibly on the dark surface. */
    @Test fun failedDark() = capture(State.FAILED, FeatureShotTheme.DARK)

    /** The failure reason stays legible on AMOLED black. */
    @Test fun failedAmoled() = capture(State.FAILED, FeatureShotTheme.AMOLED)

    /** The failure reason and Retry both wrap and stay reachable at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun failedLargeRtl() = capture(State.FAILED, FeatureShotTheme.LARGE_RTL)

    /** A chat that is not parked, with a healthy status, shows no card and no Retry. */
    @Test fun aMovingChatShowsNoNotice() {
        composeRule.setFeatureShotContent {
            GroupRecoveryCard(
                status = featureRecoveryStatus(),
                busy = false,
                inviterName = { it },
                inviterIdentity = { it },
                onConfirm = {},
                onDecline = {},
                convergence = GroupConvergenceNotice(parked = false),
                modifier = Modifier.testTag(CARD_TAG),
            )
        }
        composeRule.onNodeWithTag(CARD_TAG).assertDoesNotExist()
    }

    private fun capture(
        state: State,
        theme: FeatureShotTheme,
    ) {
        var retries = 0
        composeRule.setFeatureShotContent(theme.darkTheme, theme.amoled, theme.fontScale, theme.rtl) {
            GroupRecoveryCard(
                status = featureRecoveryStatus(),
                busy = state == State.RETRYING,
                inviterName = { it },
                inviterIdentity = { it },
                onConfirm = {},
                onDecline = {},
                convergence =
                    GroupConvergenceNotice(
                        parked = true,
                        retrying = state == State.RETRYING,
                        retryFailure = R.string.toast_send_connection_failed.takeIf { state == State.FAILED },
                    ),
                onRetryConvergence = { retries++ },
                modifier = Modifier.width(if (theme.rtl) 600.dp else 360.dp).testTag(CARD_TAG),
            )
        }
        composeRule.onNodeWithText(PARKED_TEXT).assertIsDisplayed()
        when (state) {
            State.RETRYING -> composeRule.onNodeWithText("Retrying…").assertIsDisplayed()
            State.FAILED -> composeRule.onNodeWithText(CONNECTION_TEXT).assertIsDisplayed()
            State.PARKED -> composeRule.onNodeWithText(CONNECTION_TEXT).assertDoesNotExist()
        }
        composeRule
            .onNodeWithTag(CARD_TAG)
            .captureRoboImage("src/test/snapshots/group_convergence_${state.slug}_${theme.slug}.png")
        if (state == State.RETRYING) {
            composeRule.onNodeWithText("Retrying…").assertIsNotEnabled()
        } else {
            composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
            composeRule.runOnIdle { assertEquals(1, retries) }
        }
    }

    private enum class State(
        val slug: String,
    ) {
        PARKED("parked"),
        RETRYING("retrying"),
        FAILED("failed"),
    }

    private companion object {
        const val CARD_TAG = "group-recovery-card"
        const val PARKED_TEXT = "This chat stopped syncing. Messages you send will wait until it catches up."
        const val CONNECTION_TEXT = "Couldn’t reach the relay. Check your connection and try again."
    }
}
