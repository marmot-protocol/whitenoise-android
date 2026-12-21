package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.externalTreeInviteOwners
import dev.ipf.whitenoise.android.state.forgetAccountRuntimeMirrors
import dev.ipf.whitenoise.android.state.publishExternalTreeInviteRuntime
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Untrusted sender and host names cannot corrupt the consent card, and its holders end with their account. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ExternalTreeInviteCardSafetyTest : ShotsComposeV2Test() {
    /** A sender still warming up, or one whose name is only whitespace or BiDi controls, adds no sender line. */
    @Test
    fun blankSenderNamesOmitTheSenderLine() {
        var sender by mutableStateOf<String?>("")
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(INVITE, senderName = sender, enabled = true, onDecline = {}, onLoad = {})
            }
        }
        for (name in listOf("", "   ", "\u2067\u2069\u200E", "\u202E\n\t\u200B")) {
            composeRule.runOnIdle { sender = name }
            composeRule.onNodeWithText("media.example.org", substring = true).assertIsDisplayed()
            composeRule.onAllNodesWithText("Invited to chat by", substring = true).assertCountEquals(0)
        }
    }

    /** With no printable host name the card uses its generic server sentence instead of an empty slot. */
    @Test
    fun hostlessInviteUsesTheGenericServerSentence() {
        var hosts by mutableStateOf(emptyList<ExternalTreeInviteHostFfi>())
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(
                    INVITE.copy(externalHosts = hosts),
                    senderName = "Bob",
                    enabled = true,
                    onDecline = {},
                    onLoad = {},
                )
            }
        }
        val blank =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "", unicode = " "),
                ExternalTreeInviteHostFfi(ascii = "\u2066\u2069\n", unicode = "\u202E\t"),
            )
        for (current in listOf(emptyList(), blank)) {
            composeRule.runOnIdle { hosts = current }
            composeRule
                .onNodeWithText("are on a server outside White Noise’s usual servers.", substring = true)
                .assertIsDisplayed()
            composeRule.onAllNodesWithText(", outside", substring = true).assertCountEquals(0)
            composeRule.onAllNodesWithText("are on ,", substring = true).assertCountEquals(0)
        }
    }

    /** Returning to an earlier invite within the cooldown restarts it instead of enabling that card at once. */
    @Test
    fun quickReturnToAnEarlierInviteKeepsTheCooldown() {
        var invite by mutableStateOf(INVITE)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(invite, senderName = "Bob", enabled = true, onDecline = {}, onLoad = {})
            }
        }
        val load = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG)
        val decline = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG)
        load.assertIsEnabled()
        composeRule.runOnIdle {
            invite = INVITE.copy(deliveryIdHex = "d".repeat(64))
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        load.assertIsNotEnabled()
        composeRule.mainClock.advanceTimeBy(200)
        composeRule.runOnIdle {
            invite = INVITE
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        load.assertIsNotEnabled()
        decline.assertIsNotEnabled()
        composeRule.mainClock.advanceTimeBy(400)
        load.assertIsNotEnabled()
        decline.assertIsNotEnabled()
        composeRule.mainClock.advanceTimeBy(150)
        load.assertIsEnabled()
        decline.assertIsEnabled()
    }

    /** Sign-out and wipe close the account's holder; a runtime change closes the rest; later lookups start fresh. */
    @Test
    fun accountEndAndRuntimeChangeCloseHolders() {
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "alice",
            )
        val runtime = Any()
        val owners = state.externalTreeInviteOwners()
        val alice = owners.get("alice", 0, runtime) { ExternalTreeInviteFixtures.owner(read = { listOf(INVITE) }) }
        val bob = owners.get("bob", 0, runtime) { ExternalTreeInviteFixtures.owner(read = { listOf(INVITE) }) }
        runBlocking {
            alice.refresh()
            bob.refresh()
        }

        state.forgetAccountRuntimeMirrors("alice")

        assertFalse(alice.isOpen)
        assertTrue(alice.invites.isEmpty())
        assertTrue(bob.isOpen)
        val signedIn = owners.get("alice", 0, runtime) { ExternalTreeInviteFixtures.owner(read = { emptyList() }) }
        assertNotSame(alice, signedIn)
        assertTrue(signedIn.isOpen && signedIn.invites.isEmpty())

        state.publishExternalTreeInviteRuntime {}

        assertFalse(bob.isOpen)
        assertTrue(bob.invites.isEmpty())
        val rebound = owners.get("bob", 0, runtime) { ExternalTreeInviteFixtures.owner(read = { emptyList() }) }
        assertNotSame(bob, rebound)
    }

    private companion object {
        val INVITE: PendingExternalTreeInviteFfi =
            ExternalTreeInviteFixtures.INVITE.copy(
                externalHosts =
                    listOf(ExternalTreeInviteHostFfi(ascii = "media.example.org", unicode = "media.example.org")),
            )
    }
}
