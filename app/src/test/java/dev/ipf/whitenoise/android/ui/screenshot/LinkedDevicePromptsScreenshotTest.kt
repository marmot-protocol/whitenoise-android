package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesReasonFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.whitenoise.android.state.LinkedDeviceChatCounts
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.ui.conversation.ACCOUNT_DEVICES_READY_DISMISS_TAG
import dev.ipf.whitenoise.android.ui.conversation.ACCOUNT_DEVICES_READY_TURN_ON_TAG
import dev.ipf.whitenoise.android.ui.conversation.AccountDevicesReadyBanner
import dev.ipf.whitenoise.android.ui.devices.AddingToChatsBanner
import dev.ipf.whitenoise.android.ui.devices.LINKED_CHATS_ADDING_DEVICES_TAG
import dev.ipf.whitenoise.android.ui.devices.LINKED_CHATS_MISSING_DISMISS_TAG
import dev.ipf.whitenoise.android.ui.devices.LINKED_CHATS_MISSING_WHY_TAG
import dev.ipf.whitenoise.android.ui.devices.LINKED_DEVICES_CHAT_SYNC_INFO_TAG
import dev.ipf.whitenoise.android.ui.devices.LINKED_DEVICES_LIST_TAG
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesChatSyncInfo
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesClosedChatsPage
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesContent
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesHealth
import dev.ipf.whitenoise.android.ui.devices.MissingOlderChatsBanner
import dev.ipf.whitenoise.android.ui.devices.fixtureDevice
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The prompts that explain which chats reach linked devices: the chat list's progress and missing-chats notices, a
 * chat's banner for its admin, the explanation sheet, and the row in Devices that opens it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class LinkedDevicePromptsScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** The approving device adding a new device to its chats, asking to keep the app open; Devices opens the list. */
    @Test
    fun addingToChatsLight() {
        var opened = 0
        show(Look()) { AddingToChatsBanner(addingProgress(), closedChats = 0, onDevices = { opened++ }) }
        compose.onNodeWithText("Adding to chats: 7 of 12").assertExists()
        compose.onNodeWithText("Keep White Noise open while your chats sync.").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chats_adding_light.png")
        compose.onNodeWithTag(LINKED_CHATS_ADDING_DEVICES_TAG).performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    /** With chats that cannot take the new device, the notice counts them instead, in dark theme. */
    @Test
    fun addingToChatsWithClosedChatsDark() {
        show(Look(dark = true)) { AddingToChatsBanner(addingProgress(), closedChats = 3, onDevices = {}) }
        compose.onNodeWithText("3 chats can’t add your other devices.").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chats_adding_closed_dark.png")
    }

    /** The progress notice wraps in AMOLED, right-to-left and large text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h900dp-mdpi")
    fun addingToChatsAmoledRtlLargeFont() {
        show(Look(dark = true, amoled = true, rtl = true)) {
            AddingToChatsBanner(addingProgress(), closedChats = 1, onDevices = {})
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chats_adding_amoled_rtl_large_font.png")
    }

    /** A newly linked device says why older chats may be missing; Why? and Dismiss each do their one thing. */
    @Test
    fun missingOlderChatsLight() {
        var why = 0
        var dismissed = 0
        show(Look()) { MissingOlderChatsBanner(onWhy = { why++ }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("Missing older chats?").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chats_missing_light.png")
        compose.onNodeWithTag(LINKED_CHATS_MISSING_WHY_TAG).performClick()
        compose.onNodeWithTag(LINKED_CHATS_MISSING_DISMISS_TAG).performClick()
        compose.runOnIdle {
            assertEquals(1, why)
            assertEquals(1, dismissed)
        }
    }

    /** The approving device's count stays visible in dark theme, right-to-left and large text. */
    @Test
    @Config(qualifiers = "en-rUS-ldrtl-w360dp-h900dp-mdpi")
    fun missingOlderChatsDarkRtlLargeFont() {
        show(Look(dark = true, rtl = true)) {
            MissingOlderChatsBanner(onWhy = {}, onDismiss = {}, closed = 3u)
        }
        compose.onNodeWithText("3 chats stayed on your other device.").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chats_missing_dark_rtl_large_font.png")
    }

    /** A group admin's banner once every member updated; Allow and Dismiss each do their one thing. */
    @Test
    fun readyBannerGroupLight() {
        var allowed = 0
        var dismissed = 0
        show(Look()) {
            AccountDevicesReadyBanner(
                direct = false,
                busy = false,
                onTurnOn = { allowed++ },
                onDismiss = { dismissed++ },
            )
        }
        compose.onNodeWithText("Ready for linked devices").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/account_devices_ready_group_light.png")
        compose.onNodeWithTag(ACCOUNT_DEVICES_READY_TURN_ON_TAG).performClick()
        compose.onNodeWithTag(ACCOUNT_DEVICES_READY_DISMISS_TAG).performClick()
        compose.runOnIdle {
            assertEquals(1, allowed)
            assertEquals(1, dismissed)
        }
    }

    /** A direct chat's wording, in dark theme, with both actions held while the change is being sent. */
    @Test
    fun readyBannerDirectBusyDark() {
        var taps = 0
        show(Look(dark = true)) {
            AccountDevicesReadyBanner(direct = true, busy = true, onTurnOn = { taps++ }, onDismiss = { taps++ })
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/account_devices_ready_direct_busy_dark.png")
        compose.onNodeWithTag(ACCOUNT_DEVICES_READY_TURN_ON_TAG).performClick()
        compose.runOnIdle { assertEquals(0, taps) }
    }

    /** The banner wraps in AMOLED, right-to-left and large text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h900dp-mdpi")
    fun readyBannerAmoledRtlLargeFont() {
        show(Look(dark = true, amoled = true, rtl = true)) {
            AccountDevicesReadyBanner(direct = false, busy = false, onTurnOn = {}, onDismiss = {})
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/account_devices_ready_amoled_rtl_large_font.png")
    }

    /** Devices names and groups affected chats by the different actions people can take. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h1400dp-mdpi")
    fun chatSyncInfoWithClosedChatsLight() {
        val updateCopy = "Linked devices can't join yet because someone in this chat uses an app that needs an update."
        showClosedChats(Look())
        compose.onNodeWithText("Chats not syncing").assertExists()
        compose.onNodeWithText("Turning on automatically").assertExists()
        compose.onNodeWithText("Waiting for members").assertExists()
        compose.onNodeWithText("Device limit reached").assertExists()
        compose.onNodeWithText("Can’t sync").assertExists()
        compose.onNodeWithText("Family").assertExists()
        compose.onNodeWithText(updateCopy).assertExists()
        compose.onNodeWithText("Weekend plans").assertExists()
        compose.onNodeWithText("No relays are configured for this chat.").assertExists()
        compose.onNodeWithText("Book club").assertExists()
        compose
            .onNodeWithText("Linked devices can't join yet because an account has too many devices in this chat.")
            .assertExists()
        compose.onNodeWithText("Garden club").assertExists()
        compose
            .onNodeWithText("All members are ready. Linked devices will turn on automatically.", substring = true)
            .assertExists()
        compose.onNodeWithText("Allow linked devices").assertDoesNotExist()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chat_sync_info_closed_light.png")
    }

    /** The admin shortcut and conversation row target the eligible chat independently. */
    @Test
    fun chatSyncInfoGivesEligibleAdminsTheirOwnAction() {
        val ready = AFFECTED_CHATS.last().copy(activation = AccountDevicesActivationFfi.ELIGIBLE)
        var opened: String? = null
        var activated: String? = null
        show(Look()) {
            LinkedDevicesClosedChatsPage(
                chats = listOf(ready),
                title = CHAT_TITLES::get,
                archived = { false },
                onBack = {},
                onOpen = { id -> { opened = id } },
                onActivate = { activated = it },
            )
        }
        compose.onNodeWithText("Garden club").performClick()
        compose.onNodeWithText("Allow linked devices").performClick()
        compose.runOnIdle {
            assertEquals("garden", opened)
            assertEquals("garden", activated)
        }
    }

    /** Without closed chats the explanation asks why chats are missing, in dark theme. */
    @Test
    fun chatSyncInfoDark() {
        showSheet(Look(dark = true), closedChats = 0)
        compose.onNodeWithText("Why aren’t all chats here?").assertExists()
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chat_sync_info_dark.png")
    }

    /** The explanation wraps in AMOLED, right-to-left and large text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1400dp-mdpi")
    fun chatSyncInfoAmoledRtlLargeFont() {
        showClosedChats(Look(dark = true, amoled = true, rtl = true))
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_chat_sync_info_amoled_rtl_large_font.png")
    }

    /** Devices offers the explanation of which chats sync below the closed-chat count; the row opens it. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h1400dp-mdpi")
    fun chatSyncInfoRowOnDevicesLight() {
        var opened = 0
        show(Look()) { devices(onShowInfo = { opened++ }) }
        compose
            .onNodeWithTag(LINKED_DEVICES_LIST_TAG)
            .performScrollToNode(hasTestTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG))
        compose.onRoot().captureRoboImage("src/test/snapshots/linked_devices_chat_sync_info_row_light.png")
        compose.onNodeWithTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG).performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    /** The theme, contrast and direction a capture renders in; RTL also doubles the font scale. */
    private data class Look(
        val dark: Boolean = false,
        val amoled: Boolean = false,
        val rtl: Boolean = false,
    )

    /** MDK's progress for a sibling being added to 7 of this device's 12 chats. */
    private fun addingProgress() = LinkChatProgressFfi("sibling", false, 12u, 5u)

    /** Renders the sectioned page with an archived chat and no eligible admin. */
    private fun showClosedChats(look: Look) {
        show(look) {
            LinkedDevicesClosedChatsPage(
                chats = AFFECTED_CHATS,
                title = CHAT_TITLES::get,
                archived = { it == "garden" },
                onBack = {},
                onOpen = { null },
                onActivate = {},
            )
        }
    }

    /** Devices for an account with one other device and MDK's closed-chat count, with its explanation row. */
    @Composable
    private fun devices(onShowInfo: () -> Unit) {
        val roster =
            LinkedDeviceRoster(
                fixtureDevice("this", isThisDevice = true),
                listOf(fixtureDevice("sibling", label = "Laptop")),
                emptyList(),
            )
        LinkedDevicesContent(
            LinkedDeviceRosterState(roster = roster),
            onBack = {},
            health = LinkedDevicesHealth(counts = LinkedDeviceChatCounts(closedToLinkedDevices = 5)),
            onShowChatSyncInfo = onShowInfo,
        )
    }

    /** The explanation sheet's content on a sheet-coloured surface, without the modal window around it. */
    private fun showSheet(
        look: Look,
        closedChats: Int,
    ) {
        show(look) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    LinkedDevicesChatSyncInfo(
                        closedChats = closedChats,
                        onDismiss = {},
                    )
                }
            }
        }
    }

    /** Renders [content] in the app theme with [look]'s colours, direction and font scale. */
    private fun show(
        look: Look,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (look.rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (look.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = look.dark, amoled = look.amoled, content = content)
            }
        }
    }

    private companion object {
        val CHAT_TITLES =
            mapOf(
                "family" to "Family",
                "weekend" to "Weekend plans",
                "books" to "Book club",
                "garden" to "Garden club",
            )
        val AFFECTED_CHATS =
            listOf(
                ChatClosedToLinkedDevicesFfi(
                    "family",
                    ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF,
                    AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                ),
                ChatClosedToLinkedDevicesFfi(
                    "weekend",
                    ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS,
                    AccountDevicesActivationFfi.ALREADY_ENABLED,
                ),
                ChatClosedToLinkedDevicesFfi(
                    "books",
                    ChatClosedToLinkedDevicesReasonFfi.DEVICE_LIMIT_REACHED,
                    AccountDevicesActivationFfi.ALREADY_ENABLED,
                ),
                ChatClosedToLinkedDevicesFfi(
                    "garden",
                    ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF,
                    AccountDevicesActivationFfi.NOT_ADMIN,
                ),
            )
    }
}
