package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.InviteDeliveryNote
import dev.ipf.whitenoise.android.state.InviteDeliveryRecord
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.group.PendingGroupInviteRow
import dev.ipf.whitenoise.android.ui.group.invitationStatusLine
import dev.ipf.whitenoise.android.ui.group.memberInvitationLine
import dev.ipf.whitenoise.android.ui.group.memberRoleLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The inviter's Members rows name each invitation's state on a wrapping line below the role, never a key or relay. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupInviteDeliveryScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun inviteDeliveryRowsLight() = capture("group_invite_delivery_rows_light")

    @Test
    fun inviteDeliveryRowsAmoled() = capture("group_invite_delivery_rows_amoled", amoled = true)

    // All six rows at 200% text exceed h780dp; the production list scrolls, so this fixture is taller.
    @Test
    @Config(qualifiers = "en-w360dp-h1200dp-mdpi")
    fun inviteDeliveryRowsLargeRtl() = capture("group_invite_delivery_rows_large_rtl", largeRtl = true)

    @Test
    fun memberRowShowsItsInvitationStateBelowTheRole() {
        adaRow(updating = false)

        composeRule.onNodeWithText(app.getString(R.string.member)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_sending)).assertExists()
    }

    @Test
    fun pendingRosterChangeHidesAnOlderInvitationState() {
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

    private fun capture(
        name: String,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val deliveries = deliveries()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled, fontScale = if (largeRtl) 2f else 1f) {
                    Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                        Column {
                            ROWS.forEach { (title, memberIdHex, isAdmin) ->
                                PersonRow(
                                    segmented = false,
                                    title = title,
                                    subtitle = memberRoleLabel(isAdmin, updating = false),
                                    secondaryContent =
                                        memberInvitationLine(deliveries, memberIdHex, mutationPending = false),
                                    avatarSeed = memberIdHex,
                                    avatarUrl = null,
                                )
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
        }

        // Each wrapping status is whole in semantics, including at 200% text.
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_sending)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.toast_invitation_queued)).assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun deliveries(): GroupInviteDeliveries {
        val records =
            listOf(
                record(ADA, InviteDeliveryStatus.SENDING),
                record(GRACE, InviteDeliveryStatus.DELAYED),
                record(LINUS, InviteDeliveryStatus.UNDELIVERABLE),
                record(MARGARET, InviteDeliveryStatus.RELAY_STORED, devices = 3, stored = 2),
                record(ALAN, InviteDeliveryStatus.RELAY_STORED, devices = 2, stored = 2),
            )
        return GroupInviteDeliveries(ACCOUNT, GROUP, { records }) { true }.also { runBlocking { it.refresh() } }
    }

    private fun record(
        recipient: String,
        status: InviteDeliveryStatus,
        devices: Int = 1,
        stored: Int = 0,
    ) = InviteDeliveryRecord(GROUP, recipient, status, devices, stored)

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
