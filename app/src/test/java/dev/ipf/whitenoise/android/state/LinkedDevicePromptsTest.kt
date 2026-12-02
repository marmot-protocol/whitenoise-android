package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.ui.conversation.showsAccountDevicesReady
import dev.ipf.whitenoise.android.ui.devices.LinkedDeviceChatNotice
import dev.ipf.whitenoise.android.ui.devices.chatSyncInfoEntry
import dev.ipf.whitenoise.android.ui.devices.linkedDeviceChatNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When the linked-device prompts appear and how long a dismissal lasts. */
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
        val sibling = LinkChatProgressFfi("sibling", false, 12u, 0u, closed = 7u)
        val thisDevice = LinkChatProgressFfi("this", true, 9u, 0u, closed = 3u)
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, sibling, thisDevice)
        val notice = linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false)
        assertEquals(LinkedDeviceChatNotice.MissingOlderChats(3u), notice)
    }

    /** An inventory with only closed chats still explains the empty list after linking. */
    @Test
    fun missingChatsNoticeShowsWhenEveryChatStayedBehind() {
        val closed = LinkChatProgressFfi("this", true, 0u, 0u, closed = 3u)
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, closed)
        val notice = linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false)
        assertEquals(LinkedDeviceChatNotice.MissingOlderChats(3u), notice)
    }

    /** Zero closed chats leaves an empty list alone and otherwise keeps the general explanation. */
    @Test
    fun zeroClosedChatsDoesNotAddACountToTheNotice() {
        val done = LinkChatProgressFfi("this", true, 12u, 0u, closed = 0u)
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, done)
        assertNull(linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false))
        val notice = linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false)
        assertEquals(LinkedDeviceChatNotice.MissingOlderChats(null), notice)
    }

    /** Another device's report says nothing about which chats stayed behind when this device was linked. */
    @Test
    fun missingChatsNoticeIgnoresOtherDevicesWhenOwnInventoryIsMissing() {
        val sibling = LinkChatProgressFfi("sibling", false, 12u, 0u, closed = 7u)
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, sibling)
        val notice = linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false)
        assertEquals(LinkedDeviceChatNotice.MissingOlderChats(null), notice)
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

    /** Devices offers the explanation only while MDK counts chats closed to linked devices, as iOS does. */
    @Test
    fun devicesOffersTheExplanationOnlyWithClosedChats() {
        val open = {}
        assertEquals(open, chatSyncInfoEntry(2, open))
        assertNull(chatSyncInfoEntry(0, open))
        assertNull(chatSyncInfoEntry(null, open))
    }

    /** Allowing linked devices anywhere advances one shared mark, so counts read elsewhere are read again. */
    @Test
    fun allowingLinkedDevicesAdvancesTheSharedMark() {
        val notices = notices { 0L }
        val before = notices.chatsOpened
        notices.chatsOpened()
        assertEquals(before + 1, notices.chatsOpened)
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
