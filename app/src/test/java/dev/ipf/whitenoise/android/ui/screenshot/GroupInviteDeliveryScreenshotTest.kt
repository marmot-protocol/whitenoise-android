package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.InviteDeliveryProblemFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.InviteDeliveryNote
import dev.ipf.whitenoise.android.state.InviteDeliveryRecord
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus
import dev.ipf.whitenoise.android.state.inboxRelayInstructionsRes
import dev.ipf.whitenoise.android.state.inviteDeliveryNote
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.group.MemberInboxInstructionsAction
import dev.ipf.whitenoise.android.ui.group.PendingGroupInviteRow
import dev.ipf.whitenoise.android.ui.group.invitationStatusLine
import dev.ipf.whitenoise.android.ui.group.memberInvitationLine
import dev.ipf.whitenoise.android.ui.group.memberRoleLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The inviter's Members rows name each invitation's state on a wrapping line below the role, never a key or relay. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupInviteDeliveryScreenshotTest : ShotsComposeTest() {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test fun inviteDeliveryRowsLight() = capture("group_invite_delivery_rows_light")

    /** Captures the Members invitation delivery rows and Copy instructions actions on an AMOLED dark surface. */
    @Test fun inviteDeliveryRowsAmoled() = capture("group_invite_delivery_rows_amoled", amoled = true)

    /**
     * Captures the Members invitation delivery rows and Copy instructions actions at 200% font scale in RTL. All rows
     * at 200% text exceed h780dp; the production list scrolls, so this fixture is taller.
     */
    @Test
    @Config(qualifiers = "en-w360dp-h1400dp-mdpi")
    fun inviteDeliveryRowsLargeRtl() = capture("group_invite_delivery_rows_large_rtl", largeRtl = true)

    /** Tapping Copy instructions copies cause- and state-accurate guidance without retry prompts on terminal states. */
    @Test fun copyInboxInstructionsActionCopiesGroupGuidance() {
        val copied = mutableListOf<String>()
        val deliveries = deliveries()
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    listOf("Grace Hopper" to GRACE, "Linus Torvalds" to LINUS).forEach { (title, hex) ->
                        val note = inviteDeliveryNote(deliveries.deliveries, hex, mutationPending = false)
                        PersonRow(
                            segmented = false,
                            title = title,
                            subtitle = memberRoleLabel(isAdmin = false, updating = false),
                            secondaryContent = note?.let(::invitationStatusLine),
                            avatarSeed = hex,
                            avatarUrl = null,
                        )
                        note?.inboxRelayInstructionsRes()?.let { instructionsRes ->
                            MemberInboxInstructionsAction(hex, instructionsRes) { copied += it }
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithText(app.getString(R.string.group_member_invitation_delayed_no_inbox)).assertExists()
        composeRule.onNodeWithTag("group-member-copy-inbox.$GRACE").performClick()
        composeRule.onNodeWithTag("group-member-copy-inbox.$LINUS").performClick()
        val expectedRetrying = app.getString(R.string.group_invite_inbox_instructions_no_inbox_retrying)
        val expectedNoInboxTerminal = app.getString(R.string.group_invite_inbox_instructions_no_inbox_terminal)
        val expectedRefused = app.getString(R.string.group_invite_inbox_instructions_refused_terminal)
        val addInboxLabel = app.getString(R.string.relay_health_add_inbox)
        val checkInboxLabel = app.getString(R.string.relay_health_check)
        assertEquals(listOf(expectedRetrying, expectedRefused), copied)
        assert(expectedRetrying.contains(addInboxLabel))
        assert(!expectedRetrying.contains(checkInboxLabel))
        assert(expectedNoInboxTerminal.contains(addInboxLabel))
        assert(!expectedNoInboxTerminal.contains(checkInboxLabel))
        assert(!expectedNoInboxTerminal.contains("try again", ignoreCase = true))
        assert(expectedRefused.contains(checkInboxLabel))
        assert(!expectedRefused.contains("try again", ignoreCase = true))
        assert(!expectedRefused.contains("reached", ignoreCase = true))
    }

    @Test fun memberRowShowsItsInvitationStateBelowTheRole() {
        adaRow(updating = false)
        composeRule.onNodeWithText(app.getString(R.string.member)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_sending)).assertExists()
    }

    @Test fun pendingRosterChangeHidesAnOlderInvitationState() {
        adaRow(updating = true)
        composeRule.onNodeWithText(app.getString(R.string.group_member_updating)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_sending)).assertDoesNotExist()
    }

    /** Ada's member row as Members renders it, with her invitation still sending. */
    private fun adaRow(updating: Boolean) {
        val deliveries = deliveries()
        composeRule.setContent {
            WhiteNoiseTheme {
                PersonRow(
                    segmented = false,
                    title = "Ada Lovelace",
                    subtitle = memberRoleLabel(isAdmin = false, updating = updating),
                    secondaryContent = memberInvitationLine(deliveries, ADA, mutationPending = updating),
                    avatarSeed = "ada",
                    avatarUrl = null,
                )
            }
        }
    }

    /** Renders the representative delivery states and captures a Roborazzi baseline for [name]. */
    private fun capture(
        name: String,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val deliveries = deliveries()
        composeRule.setContent {
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                rtl = largeRtl,
            ) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    Column {
                        ROWS.forEach { (title, memberIdHex, isAdmin) ->
                            val note = inviteDeliveryNote(deliveries.deliveries, memberIdHex, mutationPending = false)
                            PersonRow(
                                segmented = false,
                                title = title,
                                subtitle = memberRoleLabel(isAdmin, updating = false),
                                secondaryContent = note?.let(::invitationStatusLine),
                                avatarSeed = memberIdHex,
                                avatarUrl = null,
                            )
                            note?.inboxRelayInstructionsRes()?.let { instructionsRes ->
                                MemberInboxInstructionsAction(memberIdHex, instructionsRes) {}
                            }
                        }
                        // The Waiting invitee's passive row, as GroupPendingInviteRow renders it.
                        PendingGroupInviteRow(
                            title = "Katherine Johnson",
                            subtitle = null,
                            avatarSeed = "katherine",
                            avatarUrl = null,
                            onClick = null,
                            status = invitationStatusLine(InviteDeliveryNote.Queued),
                        )
                    }
                }
            }
        }

        // Each wrapping status is whole in semantics, including at 200% text.
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_sending)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.group_member_invitation_delayed_no_inbox)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.group_member_invitation_undeliverable_refused)).assertExists()
        composeRule.onNodeWithTag("group-member-copy-inbox.$GRACE").assertExists()
        composeRule.onNodeWithTag("group-member-copy-inbox.$LINUS").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_queued)).assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Builds the fixture delivery map covering sending, delayed, undeliverable, partial, and complete rows. */
    private fun deliveries(): GroupInviteDeliveries {
        val records =
            listOf(
                record(ADA, InviteDeliveryStatus.SENDING),
                record(GRACE, InviteDeliveryStatus.DELAYED, problem = InviteDeliveryProblemFfi.NO_INBOX_RELAYS),
                record(LINUS, InviteDeliveryStatus.UNDELIVERABLE, problem = InviteDeliveryProblemFfi.REFUSED_BY_RELAYS),
                record(MARGARET, InviteDeliveryStatus.RELAY_STORED, devices = 3, stored = 2),
                record(ALAN, InviteDeliveryStatus.RELAY_STORED, devices = 2, stored = 2),
            )
        return GroupInviteDeliveries(ACCOUNT, GROUP, { records }) { true }.also { runBlocking { it.refresh() } }
    }

    /** Builds one fixture [InviteDeliveryRecord] for the screenshot roster. */
    private fun record(
        recipient: String,
        status: InviteDeliveryStatus,
        devices: Int = 1,
        stored: Int = 0,
        problem: InviteDeliveryProblemFfi? = null,
    ) = InviteDeliveryRecord(GROUP, recipient, status, devices, stored, problem)

    private companion object {
        const val TAG = "group-invite-delivery-rows"
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val ADA = "aa01"
        const val GRACE = "bb02"
        const val LINUS = "cc03"
        const val MARGARET = "dd04"
        const val ALAN = "ee05"

        /** Alan's invitation reached a relay for every device, so his row shows only his role. */
        val ROWS =
            listOf(
                Triple("Ada Lovelace", ADA, false),
                Triple("Grace Hopper", GRACE, true),
                Triple("Linus Torvalds", LINUS, false),
                Triple("Margaret Hamilton", MARGARET, false),
                Triple("Alan Turing", ALAN, false),
            )
    }
}
