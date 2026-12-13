package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.WideGroupMessagesOverride
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.state.wideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.state.wideGroupMessagesInGroup
import dev.ipf.whitenoise.android.state.wideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleColumnTestTag
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.WIDE_GROUP_MESSAGES_CHAT_ROW_TAG
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsSearchEligibility
import dev.ipf.whitenoise.android.ui.settings.prepareSettingsSearch
import dev.ipf.whitenoise.android.ui.settings.searchSettings
import dev.ipf.whitenoise.android.ui.settings.settingsSearchCatalog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** End-to-end UI, settings search, per-group override, and bubble geometry tests for Wide group messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class WideGroupMessagesBehaviorTest : WideGroupMessagesTestFixtures() {
    @get:Rule val composeRule = createComposeRule()

    /** Restores the shared poll state so later tests start from the default layout. */
    @After
    fun releaseController() {
        pollState.updateWideGroupMessagesGlobalDefault(false)
        pollState.updateWideGroupMessagesOverrideInGroup(pollController.group.groupIdHex, null)
        pollController.onCleared()
    }

    /** The Settings → Chats switch flips the global default both ways and Settings search finds it by its aliases. */
    @Test
    fun globalSwitchInChatsSettingsTogglesAndIsSearchable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            UiOtherFixtures.appState(context, "account-a", draftStore = DraftStore.forContext(context))
        composeRule.setContent {
            WhiteNoiseTheme { ChatsScreen(appState, onBack = {}, onOpenDetail = {}) }
        }
        composeRule.onNodeWithTag("settings.chats.wide_group_messages").assertIsOff().performClick()
        composeRule.runOnIdle { assertTrue(appState.wideGroupMessagesGlobalDefault) }
        composeRule.onNodeWithTag("settings.chats.wide_group_messages").assertIsOn().performClick()
        composeRule.runOnIdle { assertFalse(appState.wideGroupMessagesGlobalDefault) }

        val eligibility =
            SettingsSearchEligibility(
                hasAccount = true,
                developer = false,
                amoled = false,
                pushAvailable = true,
            )
        val documents = prepareSettingsSearch(settingsSearchCatalog(), eligibility) { context.getString(it) }
        listOf("wide group", "full width", "sender avatar", "group layout").forEach { query ->
            assertTrue(
                "Expected Settings search to match '$query'",
                searchSettings(documents, query).any { it.entry.id == "Chats.wide_group_messages" },
            )
        }
    }

    /** The per-group picker writes an Off override over a global On, and Use default clears it again. */
    @Test
    fun perGroupPickerOverridesGlobalAndIsHiddenForDms() {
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
        val groupController =
            ConversationController(
                appState = appState,
                initialGroup =
                    UiOtherFixtures.groupRecord("group-wide", "nostr-group-wide").copy(name = "Design team"),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi("self-a", account = "account-a", local = true),
                            AppGroupMemberRecordFfi("member-b", account = null, local = false),
                            AppGroupMemberRecordFfi("member-c", account = null, local = false),
                        ),
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsScreen(
                    appState = appState,
                    controller = groupController,
                    onBack = {},
                    onLeft = {},
                )
            }
        }
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).assertExists()
        composeRule.onNodeWithText("Use default (On)").assertExists()
        composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).performClick()
        composeRule.onNode(hasText("Off") and hasAnyAncestor(isDialog())).performClick()
        composeRule.runOnIdle {
            assertEquals(WideGroupMessagesOverride.OFF, appState.wideGroupMessagesOverrideInGroup("group-wide"))
            assertFalse(appState.wideGroupMessagesInGroup("group-wide"))
        }
        composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).performClick()
        composeRule.onNode(hasText("Use default (On)") and hasAnyAncestor(isDialog())).performClick()
        composeRule.runOnIdle {
            assertNull(appState.wideGroupMessagesOverrideInGroup("group-wide"))
            assertTrue(appState.wideGroupMessagesInGroup("group-wide"))
        }
        groupController.onCleared()
    }

    /** Direct messages have no Wide group messages row in Chat settings. */
    @Test
    fun dmChatSettingsHidesWideGroupMessagesRow() {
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
        val dmController =
            ConversationController(
                appState = appState,
                initialGroup = UiOtherFixtures.groupRecord("dm-1", "nostr-dm-1").copy(name = ""),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi("self-a", account = "account-a", local = true),
                            AppGroupMemberRecordFfi("peer-b", account = null, local = false),
                        ),
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsScreen(
                    appState = appState,
                    controller = dmController,
                    onBack = {},
                    onLeft = {},
                )
            }
        }
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule.onNodeWithTag(WIDE_GROUP_MESSAGES_CHAT_ROW_TAG).assertDoesNotExist()
        dmController.onCleared()
    }

    /** In a three-member group, wide mode moves the bubble to the start edge, widens it and keeps the sender name. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // Real text measurement, so the wrapped bubble can use the freed width.
    fun wideGroupModeRemovesAvatarGutterExpandsBubbleAndKeepsSenderName() {
        val longMessage =
            message(
                1,
                3600uL,
                text =
                    "When wide group messages is enabled, incoming bubbles align to the start edge " +
                        "and gain the full avatar gutter width while keeping the sender name inside.",
            )
        val groupId = pollController.group.groupIdHex
        nameIncomingSender()
        val controller = threeMemberController()
        composeRule.setContent {
            Transcript(listOf(longMessage), dark = true, amoled = true, controller = controller, height = 420.dp)
        }
        composeRule.waitForIdle()
        val bubbleTag = messageBubbleColumnTestTag(longMessage.record.messageIdHex)
        val senderName = SENDER_NAME
        val standardBounds = composeRule.onNodeWithTag(bubbleTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        composeRule.onNodeWithText(senderName, useUnmergedTree = true).assertExists()

        // Enable globally -> incoming bubble moves left and gets wider; sender name remains visible.
        composeRule.runOnIdle { pollState.updateWideGroupMessagesGlobalDefault(true) }
        composeRule.waitForIdle()
        val wideBounds = composeRule.onNodeWithTag(bubbleTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(
            "Expected wide bubble to start closer to edge (std=${standardBounds.left}, wide=${wideBounds.left})",
            wideBounds.left.value < standardBounds.left.value - 30f,
        )
        assertTrue(
            "Expected wide bubble to gain width (std=${standardBounds.width}, wide=${wideBounds.width})",
            wideBounds.width.value > standardBounds.width.value + 30f,
        )
        composeRule.onNodeWithText(senderName, useUnmergedTree = true).assertExists()

        // Override this specific group back to Off -> standard layout with avatar gutter returns.
        composeRule.runOnIdle {
            pollState.updateWideGroupMessagesOverrideInGroup(groupId, WideGroupMessagesOverride.OFF)
        }
        composeRule.waitForIdle()
        val overriddenOffBounds =
            composeRule.onNodeWithTag(bubbleTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(standardBounds.left.value, overriddenOffBounds.left.value, 1f)
        assertEquals(standardBounds.width.value, overriddenOffBounds.width.value, 1f)
        controller.onCleared()
    }

    /** A chat opened for an inactive account resolves its own override, not the active account's. */
    @Test
    fun controllerResolvesWideOverrideForBoundAccountWhenInactive() {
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
                accountIdHexResolver = { if (it == "account-b") "self-b" else "self-a" },
                accounts =
                    listOf(
                        UiOtherFixtures.account("account-a", "self-a"),
                        UiOtherFixtures.account("account-b", "self-b"),
                    ),
                activeAccountRef = "account-a",
                profileReader = { null },
            )
        appState.updateWideGroupMessagesOverrideInGroup(
            "group-shared",
            WideGroupMessagesOverride.OFF,
            accountRef = "account-a",
        )
        appState.updateWideGroupMessagesOverrideInGroup(
            "group-shared",
            WideGroupMessagesOverride.ON,
            accountRef = "account-b",
        )
        val inactiveAccountController =
            ConversationController(
                appState = appState,
                initialGroup = UiOtherFixtures.groupRecord("group-shared", "nostr-group-shared"),
                accountRefOverride = "account-b",
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi("self-b", account = "account-b", local = true),
                            AppGroupMemberRecordFfi("member-c", account = null, local = false),
                            AppGroupMemberRecordFfi("member-d", account = null, local = false),
                        ),
                    ),
            )
        try {
            assertTrue(inactiveAccountController.hidesTranscriptSenderAvatars(appState))
        } finally {
            inactiveAccountController.onCleared()
        }
    }
}
