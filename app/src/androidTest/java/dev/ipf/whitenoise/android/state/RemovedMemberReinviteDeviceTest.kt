package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.InviteDeliveryProblemFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.MdkAdoptionDeviceAcceptance
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An admin removes a member who then publishes a fresh KeyPackage, and invites them again (#2452).
 *
 * Two real native runtimes stand in for the two phones, and the inviter's own Members page is mounted over its real
 * controller. The relay refuses the second Welcome first, because that is the moment the inviter's roster and the
 * invited account disagree: the roster already lists the member, and nothing has reached them.
 */
@MdkAdoptionDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class RemovedMemberReinviteDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture = InviteDeliveryDeviceFixture(context, "member-reinvite")
    private var controller: ConversationController? = null
    private var membersMounted by mutableStateOf(true)

    /** Unmounts the page before its controller, runtimes and stores go away. */
    @After
    fun tearDown() =
        runBlocking {
            compose.runOnIdle { membersMounted = false }
            compose.waitForIdle()
            withContext(Dispatchers.Main) { controller?.onCleared() }
            fixture.release()
        }

    /** The row says the invitation is refused until a relay stores it, and only then does the invitation arrive. */
    @Test(timeout = 300_000L)
    fun reinvitedMemberIsNotShownAsReachedUntilTheirInvitationIsStored() =
        runBlocking {
            LoopbackNostrRelay(advertisedMaxLimit = RELAY_LIMIT).use { relay ->
                withTimeout(280_000L) {
                    val inviter = device("inviter", relay)
                    val invitee = device("invitee", relay)
                    val group = groupWithAcceptedMember(inviter, invitee)
                    val members = mountMembers(inviter, group)
                    awaitRow(invitee.account, shown = true)

                    remove(members, invitee, group)
                    publishFreshKeyPackage(invitee, relay)

                    relay.rejectedPublicationKinds = setOf(WELCOME_KIND)
                    val storedBefore = relay.storedGiftWrapsFor(invitee.account)
                    reinvite(members, invitee.account)
                    assertRefusedInvitationIsShown(inviter, invitee, group)
                    assertEquals("The relay kept no Welcome", storedBefore, relay.storedGiftWrapsFor(invitee.account))

                    relay.rejectedPublicationKinds = emptySet()
                    awaitInvitationLine(invitee.account, null)
                    val stored = relay.storedGiftWrapsFor(invitee.account) - storedBefore
                    assertTrue("The row settled before any relay stored the Welcome", stored.isNotEmpty())
                    assertInvitationArrives(inviter, invitee, group)
                }
            }
        }

    /** Creates the group and waits for the first, ordinary invitation to be accepted. */
    private suspend fun groupWithAcceptedMember(
        inviter: Device,
        invitee: Device,
    ): String {
        val invited = listOf(invitee.account.accountIdHex)
        val group = inviter.native.createGroup(inviter.account.label, "Reinvite", invited, null).requireCreatedGroupId()
        awaitInviteState("The first invitation", { inviter.deliveryTo(invitee, group) }) {
            invitee.native.hasPendingInvite(invitee.account, group)
        }
        invitee.native.acceptPendingInvite(invitee.account, group)
        awaitInviteState("The first membership", { invitee.membership(group) }) {
            invitee.membership(group) == SelfMembershipFfi.MEMBER &&
                !invitee.native.hasPendingInvite(invitee.account, group)
        }
        return group
    }

    /** Mounts the inviter's production Members page over a controller fed by its real runtime. */
    private suspend fun mountMembers(
        inviter: Device,
        group: String,
    ): ConversationController {
        val details = inviter.native.groupDetails(inviter.account.label, group)
        return withContext(Dispatchers.Main) {
            ConversationController(inviter.app, details.group, startOnConstruction = true)
        }.also { mounted ->
            controller = mounted
            compose.setContent {
                WhiteNoiseTheme {
                    if (membersMounted) {
                        GroupDetailsScreen(inviter.app, mounted, onBack = {}, onLeft = {}, autoOpenMembers = true)
                    }
                }
            }
        }
    }

    /** Removes [invitee] through the controller, then waits until their own device knows it. */
    private suspend fun remove(
        members: ConversationController,
        invitee: Device,
        group: String,
    ) {
        val removed =
            withContext(Dispatchers.Main) {
                members.removeMember(members.members.single { it.memberIdHex.isFor(invitee.account) })
            }
        assertTrue("The removal was not confirmed", removed)
        awaitRow(invitee.account, shown = false)
        awaitInviteState("The invitee's own removal", { invitee.membership(group) }) {
            invitee.membership(group) == SelfMembershipFfi.REMOVED
        }
        assertFalse(invitee.native.hasPendingInvite(invitee.account, group))
    }

    /** Publishes a KeyPackage the relay did not have before, through the same action Settings uses. */
    private suspend fun publishFreshKeyPackage(
        invitee: Device,
        relay: LoopbackNostrRelay,
    ) {
        val before = relay.eventIdsBy(invitee.account, KEY_PACKAGE_KIND)
        assertTrue(withContext(Dispatchers.Main) { invitee.app.publishNewKeyPackage(invitee.account.label) })
        awaitInviteState("A fresh KeyPackage", { relay.eventIdsBy(invitee.account, KEY_PACKAGE_KIND) }) {
            (relay.eventIdsBy(invitee.account, KEY_PACKAGE_KIND) - before).isNotEmpty()
        }
    }

    /** Invites [invitee] again the way the member picker does. */
    private suspend fun reinvite(
        members: ConversationController,
        invitee: AccountSummaryFfi,
    ) {
        withContext(Dispatchers.Main) { members.inviteMembers(listOf(invitee.accountIdHex), onAdmitted = {}) }
        awaitRow(invitee, shown = true)
    }

    /** The roster lists the member while MDK, the page and the member's own device all say nothing arrived. */
    private suspend fun assertRefusedInvitationIsShown(
        inviter: Device,
        invitee: Device,
        group: String,
    ) {
        awaitInvitationLine(invitee.account, REFUSED)
        assertTrue(requireNotNull(controller).members.any { it.memberIdHex.isFor(invitee.account) })
        assertEquals(
            InviteDeliveryStateFfi.Sending(InviteDeliveryProblemFfi.REFUSED_BY_RELAYS),
            inviter.deliveryTo(invitee, group),
        )
        assertFalse(invitee.native.hasPendingInvite(invitee.account, group))
        assertEquals(SelfMembershipFfi.REMOVED, invitee.membership(group))
    }

    /** The invited account itself holds the invitation, which is what the page no longer warning about it means. */
    private suspend fun assertInvitationArrives(
        inviter: Device,
        invitee: Device,
        group: String,
    ) {
        awaitInviteState("The second invitation", { inviter.deliveryTo(invitee, group) }) {
            invitee.native.hasPendingInvite(invitee.account, group)
        }
        assertEquals(InviteDeliveryStateFfi.RelayAccepted, inviter.deliveryTo(invitee, group))
    }

    /** Waits until the Members page does or does not list [member]. */
    private fun awaitRow(
        member: AccountSummaryFfi,
        shown: Boolean,
    ) = compose.waitUntil("${member.label} listed: $shown", UI_TIMEOUT_MS) {
        compose.onAllNodes(hasTestTag(member.rowTag())).fetchSemanticsNodes().isNotEmpty() == shown
    }

    /** Waits until the row of [member] says exactly [expected] about their invitation, or nothing when it is null. */
    private fun awaitInvitationLine(
        member: AccountSummaryFfi,
        @StringRes expected: Int?,
    ) = compose.waitUntil("${member.label} invitation line", UI_TIMEOUT_MS) {
        val row = hasAnyAncestor(hasTestTag(member.rowTag()))
        val shown =
            INVITATION_LINES.filter { line ->
                val node = compose.onAllNodes(hasText(context.getString(line)) and row, useUnmergedTree = true)
                node.fetchSemanticsNodes().isNotEmpty()
            }
        shown == listOfNotNull(expected)
    }

    /** Opens a started device with one generated account selected in its own app state. */
    private suspend fun device(
        name: String,
        relay: LoopbackNostrRelay,
    ): Device {
        val native = fixture.open(name, relay)
        native.start()
        val account = native.createFixtureAccount(relay)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { ref -> account.accountIdHex.takeIf { ref == account.label } ?: ref },
                accounts = listOf(account),
                activeAccountRef = account.label,
                initialMarmotRuntime = AppMarmotRuntime(fixture.directory(name).path, native),
                preferences = fixture.preferences(name),
            )
        return Device(native, account, app)
    }

    /** One phone of the scenario: its runtime, its only account and the app state over both. */
    private class Device(
        val native: Marmot,
        val account: AccountSummaryFfi,
        val app: WhiteNoiseAppState,
    ) {
        /** This account's own membership of [group], as its own store records it. */
        fun membership(group: String): SelfMembershipFfi? = native.chatListRow(account.label, group)?.selfMembership

        /** MDK's typed state of the invitation this device sent [recipient]. */
        suspend fun deliveryTo(
            recipient: Device,
            group: String,
        ) = native.inviteDeliveryState(account, group, recipient.account)
    }

    private companion object {
        const val RELAY_LIMIT = 500

        // MDK retries a refused Welcome after 30 seconds, on its next maintenance pass.
        const val UI_TIMEOUT_MS = 120_000L
        val REFUSED = R.string.group_member_invitation_delayed_refused

        // Every line the page can add for a single-device invitation that no relay has stored.
        val INVITATION_LINES =
            listOf(
                R.string.toast_invitation_queued,
                R.string.toast_invitation_sending,
                R.string.group_member_invitation_delayed,
                REFUSED,
                R.string.group_member_invitation_delayed_unreachable,
                R.string.group_member_invitation_delayed_mixed,
                R.string.group_member_invitation_delayed_no_inbox,
                R.string.group_member_invitation_undeliverable,
                R.string.group_member_invitation_undeliverable_refused,
                R.string.group_member_invitation_undeliverable_unreachable,
                R.string.group_member_invitation_undeliverable_mixed,
                R.string.group_member_invitation_undeliverable_no_inbox,
            )

        /** The test tag of this account's card on the Members page. */
        fun AccountSummaryFfi.rowTag() = "chat_info.member.$accountIdHex"

        /** Whether this member id belongs to [account]. */
        fun String.isFor(account: AccountSummaryFfi) = equals(account.accountIdHex, ignoreCase = true)
    }
}
