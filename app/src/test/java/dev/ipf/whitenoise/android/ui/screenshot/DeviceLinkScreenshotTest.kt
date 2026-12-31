package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.DeviceGroupMoveSiblingFfi
import dev.ipf.marmotkit.DeviceGroupMoveStateFfi
import dev.ipf.marmotkit.DeviceGroupMoveViewFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatHistoryTransfer
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.ui.chats.ChatsArriving
import dev.ipf.whitenoise.android.ui.chats.ChatsArrivingBanner
import dev.ipf.whitenoise.android.ui.chats.EmptyChats
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_FAILED_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_PRIMARY_TAG
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkCode
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkComparisonBanner
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkOfferDialog
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkOtherProfileDialog
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkReminderBanner
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkRequestContent
import dev.ipf.whitenoise.android.ui.devices.LinkThisDeviceContent
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesContent
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesLinking
import dev.ipf.whitenoise.android.ui.devices.UnlinkedAccountPrompt
import dev.ipf.whitenoise.android.ui.devices.UnlinkedProfileRemovalDialog
import dev.ipf.whitenoise.android.ui.devices.fixtureCode
import dev.ipf.whitenoise.android.ui.devices.fixtureDevice
import dev.ipf.whitenoise.android.ui.devices.longestNameCode
import dev.ipf.whitenoise.android.ui.devices.lostLinkStep
import dev.ipf.whitenoise.android.ui.devices.newDeviceLinkStep
import dev.ipf.whitenoise.android.ui.devices.unreadLinkStep
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The new device's explanation for a link that disappeared while it was under way. */
private const val LOST_DETAIL = "The link was interrupted. Close the old request on your other device, then try again."
private const val READ_FAILED_DETAIL = "Couldn’t check whether this device is being linked. Nothing was cancelled."

/** Linking on both devices: waiting, the emoji comparison, the approval choices and how a link turns out. */
@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val compose = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** The new device waiting for a device already signed in. */
    @Test fun newDeviceWaitingDark() {
        newDevice("device_link_new_waiting_dark", NewDeviceLinkStateFfi.WaitingForAnswer, ShotsLook.Dark)
    }

    /** The new device showing the code with They match and Cancel. */
    @Test fun newDeviceComparingLight() {
        newDevice("device_link_new_comparing_light", NewDeviceLinkStateFfi.Comparing(fixtureCode()))
    }

    /** The code wraps without clipping in RTL at double font scale. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1400dp-mdpi")
    fun newDeviceComparingRtlLargeFont() {
        val comparing = NewDeviceLinkStateFfi.Comparing(fixtureCode())
        newDevice("device_link_new_comparing_rtl_large_font", comparing, ShotsLook.LargeRtl)
    }

    /** The new device after MDK reports it linked. */
    @Test fun newDeviceLinkedLight() = newDevice("device_link_new_linked_light", NewDeviceLinkStateFfi.Linked)

    /** A link that ended because the codes differed, on true-black surfaces. */
    @Test fun newDeviceEndedAmoled() {
        val ended = NewDeviceLinkStateFfi.Ended(DeviceLinkEndReasonFfi.CODES_DIFFER)
        newDevice("device_link_new_ended_amoled", ended, ShotsLook.Amoled)
    }

    /** A generic native refusal points to the other device for details and offers a retry. */
    @Test fun newDeviceCannotLinkLight() {
        val ended = NewDeviceLinkStateFfi.Ended(DeviceLinkEndReasonFfi.CANNOT_LINK)
        newDevice("device_link_new_cannot_link_light", ended)
        compose.onNodeWithText("Couldn’t link the devices. Check the other device for details.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    /** A link that disappeared while under way says it was interrupted and how to recover, and offers a retry. */
    @Test fun newDeviceLostLight() {
        compose.setScaledContent(ShotsLook.Light) { LinkThisDeviceContent(lostLinkStep(), null, {}, {}) }
        compose.onNodeWithText(LOST_DETAIL).assertIsDisplayed()
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_new_lost_light.png")
    }

    /** The lost-link step with a failed retry unlock's reason wraps in RTL at double font scale. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1400dp-mdpi")
    fun newDeviceLostUnlockCancelledDarkLargeRtl() {
        compose.setScaledContent(ShotsLook.DarkLargeRtl) {
            LinkThisDeviceContent(lostLinkStep(), null, {}, {}, failureMessage = R.string.device_unlock_cancelled)
        }
        compose.onNodeWithTag(DEVICE_LINK_FAILED_TAG).assertIsDisplayed()
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_new_lost_unlock_cancelled_dark_large_rtl.png")
    }

    /** A page that could not read its link says so and offers Retry, not a new attempt or the lost-link advice. */
    @Test fun newDeviceUnreadLight() {
        compose.setScaledContent(ShotsLook.Light) { LinkThisDeviceContent(unreadLinkStep(), null, {}, {}) }
        compose.onNodeWithText(READ_FAILED_DETAIL).assertIsDisplayed()
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_new_unread_light.png")
    }

    /** The failed-read step and its Retry wrap in RTL at double font scale on dark surfaces. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1400dp-mdpi")
    fun newDeviceUnreadDarkLargeRtl() {
        compose.setScaledContent(ShotsLook.DarkLargeRtl) { LinkThisDeviceContent(unreadLinkStep(), null, {}, {}) }
        compose.onNodeWithTag(DEVICE_LINK_PRIMARY_TAG).assertIsDisplayed()
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_new_unread_dark_large_rtl.png")
    }

    /** The approving device comparing, with Link device one tap away and the choices behind Options. */
    @Test fun requestComparingLight() {
        request("device_link_request_comparing_light", DeviceLinkPromptStateFfi.Comparing(fixtureCode()))
    }

    /** The offer to link this device after a sign-in that found the account elsewhere. */
    @Test fun offerLight() {
        compose.setScaledContent { DeviceLinkOfferDialog(onLink = {}, onNotNow = {}) }
        compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/device_link_offer_light.png")
    }

    /** The prompt that covers the app once another device unlinked this one. */
    @Test fun unlinkedPromptLight() {
        compose.setScaledContent { UnlinkedAccountPrompt(onRemove = {}) }
        compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/device_link_unlinked_prompt_light.png")
    }

    /** The prompt once a removal has failed, when it can also be closed. */
    @Test fun unlinkedPromptAfterFailedRemovalLight() {
        compose.setScaledContent { UnlinkedAccountPrompt(onRemove = {}, onClose = {}) }
        compose
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/device_link_unlinked_prompt_failed_removal_light.png")
    }

    /** A newly linked device's empty chat list while its chats are still arriving. */
    @Test fun chatsArrivingLight() {
        compose.setScaledContent { EmptyChats(onCreate = {}, progress = LinkChatProgressFfi("this", true, 12u, 5u)) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_chats_arriving_light.png")
    }

    /** New chat stays reachable while a linked device waits for chats in a short window at double text size. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h240dp-mdpi")
    fun chatsArrivingShortWindow() {
        var created = false
        compose.setScaledContent(ShotsLook.DarkLargeRtl) {
            EmptyChats(onCreate = { created = true }, progress = LinkChatProgressFfi("this", true, 12u, 5u))
        }
        val button = compose.onNodeWithText("New chat").performScrollTo().assertIsDisplayed()
        button.performClick()
        compose.runOnIdle { assertTrue(created) }
    }

    /** A linked device's chat list while chats are still joining shows MDK's count above the rows. */
    @Test fun chatsJoiningBannerLight() {
        compose.setScaledContent {
            ChatsArrivingBanner(ChatsArriving.Joining(LinkChatProgressFfi("this", true, 12u, 5u)))
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_chats_joining_banner_light.png")
    }

    /** Just after linking, before MDK has a count, the list says chats are on their way. */
    @Test fun chatsAwaitingBannerLight() {
        compose.setScaledContent { ChatsArrivingBanner(ChatsArriving.Linked) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_chats_awaiting_banner_light.png")
    }

    /** An empty list just after linking says chats are coming instead of claiming there are none. */
    @Test fun chatsAwaitingEmptyLight() {
        compose.setScaledContent { EmptyChats(onCreate = {}, arriving = true) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_chats_awaiting_empty_light.png")
    }

    /** History still arriving stays readable in dark mode with large RTL text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h900dp-mdpi")
    fun historyArrivingBannerDarkRtl() {
        compose.setScaledContent(ShotsLook.DarkLargeRtl) {
            ChatsArrivingBanner(ChatsArriving.History(ChatHistoryTransfer.Receiving))
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_history_arriving_banner_dark_rtl.png")
    }

    /** MDK's longest emoji names stay whole and readable four over three at double text size. */
    @Test fun codeWithLongestNamesLargeFont() {
        compose.setScaledContent(ShotsLook.LargeRtl) {
            Box(Modifier.padding(horizontal = 32.dp)) { DeviceLinkCode(longestNameCode()) }
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_code_longest_names_large_font.png")
    }

    /** Replacing the unlinked profile requires explicit local deletion and sign-in consent. */
    @Test fun removeAndSignInLight() {
        compose.setScaledContent { UnlinkedProfileRemovalDialog(onRemove = {}, onCancel = {}, signingIn = true) }
        compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/device_link_remove_and_sign_in_light.png")
    }

    /** The existing device sees the receiving slot's outstanding adds alongside its device name. */
    @Test fun addingChatsOnRosterDark() {
        val progress = LinkChatProgressFfi("sibling", false, 12u, 5u)
        val device = fixtureDevice("sibling", label = "Laptop").copy(chatProgress = progress)
        val roster = LinkedDeviceRoster(fixtureDevice("this", isThisDevice = true), listOf(device), emptyList())
        compose.setScaledContent(ShotsLook.Dark) { LinkedDevicesContent(LinkedDeviceRosterState(roster = roster), {}) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_adding_chats_dark.png")
    }

    /** The chat list's reminder after Not now. */
    @Test fun reminderLight() {
        compose.setScaledContent { DeviceLinkReminderBanner(onLink = {}, onDismiss = {}) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_reminder_light.png")
    }

    /** A user returning through Devices sees the action to take instead of a generic progress label. */
    @Test fun comparisonRowLight() {
        val roster = LinkedDeviceRoster(fixtureDevice("this", isThisDevice = true), emptyList(), emptyList())
        val linking = LinkedDevicesLinking(newDevice = NewDeviceLinkStateFfi.Comparing(fixtureCode()))
        compose.setScaledContent { LinkedDevicesContent(LinkedDeviceRosterState(roster = roster), {}, linking) }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_comparison_row_light.png")
    }

    /** The returning user can resume the comparison without revealing any emoji in the chat list. */
    @Test fun comparisonReadyLight() {
        compose.setScaledContent { DeviceLinkComparisonBanner {} }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_comparison_ready_light.png")
    }

    /** The action stays visible with double-sized text and a mirrored layout. */
    @Test fun comparisonReadyDarkLargeRtl() {
        compose.setScaledContent(ShotsLook.DarkLargeRtl) { DeviceLinkComparisonBanner {} }
        compose.onRoot().captureRoboImage("src/test/snapshots/device_link_comparison_ready_dark_large_rtl.png")
    }

    /** The approving device while the new device joins, with the action showing progress. */
    @Test fun requestLinkingLight() = request("device_link_request_linking_light", DeviceLinkPromptStateFfi.Linking)

    /** A request that cannot be linked because the account is at its device limit. */
    @Test fun requestTooManyDark() {
        request("device_link_request_too_many_dark", DeviceLinkPromptStateFfi.TooManyDevices, ShotsLook.Dark)
    }

    @Test fun requestAddedElsewhereLight() {
        val added = DeviceLinkPromptStateFfi.AddedElsewhere("Tablet", "Pixel")
        request("device_link_request_added_elsewhere_light", added)
    }

    /** A request waiting on a profile that is not active. */
    @Test fun otherProfileLight() {
        compose.setScaledContent { DeviceLinkOtherProfileDialog("Work profile", onReview = {}, onNotNow = {}) }
        compose.onNode(isDialog()).captureRoboImage("src/test/snapshots/device_link_other_profile_light.png")
    }

    /** The roster of an account with no sibling, offering Link this device and the steps for adding one. */
    @Test fun rosterUnlinkedLight() {
        compose.setScaledContent { LinkedDevicesContent(onlyThisDevice(), {}) }
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_devices_unlinked_light.png")
    }

    /** The approving device's comparison for an account that signs through an external signer app. */
    @Test fun requestComparingExternalSignerDark() {
        val comparing = DeviceLinkPromptStateFfi.Comparing(fixtureCode())
        request("device_link_request_comparing_external_signer_dark", comparing, ShotsLook.Dark, externalSigner = true)
    }

    /** The new device's comparison for an account that signs through an external signer app. */
    @Test fun newDeviceComparingExternalSignerLight() {
        val comparing = NewDeviceLinkStateFfi.Comparing(fixtureCode())
        newDevice("device_link_new_comparing_external_signer_light", comparing, externalSigner = true)
    }

    /** A finished move with a reminder about a device left behind and a note about rejections it overrode. */
    @Test fun rosterMoveMadeLight() {
        val sibling = DeviceGroupMoveSiblingFfi("left", "Laptop", questionSuppressed = true)
        val made = DeviceGroupMoveViewFfi("move", DeviceGroupMoveStateFfi.MADE, listOf(sibling), listOf("slot"))
        compose.setScaledContent {
            LinkedDevicesContent(onlyThisDevice(), {}, LinkedDevicesLinking(moves = listOf(made)))
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_devices_move_made_light.png")
    }

    /** A failed move in dark theme, RTL and large text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1600dp-mdpi")
    fun rosterMoveFailedDarkRtlLargeFont() {
        val failed = DeviceGroupMoveViewFfi("move", DeviceGroupMoveStateFfi.FAILED, emptyList(), emptyList())
        val linking = LinkedDevicesLinking(moves = listOf(failed))
        compose.setScaledContent(ShotsLook.DarkLargeRtl) { LinkedDevicesContent(onlyThisDevice(), {}, linking) }
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_devices_move_failed_dark_rtl_large_font.png")
    }

    private fun onlyThisDevice(): LinkedDeviceRosterState {
        val self = fixtureDevice("self", label = "Pixel", isThisDevice = true)
        return LinkedDeviceRosterState(roster = LinkedDeviceRoster(self, emptyList(), emptyList()))
    }

    /** Captures the new device's link step for [state] as [name]. */
    private fun newDevice(
        name: String,
        state: NewDeviceLinkStateFfi,
        look: ShotsLook = ShotsLook.Light,
        externalSigner: Boolean = false,
    ) {
        compose.setScaledContent(look) {
            LinkThisDeviceContent(newDeviceLinkStep(state), null, {}, {}, externalSigner = externalSigner)
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Captures the approving device's link request for [state] as [name]. */
    private fun request(
        name: String,
        state: DeviceLinkPromptStateFfi,
        look: ShotsLook = ShotsLook.Light,
        running: DeviceLinkCommand? = null,
        externalSigner: Boolean = false,
    ) {
        compose.setScaledContent(look) {
            DeviceLinkRequestContent(state, running, {}, {}, {}, {}, externalSigner = externalSigner)
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
