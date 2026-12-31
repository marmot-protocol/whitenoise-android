package dev.ipf.whitenoise.android.ui.common

import android.os.Looper
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.FRIEND
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.WARNING
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.directRow
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.After
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A member list after a cold start, with two people from direct chats that only the complete chat list holds. One is a
 * member and shares a followed member's name; the other is not a member, and a stranger in the group copies that name.
 */
@Config(qualifiers = "en-w360dp-h440dp-xhdpi")
class KnownNamesScreenshotTest : ShotsComposeV2Test() {
    private val fixture =
        DirectChatPeersFixture(
            stored = mapOf(FRIEND to ALICE, KNOWN to ALICE, STRANGER to RILEY, OUTSIDER to RILEY),
            cold = true,
        )

    /** Ends the controllers and the app state of the picture. */
    @After
    fun close() = fixture.close()

    /** The older contact has no warning and the copier has one. */
    @Test
    fun memberList() {
        fixture.complete =
            { listOf(presentedRow(GROUP), directRow(OLDER, KNOWN), directRow(OUTSIDER_CHAT, OUTSIDER)) }
        val controller = fixture.conversation(pending = false)
        fixture.show(composeRule) {
            ShotsTheme(darkTheme = true, amoled = true) {
                LaunchedEffect(controller) { controller.retryMembers() }
                GroupDetailsScreen(fixture.state, controller, onBack = {}, onLeft = {}, autoOpenMembers = true)
            }
        }
        awaitFinalWarnings()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/known_names_member_list_amoled.png")
    }

    /**
     * Waits until all names and roles are shown and the chat list and the stored names are read. The copier's warning
     * needs both reads and comes with the index that clears the older contact, so nothing changes after it.
     */
    private fun awaitFinalWarnings() =
        composeRule.waitUntil("the final warnings", WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            Snapshot.sendApplyNotifications()
            shown(ALICE) == 2 &&
                shown(RILEY) == 1 &&
                shown("Member") == MEMBERS &&
                shown("Possible impersonator") == 1 &&
                shown(WARNING) == 0
        }

    private fun shown(text: String): Int {
        val nodes = composeRule.onAllNodes(hasText(text), useUnmergedTree = true)
        return nodes.fetchSemanticsNodes().size
    }

    private companion object {
        const val WAIT_MS = 30_000L
        const val MEMBERS = 4
        const val ALICE = "Alice Moreau"
        const val RILEY = "Riley Chen"
        val OUTSIDER = "e1".repeat(32)
        val OUTSIDER_CHAT = "c3".repeat(32)
    }
}
