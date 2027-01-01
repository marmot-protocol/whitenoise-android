package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.DisbandFailureReasonFfi
import dev.ipf.marmotkit.DisbandRequestFfi
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.ui.group.GroupDisbandStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Covers the information about disbanding blockers visible to each role. */
@Config(qualifiers = "en-rUS-w360dp-h200dp-mdpi")
class GroupDisbandBlockersScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val compose = createComposeRule()

    /** Admins see the members' displayed names in place of raw account IDs. */
    @Test fun adminSeesBlockerNames() {
        val firstId = "b".repeat(64)
        val secondId = "c".repeat(64)
        val names = mapOf(firstId to "Bob", secondId to "Carol")
        val management =
            groupConversationSnapshotFixture("Weekend hikers", admin = true).managementState.copy(
                hasDisbandingBlockers = true,
                disbandingBlockers = listOf(firstId, secondId),
            )
        show {
            GroupDisbandStatus(
                management = management,
                isCurrentAdmin = true,
                displayName = { names.getValue(it) },
                requestProfiles = {},
            ) {}
        }
        compose.onNodeWithText("Waiting for Bob and Carol to use an app that supports group disbanding.").assertExists()
        compose.onNodeWithText(firstId, substring = true).assertDoesNotExist()
        compose.onRoot().captureRoboImage("src/test/snapshots/group_disband_blockers_admin_light.png")
    }

    /** A blocked non-admin gets guidance that remains legible at large text sizes. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w320dp-h400dp-mdpi")
    fun memberSeesOwnBlocker() {
        val management =
            groupConversationSnapshotFixture("Weekend hikers", admin = false).managementState.copy(
                hasDisbandingBlockers = true,
                ownAccountBlocksDisbanding = true,
            )
        show(dark = true, rtl = true) {
            GroupDisbandStatus(
                management = management,
                isCurrentAdmin = false,
                displayName = { error("A member has no blocker names to resolve") },
                requestProfiles = { error("A member has no blocker profiles to request") },
            ) {}
        }
        compose
            .onNodeWithText("Your account is blocking disbanding. Check for app updates on your devices.")
            .assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/group_disband_blockers_member_amoled_rtl.png")
    }

    /** A stale admin snapshot cannot expose other blockers after the viewer loses the role. */
    @Test fun demotedAdminOnlySeesOwnBlocker() {
        val management =
            groupConversationSnapshotFixture("Weekend hikers", admin = true).managementState.copy(
                hasDisbandingBlockers = true,
                ownAccountBlocksDisbanding = true,
                disbandingBlockers = listOf("b".repeat(64)),
            )
        show {
            GroupDisbandStatus(
                management = management,
                isCurrentAdmin = false,
                displayName = { error("A former admin has no blocker names to resolve") },
                requestProfiles = { error("A former admin has no blocker profiles to request") },
            ) {}
        }
        compose
            .onNodeWithText("Your account is blocking disbanding. Check for app updates on your devices.")
            .assertExists()
        compose.onNodeWithText("Waiting for", substring = true).assertDoesNotExist()
    }

    /** Every disband failure reason reads as a sentence, never as MarmotKit's enum constant. */
    @Test fun failedDisbandExplainsEachReasonInWords() {
        assertEquals(DisbandFailureReasonFfi.entries.toSet(), FAILURE_TEXT.keys)
        var reason by mutableStateOf(DisbandFailureReasonFfi.NO_LONGER_ADMIN)
        show { failedStatus(reason) }
        FAILURE_TEXT.forEach { (next, text) ->
            reason = next
            compose.onNodeWithText(text).assertExists()
            compose.onNodeWithText(next.name, substring = true).assertDoesNotExist()
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/group_disband_failed_not_admin_light.png")
    }

    /** A long failure reason wraps legibly in a narrow, enlarged right-to-left layout. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w320dp-h400dp-mdpi")
    fun failedDisbandReasonWrapsInRightToLeftAtLargeText() {
        show(dark = true, rtl = true) { failedStatus(DisbandFailureReasonFfi.NO_LONGER_MEMBER) }
        compose.onNodeWithText(FAILURE_TEXT.getValue(DisbandFailureReasonFfi.NO_LONGER_MEMBER)).assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/group_disband_failed_not_member_amoled_rtl.png")
    }

    /** The disband status of an admin whose disband request failed for [reason]. */
    @Composable
    private fun failedStatus(reason: DisbandFailureReasonFfi) {
        val management =
            groupConversationSnapshotFixture("Weekend hikers", admin = true).managementState.copy(
                disbandRequest = DisbandRequestFfi.Failed(requestedAtMs = 1uL, reason = reason),
            )
        GroupDisbandStatus(
            management = management,
            isCurrentAdmin = true,
            displayName = { it },
            requestProfiles = {},
        ) {}
    }

    /** Uses the Group Info theme with a narrow, enlarged RTL state for the member notice. */
    private fun show(
        dark: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = dark,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface { Column { content() } }
            }
        }
    }

    private companion object {
        /** The English line each failure reason shows, ending on the reason the light screenshot captures. */
        val FAILURE_TEXT =
            mapOf(
                DisbandFailureReasonFfi.NO_LONGER_MEMBER to "You’re no longer a member of this group.",
                DisbandFailureReasonFfi.NO_LONGER_ADMIN to "You’re no longer an admin of this group.",
            ).mapValues { (_, reason) -> "Disbanding failed · $reason" }
    }
}
