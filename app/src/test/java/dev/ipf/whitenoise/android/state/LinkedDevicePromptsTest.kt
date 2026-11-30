package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.conversation.showsAccountDevicesReady
import dev.ipf.whitenoise.android.ui.devices.LinkedDeviceChatNotice
import dev.ipf.whitenoise.android.ui.devices.linkedDeviceChatNotice
import dev.ipf.whitenoise.android.ui.share.chatRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When the linked-device prompts appear, what Devices groups together, and how long a dismissal lasts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LinkedDevicePromptsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Adding another device to this device's chats shows its progress, ahead of the missing-chats notice. */
    @Test
    fun addingProgressComesBeforeTheMissingChatsNotice() {
        val adding = LinkChatProgressFfi("sibling", false, 12u, 5u)
        val notice = linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked, adding), true, false, false)
        assertEquals(LinkedDeviceChatNotice.AddingToChats(adding), notice)
    }

    /** This device's own joining progress, or a link still awaiting its count, has its own notice, so none shows. */
    @Test
    fun ownJoiningProgressOrAwaitedCountShowsNothingHere() {
        val joining = LinkChatProgressFfi("this", true, 12u, 5u)
        val adding = LinkChatProgressFfi("sibling", false, 12u, 5u)
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked, joining, adding), true, false, false))
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked), true, true, false))
    }

    /** Finished progress is not progress; a linked device with chats then explains missing older chats. */
    @Test
    fun finishedProgressLeavesTheMissingChatsNotice() {
        val done = LinkChatProgressFfi("sibling", false, 12u, 0u)
        val notice = linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked, done), true, false, false)
        assertEquals(LinkedDeviceChatNotice.MissingOlderChats, notice)
    }

    /** The missing-chats notice needs a linked device with chats that has not dismissed it, and a snapshot at all. */
    @Test
    fun missingChatsNoticeNeedsALinkedDeviceWithChatsNotYetDismissed() {
        val linked = snapshot(NewDeviceLinkStateFfi.Linked)
        assertNull(linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false))
        assertNull(linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = true))
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Joining), true, false, false))
        assertNull(linkedDeviceChatNotice(snapshot(null), true, false, false))
        assertNull(linkedDeviceChatNotice(null, true, false, false))
    }

    /** The ready banner shows only when every condition holds; any single one failing hides it. */
    @Test
    fun readyBannerNeedsEveryCondition() {
        val shown = ReadyInputs()
        assertTrue(shown.shows())
        val hidden =
            listOf(
                shown.copy(eligible = false),
                shown.copy(activeMember = false),
                shown.copy(invitePending = true),
                shown.copy(ending = true),
                shown.copy(searchOpen = true),
                shown.copy(recoveryShown = true),
                shown.copy(coolingDown = true),
            )
        hidden.forEach { assertFalse(it.toString(), it.shows()) }
    }

    /** Devices groups MDK's per-chat answers: ready, waiting on members, on an admin, and too old. */
    @Test
    fun breakdownGroupsMdkAnswers() {
        val breakdown =
            ClosedChatsBreakdown(
                listOf(
                    ClosedChat("a", "A", AccountDevicesActivationFfi.ELIGIBLE),
                    ClosedChat("b", "B", AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE),
                    ClosedChat("c", "C", AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT),
                    ClosedChat("d", "D", AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED),
                    ClosedChat("e", "E", AccountDevicesActivationFfi.NOT_ADMIN),
                    ClosedChat("f", null, AccountDevicesActivationFfi.LEGACY_GROUP),
                ),
            )
        assertEquals(listOf("a"), breakdown.ready.map { it.groupIdHex })
        assertEquals(3, breakdown.waitingForMembers)
        assertEquals(1, breakdown.waitingForAdmin)
        assertEquals(1, breakdown.tooOld)
    }

    /**
     * Chats MDK counts as closed beyond those listed already allow linked devices yet cannot add another device; a
     * count below the list, read at another moment, never goes negative.
     */
    @Test
    fun closedChatsBeyondTheListCannotAddAnotherDevice() {
        val breakdown =
            ClosedChatsBreakdown(
                listOf(
                    ClosedChat("a", "A", AccountDevicesActivationFfi.ELIGIBLE),
                    ClosedChat("b", "B", AccountDevicesActivationFfi.NOT_ADMIN),
                ),
            )
        assertEquals(3, breakdown.cannotAddDevice(5))
        assertEquals(0, breakdown.cannotAddDevice(2))
        assertEquals(0, breakdown.cannotAddDevice(1))
    }

    /** With a chat whose answer could not be read, the chats MDK counts beyond the list have an unknown reason. */
    @Test
    fun anUnreadAnswerMakesTheUnlistedReasonUnknown() {
        val breakdown =
            ClosedChatsBreakdown(listOf(ClosedChat("a", "A", AccountDevicesActivationFfi.NOT_ADMIN)), unreadable = 1)
        assertEquals(0, breakdown.cannotAddDevice(3))
        assertEquals(2, breakdown.unknown(3))
        assertEquals(0, ClosedChatsBreakdown(breakdown.chats).unknown(3))
    }

    /** Archived ready chats are counted but never offered to the irreversible bulk action. */
    @Test
    fun archivedReadyChatsStayOutOfTheBulkAction() {
        val breakdown =
            ClosedChatsBreakdown(
                listOf(
                    ClosedChat("a", "A", AccountDevicesActivationFfi.ELIGIBLE),
                    ClosedChat("b", "B", AccountDevicesActivationFfi.ELIGIBLE, archived = true),
                ),
            )
        assertEquals(listOf("a"), breakdown.ready.map { it.groupIdHex })
        assertEquals(1, breakdown.readyArchived)
        assertEquals(0, breakdown.cannotAddDevice(2))
    }

    /** Allowing linked devices anywhere advances one shared mark, so counts read elsewhere are read again. */
    @Test
    fun allowingLinkedDevicesAdvancesTheSharedMark() {
        val notices = notices { 0L }
        val before = notices.chatsOpened
        notices.chatsOpened()
        assertEquals(before + 1, notices.chatsOpened)
    }

    /** Only chats the account is actively in count: not invites, past chats, disbanded or unrecoverable ones. */
    @Test
    fun onlyActiveChatsCanTakeLinkedDevices() {
        assertTrue(chatRow("a").activeForLinkedDevices())
        assertFalse(chatRow("a").copy(pendingConfirmation = true).activeForLinkedDevices())
        assertFalse(chatRow("a").copy(selfMembership = SelfMembershipFfi.LEFT).activeForLinkedDevices())
        assertFalse(chatRow("a").copy(lifecycleState = GroupLifecycleStateFfi.DISBANDED).activeForLinkedDevices())
        assertFalse(chatRow("a").copy(lifecycleState = GroupLifecycleStateFfi.UNRECOVERABLE).activeForLinkedDevices())
    }

    /** Dismissing the missing-chats notice lasts for this device's slot only, so linking again brings it back. */
    @Test
    fun missingChatsDismissalIsPerLinkedSlot() {
        val notices = notices { 0L }
        notices.dismissPostLinkNotice("acct", "slot-1")
        assertTrue(notices.postLinkNoticeDismissed("acct", "slot-1"))
        assertFalse(notices.postLinkNoticeDismissed("acct", "slot-2"))
        assertFalse(notices.postLinkNoticeDismissed("other", "slot-1"))
    }

    /** A dismissed ready banner stays away for three days for that chat only, then returns. */
    @Test
    fun readyBannerReturnsAfterItsCooldown() {
        var now = 1_000L
        val notices = notices { now }
        notices.dismissReadyBanner("acct", "group")
        assertTrue(notices.readyBannerCoolingDown("acct", "group"))
        assertFalse(notices.readyBannerCoolingDown("acct", "other-group"))
        now += LinkedDeviceNotices.READY_BANNER_COOLDOWN_MS - 1
        assertTrue(notices.readyBannerCoolingDown("acct", "group"))
        now += 1
        assertFalse(notices.readyBannerCoolingDown("acct", "group"))
    }

    /** Wiping an account forgets its dismissals and keeps every other account's. */
    @Test
    fun forgettingAnAccountKeepsOtherAccounts() {
        val notices = notices { 0L }
        notices.dismissPostLinkNotice("acct", "slot")
        notices.dismissReadyBanner("acct", "group")
        notices.dismissPostLinkNotice("other", "slot")
        notices.forgetAccount("acct")
        assertFalse(notices.postLinkNoticeDismissed("acct", "slot"))
        assertFalse(notices.readyBannerCoolingDown("acct", "group"))
        assertTrue(notices.postLinkNoticeDismissed("other", "slot"))
    }

    /** The ready banner's conditions, all met by default. */
    private data class ReadyInputs(
        val eligible: Boolean = true,
        val activeMember: Boolean = true,
        val invitePending: Boolean = false,
        val ending: Boolean = false,
        val searchOpen: Boolean = false,
        val recoveryShown: Boolean = false,
        val coolingDown: Boolean = false,
    ) {
        /** Whether the banner shows for these conditions. */
        fun shows() =
            showsAccountDevicesReady(
                eligible,
                activeMember,
                invitePending,
                ending,
                searchOpen,
                recoveryShown,
                coolingDown,
            )
    }

    /** A link snapshot with [newDevice]'s state and the given chat [progress]. */
    private fun snapshot(
        newDevice: NewDeviceLinkStateFfi?,
        vararg progress: LinkChatProgressFfi,
    ) = DeviceLinkSnapshotFfi(newDevice, emptyList(), emptyList(), false, progress.toList())

    /** A fresh dismissal store on cleared preferences, reading time from [now]. */
    private fun notices(now: () -> Long): LinkedDeviceNotices {
        val preferences = context.getSharedPreferences("linked-device-notices-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        return LinkedDeviceNotices(preferences, now)
    }
}
