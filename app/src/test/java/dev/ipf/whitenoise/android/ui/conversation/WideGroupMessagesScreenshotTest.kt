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
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.WIDE_GROUP_MESSAGES_CHAT_ROW_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.settings.ACCOUNT_WIDE_GROUP_MESSAGES_ROW_TAG
import dev.ipf.whitenoise.android.ui.settings.AccountScreen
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
class WideGroupMessagesScreenshotTest : WideGroupMessagesTestFixtures() {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Restores the shared poll state so later captures start from the default layout. */
    @After
    fun releaseController() {
        pollState.saveWideDevice(null)
        pollState.saveWideChat(pollController.group.groupIdHex, null)
        pollController.onCleared()
    }

    /** Wide mode on AMOLED: incoming bubbles start at the edge with sender names inside. */
    @Test
    fun transcriptWideAmoled() {
        captureTranscript("wide_group_messages_transcript_amoled", wide = true, dark = true, amoled = true)
    }

    /** Default layout on AMOLED for comparison: the sender avatar column stays. */
    @Test
    fun transcriptStandardAmoled() {
        captureTranscript("wide_group_messages_transcript_standard_amoled", wide = false, dark = true, amoled = true)
    }

    /** Wide mode in the light theme. */
    @Test
    fun transcriptWideLight() {
        captureTranscript("wide_group_messages_transcript_light", wide = true, dark = false)
    }

    /** Wide mode in the dark theme. */
    @Test
    fun transcriptWideDark() {
        captureTranscript("wide_group_messages_transcript_dark", wide = true, dark = true)
    }

    /** Wide mode in right-to-left layout at 200% font scale. */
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

    /** Settings → Chats on AMOLED with the Wide group messages switch Off. */
    @Test
    fun chatsSettingsAmoled() {
        captureChatsSettings("wide_group_messages_chats_settings_amoled", dark = true, amoled = true, enabled = false)
    }

    /** Settings → Chats in the light theme with the switch On. */
    @Test
    fun chatsSettingsLightOn() {
        captureChatsSettings("wide_group_messages_chats_settings_light", dark = false, amoled = false, enabled = true)
    }

    /** The per-group Default/On/Off picker on AMOLED, whose Default follows the device. */
    @Test
    fun perGroupPickerDialogAmoled() {
        capturePerGroupPicker("wide_group_messages_picker_dialog_amoled", dark = true, amoled = true)
    }

    /** The per-group picker in the light theme, whose Default follows the account's own choice. */
    @Test
    fun perGroupPickerDialogLight() {
        capturePerGroupPicker(
            "wide_group_messages_picker_dialog_light",
            dark = false,
            amoled = false,
            accountDefault = false,
        )
    }

    /** The chat row inheriting the account's Off over the device's On names the account as its source. */
    @Test
    fun perGroupRowInheritsAccountLight() {
        capturePerGroupPicker(
            "wide_group_messages_chat_row_light",
            dark = false,
            amoled = false,
            accountDefault = false,
            dialog = false,
        )
    }

    /** Settings → Account on AMOLED with the Chat defaults row customized in two chats. */
    @Test
    fun accountChatDefaultsAmoled() {
        captureAccountChatDefaults("wide_group_messages_account_row_amoled", dark = true, amoled = true)
    }

    /** The account Default/On/Off picker in the light theme, whose Default follows the device. */
    @Test
    fun accountChatDefaultsDialogLight() {
        captureAccountChatDefaults(
            "wide_group_messages_account_dialog_light",
            dark = false,
            amoled = false,
            dialog = true,
        )
    }

    /** The account Default/On/Off picker on AMOLED. */
    @Test
    fun accountChatDefaultsDialogAmoled() {
        captureAccountChatDefaults(
            "wide_group_messages_account_dialog_amoled",
            dark = true,
            amoled = true,
            dialog = true,
        )
    }

    /** Captures a named sender's messages in a three-member group with wide mode set to [wide]. */
    private fun captureTranscript(
        name: String,
        wide: Boolean,
        dark: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        pollState.saveWideDevice(wide)
        nameIncomingSender()
        val controller = threeMemberController()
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
                fontScale = if (rtl) 2f else 1f,
                controller = controller,
                height = if (rtl) 640.dp else 480.dp,
            )
        }
        composeRule.onNodeWithTag("compact-transcript").captureRoboImage("src/test/snapshots/$name.png")
        controller.onCleared()
    }

    /** Captures Settings → Chats with the global default set to [enabled]. */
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
        appState.saveWideDevice(enabled)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Opens Chat settings for a three-member group and captures the Wide group messages picker, or its row. */
    private fun capturePerGroupPicker(
        name: String,
        dark: Boolean,
        amoled: Boolean,
        accountDefault: Boolean? = null,
        dialog: Boolean = true,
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
        appState.saveWideDevice(true)
        accountDefault?.let { appState.saveWideAccount(it) }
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
            val row = composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).performScrollTo()
            if (dialog) {
                row.performClick()
                composeRule.waitForIdle()
                composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
            } else {
                row.captureRoboImage("src/test/snapshots/$name.png")
            }
        } finally {
            controller.onCleared()
        }
    }

    /** Captures Settings → Account with an account default and two customized chats, or its open picker. */
    private fun captureAccountChatDefaults(
        name: String,
        dark: Boolean,
        amoled: Boolean,
        dialog: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { "self-a" },
                accounts = listOf(UiOtherFixtures.account("account-a", "self-a")),
                activeAccountRef = "account-a",
                profileReader = { null },
            )
        appState.saveWideDevice(true)
        appState.saveWideAccount(if (dialog) null else false)
        appState.saveWideChat("group-1", true)
        appState.saveWideChat("group-2", false)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                AccountScreen(appState = appState, onBack = {}, onOpenDetail = {})
            }
        }
        composeRule.waitForIdle()
        if (!dialog) {
            composeRule.onNodeWithTag(ACCOUNT_WIDE_GROUP_MESSAGES_ROW_TAG).performScrollTo()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
            return
        }
        composeRule.onNodeWithTag(ACCOUNT_WIDE_GROUP_MESSAGES_ROW_TAG).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }
}
