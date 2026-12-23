package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.whitenoise.android.state.noticeFor
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The invitation belongs to this group even when the person whose key changed is not the inviter. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InviteKeyCheckTest : ShotsComposeTest() {
    /** Only the last confirmation releases Accept. A profile alert or another group's Welcome cannot hold it. */
    @Test
    fun checksOnlyLeavesInThePendingGroup() {
        val commit = observedPeerKey()
        val welcome =
            commit.copy(
                source = PeerPqKeyAlertSourceFfi.WELCOME,
                accountIdHex = "e".repeat(64),
                observedPqKeyHashHex = null,
            )
        val unrelated =
            listOf(
                welcome.copy(groupIdHex = "another"),
                commit.copy(groupIdHex = null, source = PeerPqKeyAlertSourceFfi.KEY_PACKAGE),
            )
        val id = requireNotNull(commit.groupIdHex)
        assertEquals(InviteKeyCheck.BLOCKED, (unrelated + welcome + commit).inviteKeyCheck(id))
        assertEquals(InviteKeyCheck.BLOCKED, (unrelated + commit).inviteKeyCheck(id))
        assertEquals(InviteKeyCheck.BLOCKED, (unrelated + welcome).inviteKeyCheck(id))
        assertEquals(InviteKeyCheck.CLEAR, unrelated.inviteKeyCheck(id))
    }

    /** Confirming the missing key clears this contact's pins but can leave their changed-key alert visible. */
    @Test
    fun unpinnedObservationDoesNotKeepAcceptBlocked() {
        val changed = observedPeerKey()
        val id = requireNotNull(changed.groupIdHex)
        val missing = changed.copy(source = PeerPqKeyAlertSourceFfi.WELCOME, observedPqKeyHashHex = null)
        val leftover = changed.copy(pinnedPqKeyHashHex = null)
        val otherContact = missing.copy(accountIdHex = "e".repeat(64))
        assertEquals(InviteKeyCheck.BLOCKED, listOf(missing, changed).inviteKeyCheck(id))
        assertEquals(InviteKeyCheck.CLEAR, listOf(leftover).inviteKeyCheck(id))
        assertEquals(InviteKeyCheck.BLOCKED, listOf(leftover, otherContact).inviteKeyCheck(id))
    }

    /** An older Welcome must not force a trust decision for someone other than the contact blocking Accept. */
    @Test
    fun reviewPrioritizesTheRemainingPinnedConflict() {
        val changed = observedPeerKey()
        val id = requireNotNull(changed.groupIdHex)
        val leftover = changed.copy(pinnedPqKeyHashHex = null)
        val blocker = changed.copy(accountIdHex = "e".repeat(64))
        val welcome = blocker.copy(source = PeerPqKeyAlertSourceFfi.WELCOME, observedPqKeyHashHex = null)
        for (source in listOf(PeerPqKeyAlertSourceFfi.WELCOME, PeerPqKeyAlertSourceFfi.COMMIT)) {
            val alerts = listOf(leftover.copy(source = source), blocker)
            assertEquals(InviteKeyCheck.BLOCKED, alerts.inviteKeyCheck(id))
            assertEquals(blocker, alerts.noticeFor(id, null)?.alert)
            assertEquals(welcome, (alerts + welcome).noticeFor(id, null)?.alert)
        }
        assertEquals(leftover, listOf(leftover).noticeFor(id, null)?.alert)
    }

    /** Failed reads can be retried. Review never joins on the recipient's behalf. */
    @Test
    fun onlyAcceptWaitsForConfirmation() {
        val check = mutableStateOf(InviteKeyCheck.CHECKING)
        var accepted = 0
        var declined = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                InvitationActions(
                    inviterName = "Sam",
                    mutationInFlight = false,
                    keyCheck = check.value,
                    retryKeys = { check.value = InviteKeyCheck.BLOCKED },
                    onAccept = { accepted++ },
                    onDecline = { declined++ },
                    modifier = Modifier.testTag("invite"),
                )
            }
        }
        composeRule.onNodeWithText("Checking keys…").assertIsDisplayed()
        composeRule.onNodeWithText("Accept").assertIsNotEnabled()
        composeRule.runOnIdle { check.value = InviteKeyCheck.FAILED }
        composeRule.onNodeWithText("Checking keys…").assertDoesNotExist()
        composeRule.onNodeWithText("Couldn’t check keys").assertIsDisplayed()
        composeRule.onNodeWithText("Accept").assertIsNotEnabled()
        composeRule.onNodeWithText("Retry checking keys").performClick()
        composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()
        composeRule.onNodeWithText("Check the notice above before you join.").assertIsDisplayed()
        composeRule.onNodeWithText("Accept").assertIsNotEnabled()
        composeRule.onNodeWithTag("invite").captureRoboImage("src/test/snapshots/invite_key_blocked.png")
        composeRule.onNodeWithText("Decline").assertIsEnabled().performClick()
        composeRule.runOnIdle { check.value = InviteKeyCheck.CLEAR }
        composeRule.onNodeWithText("Check the notice above before you join.").assertDoesNotExist()
        composeRule.onNodeWithText("Checking keys…").assertDoesNotExist()
        composeRule.onNodeWithText("Couldn’t check keys").assertDoesNotExist()
        assertEquals(1, declined)
        assertEquals(0, accepted)
        composeRule.onNodeWithText("Accept").assertIsEnabled().performClick()
        assertEquals(1, accepted)
    }
}
