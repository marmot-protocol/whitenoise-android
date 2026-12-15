package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS_SETTING
import dev.ipf.whitenoise.android.state.BubbleColorPair
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config

/** Pins actual reply placement without enlarging or inheriting the separate file-footer test suite. */
@Config(qualifiers = "en-rUS-w360dp-h1100dp-mdpi")
class MessageBubbleCustomReplyScreenshotTest : MessageBubbleV2ClockedScreenshotTest() {
    /** Real text, captioned-file and standalone-file replies keep their respective Light surfaces. */
    @Test fun customReplySurfacesLight() = captureCustomReplySurfaces("light", AppThemeMode.Light)

    /** The same production branches preserve readable custom roles in Dark. */
    @Test fun customReplySurfacesDark() = captureCustomReplySurfaces("dark", AppThemeMode.Dark)

    /** AMOLED keeps black interiors and its existing standalone and in-bubble outlines. */
    @Test fun customReplySurfacesAmoled() = captureCustomReplySurfaces("amoled", AppThemeMode.Amoled)

    /** Light replies use the global received fill when the conversation has no override. */
    @Test fun globalReceivedReplySurfacesLight() {
        captureCustomReplySurfaces("global_received_light", AppThemeMode.Light, useChatReceivedColor = false)
    }

    /** Dark replies resolve the global near-black received fill through the production dispatcher. */
    @Test fun globalReceivedReplySurfacesDark() {
        captureCustomReplySurfaces("global_received_dark", AppThemeMode.Dark, useChatReceivedColor = false)
    }

    /** AMOLED resolves the global received outline while retaining its black reply interiors. */
    @Test fun globalReceivedReplySurfacesAmoled() {
        captureCustomReplySurfaces("global_received_amoled", AppThemeMode.Amoled, useChatReceivedColor = false)
    }

    private fun captureCustomReplySurfaces(
        name: String,
        mode: AppThemeMode,
        useChatReceivedColor: Boolean = true,
    ) {
        appState.updateThemeMode(mode)
        val theme = BubbleTheme.resolve(mode, mode != AppThemeMode.Light)
        saveBubbleColors(theme, useChatReceivedColor)
        val rows = customReplyRows()
        rows
            .filter { it.record.direction == "sent" && requireNotNull(it.projected).media.isNotEmpty() }
            .forEach { composeRule.runOnUiThread { appState.cacheCanonicalOwnFiles(it) } }
        setThemedBubbleRows(rows, mode, spacing = 0.dp)
        composeRule.onAllNodesWithText("Parent message", substring = true).assertCountEquals(rows.size)
        composeRule.onNodeWithText("Custom sent text").assertExists()
        composeRule.onNodeWithText("Custom received text").assertExists()
        composeRule.onNodeWithText("Custom sent caption").assertExists()
        composeRule.onNodeWithText("Custom received caption").assertExists()
        // Two sent and two received PDF cards; the received ones stay hidden until their cache refresh answers.
        composeRule.awaitFileCardsVisible(expectedCards = 4)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/message_bubble_custom_reply_surfaces_$name.png")
    }

    /** Saves white sent and near-black received account colours, and a grey received colour for this chat. */
    private fun saveBubbleColors(
        theme: BubbleTheme,
        useChatReceivedColor: Boolean,
    ) {
        val owner = requireNotNull(appState.settingOwner())
        val account = BubbleColors.THEME.with(theme, BubbleColorPair(0xFFFFFFFFL, 0xFF040404L))
        runBlocking {
            appState.saveSetting(BUBBLE_COLORS_SETTING, SettingScope.Account(owner), account).getOrThrow()
            if (useChatReceivedColor) {
                val chat = account.with(theme, BubbleColorPair(0xFFFFFFFFL, 0xFF999999L))
                val scope = SettingScope.Chat(owner, controller.group.groupIdHex)
                appState.saveSetting(BUBBLE_COLORS_SETTING, scope, chat).getOrThrow()
            }
        }
    }

    private fun customReplyRows(): List<TimelineMessage> =
        listOf(false, true).flatMap { mine ->
            val direction = if (mine) "sent" else "received"
            val index = if (mine) 210 else 200
            listOf(
                textTimelineMessage(index = index, body = "Custom $direction text", mine = mine, hasReply = true),
                fileTimelineMessage(
                    index = index + 1,
                    fileName = "$direction-caption.pdf",
                    mine = mine,
                    caption = "Custom $direction caption",
                    hasReply = true,
                ),
                fileTimelineMessage(
                    index = index + 2,
                    fileName = "$direction-standalone.pdf",
                    mine = mine,
                    hasReply = true,
                ),
            )
        }
}
