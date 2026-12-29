package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitSavedSettingUi
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.timelineReplyPreviewRecord
import dev.ipf.whitenoise.android.state.wideGroupMessagesForAccount
import dev.ipf.whitenoise.android.state.wideGroupMessagesForChat
import dev.ipf.whitenoise.android.state.wideGroupMessagesInGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_SENDER_HEADER_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_TEXT_BUBBLE_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderNameHeader
import dev.ipf.whitenoise.android.ui.conversation.messages.SENDER_INLINE_PHOTO_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleColumnTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.wideBubbleSenderPhoto
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.chatSettingRowTag
import dev.ipf.whitenoise.android.ui.settings.ChatDefaultsScreen
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsSearchEligibility
import dev.ipf.whitenoise.android.ui.settings.chatDefaultsRowTag
import dev.ipf.whitenoise.android.ui.settings.prepareSettingsSearch
import dev.ipf.whitenoise.android.ui.settings.scopedSettingResetTag
import dev.ipf.whitenoise.android.ui.settings.searchSettings
import dev.ipf.whitenoise.android.ui.settings.settingsSearchCatalog
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** End-to-end UI, settings search, per-group override, and bubble geometry tests for Wide group messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class WideGroupMessagesBehaviorTest : WideGroupMessagesTestFixtures() {
    @get:Rule val composeRule = createComposeRule()

    /** Restores the shared poll state so later tests start from the default layout. */
    @After
    fun releaseController() {
        pollState.saveWideDevice(null)
        pollState.saveWideChat(pollController.group.groupIdHex, null)
        pollController.onCleared()
    }

    /** The Settings → Chats switch flips the global default both ways and Settings search finds it by its aliases. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
            WhiteNoiseTheme {
                ExplanationHost { ChatsScreen(appState, onBack = {}, onOpenDetail = {}) }
            }
        }
        composeRule.onNodeWithTag("settings.chats.wide_group_messages").assertIsOff().performClick()
        awaitWrite { appState.settingForDevice(WIDE_GROUP_MESSAGES.key).value }
        composeRule.awaitSavedSettingUi(hasTestTag("settings.chats.wide_group_messages") and isOn())
        composeRule.onNodeWithTag("settings.chats.wide_group_messages").performClick()
        awaitWrite { !appState.settingForDevice(WIDE_GROUP_MESSAGES.key).value }
        composeRule.awaitSavedSettingUi(hasTestTag("settings.chats.wide_group_messages") and isOff())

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
        assertTrue(searchSettings(documents, "wide group").any { it.entry.id == "ChatDefaults.wide_group_messages" })
        assertWideMessagesHelp("settings.chats.wide_group_messages", context)
    }

    /** The chat picker stores Off over a device On and clears the override through the account default. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun perGroupPickerOverridesAndRestoresGlobal() {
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
        val groupController = wideSettingsGroup(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                ExplanationHost {
                    GroupDetailsScreen(appState = appState, controller = groupController, onBack = {}, onLeft = {})
                }
            }
        }
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        val row = chatSettingRowTag(WIDE_GROUP_MESSAGES)
        val resetRow = scopedSettingResetTag(row)
        val deviceSourceOn = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On · From device")
        composeRule
            .onNodeWithTag(row)
            .performScrollTo()
            .assert(isOn())
            .assert(deviceSourceOn)
            .performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        awaitWrite {
            appState.wideGroupMessagesForChat("group-wide").explicitValue == false
        }
        assertFalse(appState.wideGroupMessagesInGroup("group-wide"))
        composeRule.awaitSavedSettingUi(hasTestTag(row) and isOff() and hasText("This chat"))
        composeRule
            .onNodeWithTag(resetRow)
            .performScrollTo()
            .assert(
                hasContentDescription("Use account default for ${context.getString(WIDE_GROUP_MESSAGES.title)} (On)"),
            ).performClick()
        awaitWrite {
            appState.wideGroupMessagesForChat("group-wide").explicitValue == null
        }
        assertTrue(appState.wideGroupMessagesInGroup("group-wide"))
        composeRule.awaitSavedSettingUi(hasTestTag(row) and isOn() and deviceSourceOn)
        composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
        assertWideMessagesHelp(row, context)
        groupController.onCleared()
    }

    /** Both settings surfaces open the shared explanation. */
    private fun assertWideMessagesHelp(
        row: String,
        context: Context,
    ) {
        composeRule.onNodeWithTag(row).performTouchInput { longClick() }
        composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
        composeRule
            .onNodeWithTag("explanation.body")
            .assertTextEquals(context.getString(R.string.wide_group_messages_explanation))
    }

    /** Creates the group used to test a chat-local Wide group messages override. */
    private fun wideSettingsGroup(appState: WhiteNoiseAppState): ConversationController =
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
        composeRule.onNodeWithTag(chatSettingRowTag(WIDE_GROUP_MESSAGES)).assertDoesNotExist()
        dmController.onCleared()
    }

    /** In a three-member group, wide mode widens the bubble and moves the sender header above it. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // Real text measurement, so the wrapped bubble can use the freed width.
    fun wideGroupModeExpandsBubbleAndMovesSenderHeaderAboveIt() {
        val longMessage =
            message(
                1,
                3600uL,
                text =
                    "When wide group messages is enabled, incoming bubbles align to the start edge " +
                        "and gain the full avatar gutter width.",
            )
        val followUp = message(2, 3650uL, text = "Another message in the same sender run.")
        val groupId = pollController.group.groupIdHex
        nameIncomingSender()
        val controller = threeMemberController()
        composeRule.setContent {
            Transcript(
                listOf(longMessage, followUp),
                dark = true,
                amoled = true,
                controller = controller,
                height = 420.dp,
            )
        }
        composeRule.waitForIdle()
        val firstBubble =
            composeRule.onNode(
                hasTestTag(MESSAGE_TEXT_BUBBLE_TEST_TAG) and
                    hasAnyAncestor(hasTestTag(messageBubbleColumnTestTag(longMessage.record.messageIdHex))),
                useUnmergedTree = true,
            )
        val standardBounds = firstBubble.getUnclippedBoundsInRoot()
        val standardHeader = senderHeaderBounds()
        assertTrue(standardHeader.top > standardBounds.top && standardHeader.bottom <= standardBounds.bottom)

        // Enable globally -> incoming bubble moves left and gets wider; sender name remains visible.
        composeRule.runOnIdle { pollState.saveWideDevice(true) }
        composeRule.waitForIdle()
        val wideBounds = firstBubble.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected wide bubble to start closer to edge (std=${standardBounds.left}, wide=${wideBounds.left})",
            wideBounds.left.value < standardBounds.left.value - 30f,
        )
        assertTrue(
            "Expected wide bubble to gain width (std=${standardBounds.width}, wide=${wideBounds.width})",
            wideBounds.width.value > standardBounds.width.value + 30f,
        )
        assertWideSenderHeader(wideBounds, standardHeader)

        // Override this specific group back to Off -> standard layout with avatar gutter returns.
        composeRule.runOnIdle { pollState.saveWideChat(groupId, false) }
        composeRule.waitForIdle()
        val overriddenOffBounds = firstBubble.getUnclippedBoundsInRoot()
        assertEquals(standardBounds.left.value, overriddenOffBounds.left.value, 1f)
        assertEquals(standardBounds.width.value, overriddenOffBounds.width.value, 1f)
        val overriddenOffHeader = senderHeaderBounds()
        assertEquals(standardHeader.width.value, overriddenOffHeader.width.value, 0.5f)
        controller.onCleared()
    }

    /** The header aligns with the bubble and fits the avatar into the original name line. */
    private fun assertWideSenderHeader(
        wideBounds: DpRect,
        standardHeader: DpRect,
    ) {
        val wideHeader = senderHeaderBounds()
        assertTrue(wideHeader.bottom < wideBounds.top)
        assertEquals(wideBounds.left.value, wideHeader.left.value, 0.5f)
        composeRule
            .onNodeWithTag(MESSAGE_SENDER_HEADER_TEST_TAG, useUnmergedTree = true)
            .assertTextEquals(SENDER_NAME)
        assertEquals(standardHeader.height.value, wideHeader.height.value, 0.5f)
        assertEquals(
            standardHeader.width.value + standardHeader.height.value + Dimens.spaceXs.value,
            wideHeader.width.value,
            1f,
        )
    }

    /** Bounds of the transcript's one sender header, by tag, since with the photo its name is a child node. */
    private fun senderHeaderBounds() =
        composeRule
            .onNodeWithTag(MESSAGE_SENDER_HEADER_TEST_TAG, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()

    /** Holding the wide sender header opens message actions only outside multi-select. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideGroupSenderHeaderLongPressRespectsSelectionMode() {
        pollState.saveWideDevice(true)
        nameIncomingSender()
        val controller = threeMemberController()
        val item = message(1)
        val menuOpen = mutableStateOf(false)
        val selectionMode = mutableStateOf(false)
        var openedDuringSelection = false
        composeRule.setContent {
            WhiteNoiseTheme {
                RealPollMessage(
                    item,
                    menuOpen.value,
                    controller = controller,
                    selectionMode = selectionMode.value,
                ) { open ->
                    if (open && selectionMode.value) openedDuringSelection = true
                    menuOpen.value = open
                }
            }
        }

        val header = composeRule.onNodeWithTag(MESSAGE_SENDER_HEADER_TEST_TAG, useUnmergedTree = true)
        val actions = composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG)
        header.performTouchInput { longClick() }
        actions.assertIsDisplayed()
        composeRule.runOnIdle {
            selectionMode.value = true
            menuOpen.value = false
        }

        header.performTouchInput { longClick() }
        actions.assertDoesNotExist()
        composeRule.runOnIdle { assertFalse(openedDuringSelection) }
        controller.onCleared()
    }

    /** A lifted text bubble does not add a visible name inside its frame, and still announces the sender. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideGroupReplyMenuKeepsSenderNameOutOfPreviewFrame() {
        pollState.saveWideDevice(true)
        nameIncomingSender()
        val controller = threeMemberController()
        val parent = message(1, 3600uL, mine = true, text = "Can you share an update?")
        val source = message(2, 3650uL, text = "A quick update from Avery.")
        val quotedMessage =
            timelineReplyPreviewRecord(parent.record.messageIdHex, parent.record.sender, parent.record.plaintext)
        val reply =
            source.copy(
                projected =
                    checkNotNull(source.projected).copy(
                        replyToMessageIdHex = parent.record.messageIdHex,
                        replyPreview = quotedMessage,
                    ),
            )
        val menuOpen = mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                RealPollMessage(reply, menuOpen.value, older = parent, controller = controller) { menuOpen.value = it }
            }
        }

        val bubble = composeRule.onNodeWithTag(MESSAGE_TEXT_BUBBLE_TEST_TAG, useUnmergedTree = true)
        assertTrue(senderHeaderBounds().bottom < bubble.getUnclippedBoundsInRoot().top)
        bubble.performTouchInput { longClick() }

        val preview = hasTestTag("message-actions-preview")
        composeRule.onNode(preview).assertIsDisplayed().assert(hasContentDescription(SENDER_NAME, substring = true))
        composeRule
            .onNode(hasText(SENDER_NAME) and hasAnyAncestor(preview), useUnmergedTree = true)
            .assertDoesNotExist()
        assertFocusedReplyQuote(preview, parent.record.plaintext)
        controller.onCleared()
    }

    /** The lifted reply keeps both the quoted author's heading and the original excerpt. */
    private fun assertFocusedReplyQuote(
        preview: SemanticsMatcher,
        excerpt: String,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inPreview = hasAnyAncestor(preview)
        composeRule
            .onNode(hasText(context.getString(R.string.reply_you)) and inPreview, useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNode(hasText(excerpt) and inPreview, useUnmergedTree = true).assertIsDisplayed()
    }

    /** Only incoming messages in a wide group get the inline photo: not standard groups, overrides, DMs or own rows. */
    @Test
    fun inlineSenderPhotoOnlyForIncomingWideGroupMessages() {
        val groupController = threeMemberController()
        val dmController =
            ConversationController(
                appState = pollState,
                initialGroup = UiOtherFixtures.groupRecord("dm-wide", "nostr-dm-wide"),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi("self-a", account = "account-a", local = true),
                            AppGroupMemberRecordFfi(incomingSender, account = null, local = false),
                        ),
                    ),
            )
        try {
            assertNull(wideBubbleSenderPhoto(groupController, pollState, incomingSender, mine = false))
            pollState.saveWideDevice(true)
            assertNotNull(wideBubbleSenderPhoto(groupController, pollState, incomingSender, mine = false))
            assertNull(wideBubbleSenderPhoto(groupController, pollState, incomingSender, mine = true))
            assertNull(wideBubbleSenderPhoto(dmController, pollState, incomingSender, mine = false))
            pollState.saveWideChat(groupController.group.groupIdHex, false)
            assertNull(wideBubbleSenderPhoto(groupController, pollState, incomingSender, mine = false))
        } finally {
            groupController.onCleared()
            dmController.onCleared()
        }
    }

    /**
     * At 200% text in RTL each name is exactly as tall with the photo as without it, including a name that wraps.
     * A short name shows the photo within its line at the RTL start edge, agents keep their badge,
     * and the header reads the name once.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun inlineSenderPhotoNeverChangesHeaderHeight() {
        val longName = "Alexandra Konstantinopoulou-Vanderbergh of the Northern Reading Circle"
        val agentId = "a".repeat(64)
        var photoSize = 0.dp
        val photo: @Composable (Dp) -> Unit = { size ->
            photoSize = size
            InlinePhoto(size)
        }
        setRtlLargeTextContent(agentId) {
            SenderHeader(SENDER_NAME, incomingSender, null, "short")
            SenderHeader(SENDER_NAME, incomingSender, photo, "short-photo")
            SenderHeader(longName, incomingSender, null, "long")
            SenderHeader(longName, incomingSender, photo, "long-photo")
            SenderHeader(longName, agentId, photo, "agent")
        }

        assertTrue("the long name should wrap at 200%", height("long") > height("short") * 1.5f)
        assertEquals(height("short"), height("short-photo"), 0.5f)
        assertEquals(height("long"), height("long-photo"), 0.5f)

        val shortPhoto =
            composeRule.onNode(
                hasTestTag(SENDER_INLINE_PHOTO_TEST_TAG) and hasAnyAncestor(hasTestTag("short-photo")),
                useUnmergedTree = true,
            )
        shortPhoto.assertIsDisplayed()
        val photoBounds = shortPhoto.getUnclippedBoundsInRoot()
        assertTrue("photo was not drawn", photoSize > 0.dp && photoBounds.height > 0.dp)
        assertTrue("photo exceeds the name line", photoBounds.height.value <= height("short") + 0.5f)
        val shortPhotoHeader = composeRule.onNodeWithTag("short-photo").getUnclippedBoundsInRoot()
        assertEquals(
            "RTL puts the photo at the start (right) edge",
            shortPhotoHeader.right.value,
            photoBounds.right.value,
            0.5f,
        )
        composeRule
            .onNode(hasTestTag(MESSAGE_SENDER_HEADER_TEST_TAG) and hasAnyAncestor(hasTestTag("short-photo")))
            .assertTextEquals(SENDER_NAME)
        composeRule
            .onNode(hasContentDescription("AI agent") and hasAnyAncestor(hasTestTag("agent")), useUnmergedTree = true)
            .assertExists()
    }

    /** A name that just fits its line keeps its one-line height, and the dropped photo is never placed or composed. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun inlineSenderPhotoIsLeftOutWhenItWouldWrapTheName() {
        val tightWidth = mutableStateOf(0.dp)
        var droppedPhotoCompositions = 0
        setRtlLargeTextContent {
            SenderHeader(SENDER_NAME, incomingSender, null, "short")
            if (tightWidth.value > 0.dp) {
                Box(Modifier.width(tightWidth.value)) {
                    SenderHeader(
                        SENDER_NAME,
                        incomingSender,
                        { size ->
                            droppedPhotoCompositions += 1
                            InlinePhoto(size)
                        },
                        "tight-photo",
                    )
                }
            }
        }

        // The name just fits this width on one line, so adding the photo would wrap it.
        val shortWidth = composeRule.onNodeWithTag("short").getUnclippedBoundsInRoot().width
        composeRule.runOnIdle { tightWidth.value = shortWidth + 1.dp }
        assertEquals(height("short"), height("tight-photo"), 0.5f)
        val tightPhotos =
            composeRule
                .onAllNodes(
                    hasTestTag(SENDER_INLINE_PHOTO_TEST_TAG) and hasAnyAncestor(hasTestTag("tight-photo")),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
        assertTrue("a photo that would wrap the name must not be placed", tightPhotos.none { it.layoutInfo.isPlaced })
        assertEquals("a dropped inline photo must never compose or load an avatar", 0, droppedPhotoCompositions)
    }

    /** Height in dp of the node tagged [tag]. */
    private fun height(tag: String) =
        composeRule
            .onNodeWithTag(tag)
            .getUnclippedBoundsInRoot()
            .height
            .value

    /** Renders [content] in a 280dp RTL column at 200% text, marking [agentId] as a known agent. */
    private fun setRtlLargeTextContent(
        agentId: String? = null,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOfNotNull(agentId)),
            ) {
                WhiteNoiseTheme(fontScale = 2f) {
                    Column(Modifier.width(280.dp)) { content() }
                }
            }
        }
    }

    /** The test's stand-in for the inline sender photo: a monogram avatar that never fetches. */
    @Composable
    @Suppress("FunctionNaming")
    private fun InlinePhoto(size: Dp) {
        Avatar(title = SENDER_NAME, seed = incomingSender, size = size, allowRemoteFetch = false)
    }

    /** The shared group sender header outside a merged row, so its own merged semantics are what TalkBack reads. */
    @Composable
    @Suppress("FunctionNaming")
    private fun SenderHeader(
        name: String,
        sender: String,
        photo: (@Composable (Dp) -> Unit)?,
        tag: String,
    ) {
        // The tag sits on a wrapper so it does not compete with the header's own test tag.
        Box(Modifier.testTag(tag)) {
            MessageSenderNameHeader(
                displayName = name,
                senderAccountIdHex = sender,
                insideBubble = true,
                bubbleContentColor = Color.Black,
                rowMerged = false,
                clickableEnabled = true,
                onClick = {},
                onLongClick = {},
                leadingPhoto = photo,
            )
        }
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
        appState.saveWideChat("group-shared", false, accountRef = "account-a")
        appState.saveWideChat("group-shared", true, accountRef = "account-b")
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

    /** The account picker sets a default its chats inherit, leaving another account and explicit chats alone. */
    @Test
    fun accountDefaultFlowsIntoItsChatsOnly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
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
        appState.saveWideChat("group-off", false)
        composeRule.setContent {
            WhiteNoiseTheme { ChatDefaultsScreen(appState, onBack = {}) }
        }
        val row = chatDefaultsRowTag(WIDE_GROUP_MESSAGES)
        val resetRow = scopedSettingResetTag(row)
        val customized = hasText("Customized in 1 chat", substring = true)
        composeRule.onNodeWithTag(row).performScrollTo().assert(isOff() and customized)
        composeRule.onNodeWithTag(resetRow).assertDoesNotExist()
        composeRule.onNodeWithTag(row).performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        awaitWrite {
            appState.wideGroupMessagesForAccount("account-a")?.explicitValue == true
        }
        val accountOverride = hasText("This account", substring = true) and customized
        composeRule.awaitSavedSettingUi(hasTestTag(row) and isOn() and accountOverride)
        composeRule
            .onNodeWithTag(resetRow)
            .performScrollTo()
            .assert(
                hasContentDescription("Use device default for ${context.getString(WIDE_GROUP_MESSAGES.title)} (Off)"),
            )

        val inherited = appState.wideGroupMessagesForChat("group-new")
        assertEquals(true, inherited.value)
        assertEquals(SettingSource.Account, inherited.source)
        assertFalse(appState.wideGroupMessagesInGroup("group-off"))
        assertFalse(appState.wideGroupMessagesInGroup("group-new", accountRef = "account-b"))
        assertNull(appState.wideGroupMessagesForAccount("account-b")?.explicitValue)
    }

    /**
     * Waits for a settings save to commit. A save resumes on Main between its commits, and Robolectric's paused main
     * looper only runs while idled, so each check idles it first.
     */
    private fun awaitWrite(committed: () -> Boolean) {
        composeRule.waitUntil(WRITE_TIMEOUT_MS) {
            ShadowLooper.idleMainLooper()
            committed()
        }
    }

    private companion object {
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
