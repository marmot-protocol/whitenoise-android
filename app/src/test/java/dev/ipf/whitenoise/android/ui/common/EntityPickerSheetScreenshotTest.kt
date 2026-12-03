package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.GROUP_B
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class EntityPickerSheetScreenshotTest {
    @get:Rule val rule = createComposeRule()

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

    /** Chat choices in Arabic right-to-left at 200% text. */
    @Test
    @Config(sdk = [36], qualifiers = "ar-ldrtl-w360dp-h780dp-mdpi")
    fun chatChoicesLightLargeRtl() = captureChatChoices("light_large_rtl", rtl = true)

    /** Chat choices are the chat list row, show their checkbox state and toggle by chat ID. */
    @Test
    fun chatChoicesUseTheChatListRowAndToggleByChatId() {
        val toggled = mutableListOf<String>()
        setChatChoices(onSelect = { toggled += it })

        rule.onNodeWithTag("entity.choice.$GROUP_A").assertIsOff().performClick()
        rule.onNodeWithTag("entity.choice.$GROUP_B").assertIsOn()
        rule.onNodeWithText("Alice").assertExists()
        assertEquals(listOf(GROUP_A), toggled)
    }

    /** Choices keep their chat while search is open, yet the row shows the chat list's current unread count. */
    @Test
    fun chatChoicesFollowTheLiveChatList() {
        val appState = setChatChoices()
        rule.onAllNodesWithContentDescription("7 unread messages", useUnmergedTree = true).assertCountEquals(0)

        rule.runOnIdle {
            val controller = requireNotNull(appState.chatsController)
            controller.applyChatListRow(chatRow(GROUP_A).copy(unreadCount = 7uL, hasUnread = true))
            controller.recompute(scheduleBackgroundEnrichment = false)
        }

        rule.onAllNodesWithContentDescription("7 unread messages", useUnmergedTree = true).onFirst().assertExists()
    }

    /** An unavailable choice is dimmed and announced as disabled; its neighbours stay enabled. */
    @Test
    fun unavailableChatChoiceIsDisabled() {
        setChatChoices(unavailable = setOf(GROUP_A))

        rule.onNodeWithTag("entity.choice.$GROUP_A").assertIsNotEnabled()
        rule.onNodeWithTag("entity.choice.$GROUP_B").assertIsEnabled()
    }

    /** A read-only list such as a folder preview offers TalkBack no action on its rows. */
    @Test
    fun readOnlyChatRowsOfferNoAction() {
        setChatChoices(onSelect = null)

        rule.onNodeWithTag("entity.choice.$GROUP_A").assertIsNotEnabled()
        rule.onNodeWithTag("entity.choice.$GROUP_B").assertIsNotEnabled()
    }

    private fun captureChatChoices(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
    ) {
        setChatChoices(dark = dark, rtl = rtl)
        rule.waitForIdle()
        rule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/entity_picker_chat_choices_$name.png")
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
        rule.setContent {
            // Like a picker's choices, the items are captured once the list loads and miss later chat list updates.
            val loaded = appState.chatListItems
            val items =
                remember(loaded.isEmpty()) {
                    loaded.map {
                        WhiteNoisePickerItem(it.id, titles.getValue(it.id), enabled = it.id !in unavailable, chat = it)
                    }
                }
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            WhiteNoiseTheme(darkTheme = dark, fontScale = if (rtl) 2f else 1f) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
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
        rule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (filtered) 2f else 1f) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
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
        }
        if (filtered) rule.onNodeWithTag("entity.search").performClick().performTextInput("club")
        rule.waitForIdle()
        rule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/entity_picker_choices_$name.png")
    }
}
