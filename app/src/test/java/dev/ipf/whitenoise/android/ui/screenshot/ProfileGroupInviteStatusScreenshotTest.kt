package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.InviteAcceptance
import dev.ipf.whitenoise.android.state.ProfileGroupInvitePhase
import dev.ipf.whitenoise.android.state.ProfileGroupInviteProgress
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteSnapshot
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.ui.conversation.messages.ProfileGroupInviteDetails
import dev.ipf.whitenoise.android.ui.conversation.messages.ProfileGroupInviteStatus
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
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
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
