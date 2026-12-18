package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.GROUP_B
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class EntityPickerSheetScreenshotTest : ShotsComposeV2Test() {
    @Test fun adjacentChoicesAmoled() = captureChoices("amoled", dark = true, amoled = true)

    @Test fun adjacentChoicesDark() = captureChoices("dark", dark = true)

    @Test fun adjacentChoicesLight() = captureChoices("light")

    @Test
    @Config(sdk = [36], qualifiers = "ar-ldrtl-w360dp-h780dp-mdpi")
    fun filteredChoicesAmoledLargeRtl() {
        captureChoices("filtered_amoled_large_rtl", dark = true, amoled = true, filtered = true)
    }

    /** Chat choices in dark theme, one of them selected. */
    @Test fun chatChoicesDark() = captureChatChoices("dark", dark = true)

    @Test
    @Config(sdk = [36], qualifiers = "ar-ldrtl-w360dp-h780dp-mdpi")
    fun chatChoicesLightLargeRtl() = captureChatChoices("light_large_rtl", rtl = true)

    /** Chat choices are the chat list row, show their checkbox state and toggle by chat ID. */
    @Test fun chatChoicesUseTheChatListRowAndToggleByChatId() {
        val toggled = mutableListOf<String>()
        setChatChoices(onSelect = { toggled += it })
        composeRule.onNodeWithTag("entity.choice.$GROUP_A").assertIsOff().performClick()
        composeRule.onNodeWithTag("entity.choice.$GROUP_B").assertIsOn()
        composeRule.onNodeWithText("Alice").assertExists()
        assertEquals(listOf(GROUP_A), toggled)
    }

    /** Choices keep their chat while search is open, yet the row shows the chat list's current unread count. */
    @Test fun chatChoicesFollowTheLiveChatList() {
        val appState = setChatChoices()
        composeRule.onAllNodesWithContentDescription("7 unread messages", useUnmergedTree = true).assertCountEquals(0)
        composeRule.runOnIdle {
            val controller = requireNotNull(appState.chatsController)
            controller.applyChatListRow(chatRow(GROUP_A).copy(unreadCount = 7uL, hasUnread = true))
            controller.recompute(scheduleBackgroundEnrichment = false)
        }
        composeRule
            .onAllNodesWithContentDescription("7 unread messages", useUnmergedTree = true)
            .onFirst()
            .assertExists()
    }

    /** A local rename invalidates matching even when the sheet retains its original choices. */
    @Test fun privateAliasRefreshesAHeldQueryWithoutReplacingTheSelectedChat() {
        val state = setChatChoices()
        val bob = composeRule.onNodeWithTag("entity.choice.$GROUP_B")
        val alice = composeRule.onNodeWithTag("entity.choice.$GROUP_A")
        composeRule.onNodeWithTag("entity.search").performTextInput("orchard")
        bob.assertDoesNotExist()
        try {
            composeRule.runOnIdle { state.setContactNickname(PEER_B, "Orchard") }
            bob.assertIsOn()
            alice.assertDoesNotExist()
        } finally {
            composeRule.runOnIdle { state.setContactNickname(PEER_B, "") }
        }
        bob.assertDoesNotExist()
    }

    /** An unavailable choice is dimmed and announced as disabled; its neighbours stay enabled. */
    @Test fun unavailableChatChoiceIsDisabled() {
        setChatChoices(unavailable = setOf(GROUP_A))
        composeRule.onNodeWithTag("entity.choice.$GROUP_A").assertIsNotEnabled()
        composeRule.onNodeWithTag("entity.choice.$GROUP_B").assertIsEnabled()
    }

    /** A read-only list such as a folder preview offers TalkBack no action on its rows. */
    @Test fun readOnlyChatRowsOfferNoAction() {
        setChatChoices(onSelect = null)
        composeRule.onNodeWithTag("entity.choice.$GROUP_A").assertIsNotEnabled()
        composeRule.onNodeWithTag("entity.choice.$GROUP_B").assertIsNotEnabled()
    }

    private fun captureChatChoices(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
    ) {
        setChatChoices(dark = dark, rtl = rtl)
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/entity_picker_chat_choices_$name.png")
    }

    private fun setChatChoices(
        dark: Boolean = false,
        rtl: Boolean = false,
        onSelect: ((String) -> Unit)? = {},
        unavailable: Set<String> = emptySet(),
    ): WhiteNoiseAppState {
        val appState =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                GROUP_B to PEER_B,
                profiles = mutableMapOf(PEER_A to profile("Alice"), PEER_B to profile("Bob")),
            )
        val titles = mapOf(GROUP_A to "Alice", GROUP_B to "Bob")
        composeRule.setContent {
            // Like a picker's choices, the items are captured once the list loads and miss later chat list updates.
            val loaded = appState.chatListItems
            val items =
                remember(loaded.isEmpty()) {
                    loaded.map {
                        WhiteNoisePickerItem(it.id, titles.getValue(it.id), enabled = it.id !in unavailable, chat = it)
                    }
                }
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(darkTheme = dark, fontScale = if (rtl) 2f else 1f, rtl = direction == LayoutDirection.Rtl) {
                WhiteNoiseEntityPickerSheet(
                    title = "Included chats",
                    items = items,
                    selectedIds = setOf(GROUP_B),
                    multiple = true,
                    onSelect = onSelect,
                    onDone = {},
                    onDismiss = {},
                    appState = appState,
                )
            }
        }
        return appState
    }

    private fun captureChoices(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        filtered: Boolean = false,
    ) {
        val direction = if (filtered) LayoutDirection.Rtl else LayoutDirection.Ltr
        composeRule.setContent {
            ShotsTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (filtered) 2f else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                WhiteNoiseEntityPickerSheet(
                    title = "Included chats",
                    items =
                        listOf(
                            WhiteNoisePickerItem("garden", "Garden planning"),
                            WhiteNoisePickerItem("book", "Book club"),
                            WhiteNoisePickerItem("film", "Film club"),
                            WhiteNoisePickerItem("archived", "Hiking club", enabled = false),
                        ),
                    selectedIds = setOf("book"),
                    multiple = true,
                    onSelect = {},
                    onDone = {},
                    onDismiss = {},
                )
            }
        }
        if (filtered) composeRule.onNodeWithTag("entity.search").performClick().performTextInput("club")
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/entity_picker_choices_$name.png")
    }
}
