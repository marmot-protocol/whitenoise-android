package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.ui.group.GroupDisbandStatus
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Covers the information about disbanding blockers visible to each role. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h200dp-mdpi")
class GroupDisbandBlockersScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** Admins see the members' displayed names in place of raw account IDs. */
    @Test
    fun adminSeesBlockerNames() {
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

    /** A blocked non-admin sees the guidance about their own account. */
    @Test
    fun memberSeesOwnBlocker() {
        val management =
            groupConversationSnapshotFixture("Weekend hikers", admin = false).managementState.copy(
                hasDisbandingBlockers = true,
                ownAccountBlocksDisbanding = true,
            )
        show {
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
    }

    /** A stale admin snapshot cannot expose other blockers after the viewer loses the role. */
    @Test
    fun demotedAdminOnlySeesOwnBlocker() {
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

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface { Column { content() } }
            }
        }
    }
}
