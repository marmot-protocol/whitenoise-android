package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation
import dev.ipf.whitenoise.android.state.PendingGroupMembershipActivity
import dev.ipf.whitenoise.android.ui.conversation.PendingGroupMembershipRow
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class PendingGroupMembershipScreenshotTest : ShotsComposeV2Test() {
    @Test fun pendingMembersLight() {
        render()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/pending_group_members_light.png")
    }

    /** The pending rows on AMOLED black, right to left, at 1.6x font scale. */
    @Test fun pendingMembersAmoledRtlLargeText() {
        render(dark = true, amoled = true, rtl = true, fontScale = 1.6f)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/pending_group_members_amoled_rtl_large.png")
    }

    @Test fun pendingMembersNarrowLongNames() {
        render(narrow = true)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/pending_group_members_narrow.png")
    }

    private fun render(
        narrow: Boolean = false,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                Surface(modifier = Modifier.width(if (narrow) 240.dp else 360.dp).testTag(TAG)) {
                    Column {
                        PendingGroupMembershipRow(
                            PendingGroupMembershipActivity(
                                "invite",
                                OptimisticGroupRosterMutation.Invite(listOf("Ada", "Grace")),
                            ),
                            displayName = { if (narrow) "$it Example of a longer contact nickname" else it },
                        )
                        PendingGroupMembershipRow(
                            PendingGroupMembershipActivity("remove", OptimisticGroupRosterMutation.Remove("Linus")),
                            displayName = { it },
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "pending-group-members"
    }
}
