package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.WIDE_GROUP_MESSAGES_CHAT_ROW_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual baselines for Wide group messages across transcript, Settings -> Chats, and per-group Chat settings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class WideGroupMessagesScreenshotTest : ConversationRowSpacingFixtures() {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    @After
    fun releaseController() {
        pollState.updateWideGroupMessagesGlobalDefault(false)
        pollState.updateWideGroupMessagesOverrideInGroup(pollController.group.groupIdHex, null)
        pollController.onCleared()
    }

    @Test
    fun transcriptWideAmoled() {
        captureTranscript("wide_group_messages_transcript_amoled", wide = true, dark = true, amoled = true)
    }

    @Test
    fun transcriptStandardAmoled() {
        captureTranscript("wide_group_messages_transcript_standard_amoled", wide = false, dark = true, amoled = true)
    }

    @Test
    fun transcriptWideLight() {
        captureTranscript("wide_group_messages_transcript_light", wide = true, dark = false)
    }

    @Test
    fun transcriptWideDark() {
        captureTranscript("wide_group_messages_transcript_dark", wide = true, dark = true)
    }

    @Test
    fun transcriptWideRtlLarge() {
        captureTranscript(
            "wide_group_messages_transcript_rtl_large",
            wide = true,
            dark = true,
            amoled = true,
            rtl = true,
        )
    }

    @Test
    fun chatsSettingsAmoled() {
        captureChatsSettings("wide_group_messages_chats_settings_amoled", dark = true, amoled = true, enabled = false)
    }

    @Test
    fun chatsSettingsLightOn() {
        captureChatsSettings("wide_group_messages_chats_settings_light", dark = false, amoled = false, enabled = true)
    }

    @Test
    fun perGroupPickerDialogAmoled() {
        capturePerGroupPicker("wide_group_messages_picker_dialog_amoled", dark = true, amoled = true)
    }

    @Test
    fun perGroupPickerDialogLight() {
        capturePerGroupPicker("wide_group_messages_picker_dialog_light", dark = false, amoled = false)
    }

    private fun captureTranscript(
        name: String,
        wide: Boolean,
        dark: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        pollState.updateWideGroupMessagesGlobalDefault(wide)
        val rows =
            if (rtl) {
                listOf(
                    message(
                        1,
                        3600uL,
                        text =
                            "Wide group messages aligns incoming bubbles to the start edge " +
                                "while keeping sender names.",
                    ),
                    message(2, 3650uL, text = "Follow-up message in the same sender run."),
                    message(3, 3700uL, mine = true, text = "Looks much easier to read."),
                )
            } else {
                listOf(
                    message(
                        1,
                        3600uL,
                        text =
                            "When wide group messages is enabled, bubbles start at the left edge just like " +
                                "two-person chats while keeping the sender name right inside the message.",
                    ),
                    message(2, 3650uL, text = "Consecutive messages from the same sender stay grouped cleanly."),
                    message(
                        3,
                        3700uL,
                        mine = true,
                        text = "Nice, and I can still override any group back to standard.",
                    ),
                    message(
                        4,
                        3760uL,
                        text = "Longer technical discussions wrap into noticeably fewer lines on a phone screen.",
                    ),
                )
            }
        composeRule.setContent {
            Transcript(
                rows = rows,
                dark = dark,
                amoled = amoled,
                rtl = rtl,
                fontScale = if (rtl) 1.6f else 1f,
                height = if (rtl) 520.dp else 480.dp,
            )
        }
        composeRule.onNodeWithTag("compact-transcript").captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun captureChatsSettings(
        name: String,
        dark: Boolean,
        amoled: Boolean,
        enabled: Boolean,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState = UiOtherFixtures.appState(context, "account-a", draftStore = DraftStore.forContext(context))
        appState.updateWideGroupMessagesGlobalDefault(enabled)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun capturePerGroupPicker(
        name: String,
        dark: Boolean,
        amoled: Boolean,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { "self-a" },
                accounts = listOf(UiOtherFixtures.account("account-a", "self-a")),
                activeAccountRef = "account-a",
                profileReader = { null },
            )
        appState.updateWideGroupMessagesGlobalDefault(true)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = UiOtherFixtures.groupRecord("group-wide", "nostr-group-wide").copy(name = "Design team"),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi("self-a", account = "account-a", local = true),
                            AppGroupMemberRecordFfi("member-b", account = null, local = false),
                            AppGroupMemberRecordFfi("member-c", account = null, local = false),
                        ),
                    ),
            )
        try {
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    GroupDetailsScreen(
                        appState = appState,
                        controller = controller,
                        onBack = {},
                        onLeft = {},
                    )
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
        } finally {
            controller.onCleared()
        }
    }
}
