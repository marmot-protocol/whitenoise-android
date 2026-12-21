package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.InviteAcceptance
import dev.ipf.whitenoise.android.state.ProfileGroupInvitePhase
import dev.ipf.whitenoise.android.state.ProfileGroupInviteProgress
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteSnapshot
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.ui.conversation.messages.PROFILE_GROUP_INVITE_STATUS_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ProfileGroupInviteDetails
import dev.ipf.whitenoise.android.ui.conversation.messages.ProfileGroupInviteStatus
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for the background Add-to-groups progress strip and its details list. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileGroupInviteStatusScreenshotTest : ShotsComposeV2Test() {
    /** Captures the active background progress strip in light theme. */
    @Test
    fun runningStripLight() = captureStrip("profile_group_invite_status_running_light", RUNNING_SNAPSHOT)

    /** Captures the active background progress strip in dark theme. */
    @Test
    fun runningStripDark() {
        captureStrip("profile_group_invite_status_running_dark", RUNNING_SNAPSHOT, darkTheme = true)
    }

    /** Captures the terminal partial-failure strip naming the failed group with Retry and Dismiss in dark theme. */
    @Test
    fun partialFailureStripDark() =
        captureStrip(
            "profile_group_invite_status_partial_failure_dark",
            PARTIAL_FAILURE_SNAPSHOT,
            darkTheme = true,
        )

    /** Captures the terminal partial-failure strip in RTL with large font scaling. */
    @Test
    fun partialFailureStripLargeRtl() =
        captureStrip(
            "profile_group_invite_status_partial_failure_large_rtl",
            PARTIAL_FAILURE_SNAPSHOT,
            fontScale = 1.6f,
            layoutDirection = LayoutDirection.Rtl,
        )

    /** Captures the terminal strip when destinations report different delivery states. */
    @Test
    fun mixedAcceptanceStripLight() =
        captureStrip(
            "profile_group_invite_status_mixed_acceptance_light",
            RUNNING_SNAPSHOT.copy(
                groups =
                    RUNNING_SNAPSHOT.groups
                        .zip(listOf(InviteAcceptance.QUEUED, InviteAcceptance.UNCONFIRMED))
                        .map { (group, acceptance) ->
                            group.copy(result = ProfileGroupInviteResult.Accepted(acceptance))
                        },
                phase = ProfileGroupInvitePhase.Finished,
            ),
        )

    /** Exercises wrapping in the actual modal with long action labels and the system font scale. */
    @Test
    @OptIn(ExperimentalRoborazziApi::class)
    @Config(qualifiers = "fi-ldrtl-w280dp-h780dp-mdpi", fontScale = 2f)
    fun detailsPartialFailureLargeRtl() {
        showStrip(PARTIAL_FAILURE_SNAPSHOT, darkTheme = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl)
        composeRule.onNodeWithTag(PROFILE_GROUP_INVITE_STATUS_TEST_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(1_000)
        val rowPositions =
            listOf("Sulje", "Yritä uudelleen", "Ohita").map { label ->
                composeRule
                    .onNode(hasText(label) and hasAnyAncestor(hasTestTag("sheet.surface")))
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot.top
            }
        assertTrue(
            "The details actions should wrap at 200% font scale: $rowPositions",
            rowPositions.distinct().size > 1,
        )
        captureScreenRoboImage("src/test/snapshots/profile_group_invite_details_large_rtl.png")
    }

    /** Captures the details sheet content showing Admin role, failure guidance, and Wait outcome. */
    @Test
    fun detailsPartialFailureDark() {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true) {
                Surface(modifier = Modifier.testTag(TAG)) {
                    ProfileGroupInviteDetails(PARTIAL_FAILURE_SNAPSHOT)
                }
            }
        }
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/profile_group_invite_details_dark.png")
    }

    /** Renders [snapshot] in [ProfileGroupInviteStatus] and captures the strip baseline [name]. */
    private fun captureStrip(
        name: String,
        snapshot: ProfileGroupInviteSnapshot,
        darkTheme: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        showStrip(snapshot, darkTheme, fontScale, layoutDirection)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun showStrip(
        snapshot: ProfileGroupInviteSnapshot,
        darkTheme: Boolean,
        fontScale: Float,
        layoutDirection: LayoutDirection,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = darkTheme, fontScale = fontScale, layoutDirection = layoutDirection) {
                Surface(modifier = Modifier.testTag(TAG)) {
                    ProfileGroupInviteStatus(
                        snapshot = snapshot,
                        onCancel = {},
                        onRetry = {},
                        onDismiss = {},
                    )
                }
            }
        }
    }

    private companion object {
        const val TAG = "profile-group-invite-shot"

        val RUNNING_SNAPSHOT =
            ProfileGroupInviteSnapshot(
                id = 1,
                account = "account",
                recipientName = "Maya",
                groups =
                    listOf(
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("garden", "Garden club", makeAdmin = true),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("walks", "Weekend walks"),
                            ProfileGroupInviteResult.Adding,
                        ),
                        ProfileGroupInviteProgress(ProfileGroupInviteTarget("books", "Book exchange")),
                    ),
            )

        val PARTIAL_FAILURE_SNAPSHOT =
            ProfileGroupInviteSnapshot(
                id = 2,
                account = "account",
                recipientName = "Maya",
                groups =
                    listOf(
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("garden", "Garden club", makeAdmin = true),
                            ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("walks", "Weekend walks", makeAdmin = true),
                            ProfileGroupInviteResult.Failed(
                                ErrorPresentation(
                                    AppText.Plain("Maya needs to refresh their key package."),
                                    "PROFILE_GROUP_INVITE diagnostic",
                                ),
                            ),
                        ),
                        ProfileGroupInviteProgress(
                            ProfileGroupInviteTarget("books", "Book exchange"),
                            ProfileGroupInviteResult.Waited,
                        ),
                    ),
                phase = ProfileGroupInvitePhase.Finished,
            )
    }
}
