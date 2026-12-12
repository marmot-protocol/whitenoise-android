package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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

    @Test
    fun addingProgressComesBeforeTheMissingChatsNotice() {
        val adding = LinkChatProgressFfi("sibling", false, 12u, 5u)
        assertEquals(
            LinkedDeviceChatNotice.AddingToChats(adding),
            linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked, adding), true, false, false),
        )
    }

    @Test
    fun ownJoiningProgressOrAwaitedCountShowsNothingHere() {
        val joining = LinkChatProgressFfi("this", true, 12u, 5u)
        val adding = LinkChatProgressFfi("sibling", false, 12u, 5u)
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked, joining, adding), true, false, false))
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Linked), true, true, false))
    }

    @Test
    fun finishedProgressLeavesTheMissingChatsNotice() {
        val sibling = LinkChatProgressFfi("sibling", false, 12u, 0u, closed = 7u)
        val thisDevice = LinkChatProgressFfi("this", true, 9u, 0u, closed = 3u)
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, sibling, thisDevice)
        assertEquals(
            LinkedDeviceChatNotice.MissingOlderChats(3u),
            linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false),
        )
    }

    @Test
    fun missingChatsNoticeShowsWhenEveryChatStayedBehind() {
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, LinkChatProgressFfi("this", true, 0u, 0u, closed = 3u))
        assertEquals(
            LinkedDeviceChatNotice.MissingOlderChats(3u),
            linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false),
        )
    }

    @Test
    fun zeroClosedChatsDoesNotAddACountToTheNotice() {
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, LinkChatProgressFfi("this", true, 12u, 0u, closed = 0u))
        assertNull(linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false))
        assertEquals(
            LinkedDeviceChatNotice.MissingOlderChats(null),
            linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false),
        )
    }

    @Test
    fun missingChatsNoticeIgnoresOtherDevicesWhenOwnInventoryIsMissing() {
        val linked = snapshot(NewDeviceLinkStateFfi.Linked, LinkChatProgressFfi("sibling", false, 12u, 0u, closed = 7u))
        assertEquals(
            LinkedDeviceChatNotice.MissingOlderChats(null),
            linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = false),
        )
    }

    @Test
    fun missingChatsNoticeNeedsALinkedDeviceWithChatsNotYetDismissed() {
        val linked = snapshot(NewDeviceLinkStateFfi.Linked)
        assertNull(linkedDeviceChatNotice(linked, hasChats = false, awaiting = false, postLinkDismissed = false))
        assertNull(linkedDeviceChatNotice(linked, hasChats = true, awaiting = false, postLinkDismissed = true))
        assertNull(linkedDeviceChatNotice(snapshot(NewDeviceLinkStateFfi.Joining), true, false, false))
        assertNull(linkedDeviceChatNotice(snapshot(null), true, false, false))
        assertNull(linkedDeviceChatNotice(null, true, false, false))
    }

    @Test
    fun readyBannerNeedsEveryCondition() {
        val shown = ReadyInputs()
        assertTrue(shown.shows())
        listOf(
            shown.copy(eligible = false),
            shown.copy(activeMember = false),
            shown.copy(invitePending = true),
            shown.copy(ending = true),
            shown.copy(searchOpen = true),
            shown.copy(recoveryShown = true),
            shown.copy(coolingDown = true),
        ).forEach { assertFalse(it.toString(), it.shows()) }
    }

    @Test
    fun devicesOffersTheExplanationOnlyWithClosedChats() {
        val open = {}
        assertEquals(open, chatSyncInfoEntry(2, open))
        assertNull(chatSyncInfoEntry(0, open))
        assertNull(chatSyncInfoEntry(null, open))
    }

    @Test
    fun allowingLinkedDevicesAdvancesTheSharedMark() {
        val notices = notices { 0L }
        val before = notices.chatsOpened
        notices.chatsOpened()
        assertEquals(before + 1, notices.chatsOpened)
    }

    @Test
    fun missingChatsDismissalIsPerLinkedSlot() {
        val notices = notices { 0L }
        notices.dismissPostLinkNotice("acct", "slot-1")
        assertTrue(notices.postLinkNoticeDismissed("acct", "slot-1"))
        assertFalse(notices.postLinkNoticeDismissed("acct", "slot-2"))
        assertFalse(notices.postLinkNoticeDismissed("other", "slot-1"))
    }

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

    private data class ReadyInputs(
        val eligible: Boolean = true,
        val activeMember: Boolean = true,
        val invitePending: Boolean = false,
        val ending: Boolean = false,
        val searchOpen: Boolean = false,
        val recoveryShown: Boolean = false,
        val coolingDown: Boolean = false,
    ) {
        fun shows(): Boolean =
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

    private fun snapshot(
        newDevice: NewDeviceLinkStateFfi?,
        vararg progress: LinkChatProgressFfi,
    ) = testDeviceLinkSnapshot(newDevice = newDevice, chatProgress = progress.toList())

    private fun notices(now: () -> Long): LinkedDeviceNotices {
        context.clearPrefs("linked-device-notices-test")
        return LinkedDeviceNotices(context.privatePrefs("linked-device-notices-test"), now)
    }
}
