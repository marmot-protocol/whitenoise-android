package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.avatarColorSeed
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.runGroupChange
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.conversation.TopBarUnderTest
import dev.ipf.whitenoise.android.ui.group.GROUP_CHANGE_TARGET_TAG
import dev.ipf.whitenoise.android.ui.group.GroupChangeConfirmationDialog
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.group.GroupEditScreen
import dev.ipf.whitenoise.android.ui.profile.PersonSharedGroupAvatars
import dev.ipf.whitenoise.android.ui.profile.PersonSharedGroupRow
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A chat without a picture has the same color behind its initials in the chat list as in its header and profile. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChatAvatarColorCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A direct chat's row takes the peer's color, not one derived from MDK's placeholder key. */
    @Test
    fun directChatRowHasThePeersColor() {
        val item = chatItem(ChatConversationKindFfi.DIRECT, PresentationSourceFfi.PEER_FALLBACK, peerId = PEER)
        assertRowHasColorOf(PEER, item)
    }

    /** A group's row takes the group's color, not one derived from MDK's placeholder key. */
    @Test
    fun groupRowHasTheGroupsColor() {
        val item = chatItem(ChatConversationKindFfi.GROUP, PresentationSourceFfi.GROUP_FALLBACK, peerId = null)
        assertRowHasColorOf(GROUP, item)
    }

    /** The question about a refused group change shows a direct chat in its row's color. */
    @Test
    fun groupChangeQuestionHasTheRowsColor() {
        val item = directChat()
        val state = stateListing(item)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch {
            runCatching {
                state.runGroupChange(OWNER, GROUP) { throw MarmotKitException.GroupCatchingUp(GROUP) }
            }
        }
        composeRule.waitUntil { state.groupChangeConfirmations.pending != null }
        val question = checkNotNull(state.groupChangeConfirmations.pending)
        assertSurfaceHasRowsColor(item, state, GROUP_CHANGE_TARGET_TAG) { GroupChangeConfirmationDialog(question) }
        scope.cancel()
    }

    /** The shared-group preview shows an unnamed two-person group in its row's color. */
    @Test
    fun sharedGroupPreviewHasTheRowsColor() {
        val item = unnamedPair()
        assertSurfaceHasRowsColor(item, stateListing(item), SURFACE) {
            Box(Modifier.testTag(SURFACE)) {
                PersonSharedGroupAvatars(listOf(PersonSharedGroupRow(GROUP, TITLE, item)))
            }
        }
    }

    /** Edit group shows an unnamed two-person group in its row's color. */
    @Test
    fun editGroupHasTheRowsColor() {
        val item = unnamedPair()
        val state = stateListing(item)
        val controller = ConversationController(state, item.group, initialMemberSnapshot = GroupMemberSnapshot(PAIR))
        assertSurfaceHasRowsColor(item, state, SURFACE) {
            Box(Modifier.testTag(SURFACE)) { GroupEditScreen(state, controller, onBack = {}) }
        }
    }

    /** The question about deleting a direct chat from Chats shows it in its row's color. */
    @Test
    fun deleteQuestionHasTheRowsColor() {
        val item = directChat()
        val state = stateListing(item)
        val chats = checkNotNull(state.groupPresentationChatsController)
        val pending = PendingLocalChatDelete.capture(listOf(item), chats, state)
        val request = mutableStateOf<PendingLocalChatDelete?>(pending)
        assertSurfaceHasRowsColor(item, state, surfaceTag = null) {
            ChatListLocalDeleteConfirmation(state, chats, request, emptySet(), GroupTitleCopy("", { "" }, "Group")) {}
        }
    }

    /** Leaving a direct chat from chat details shows it in its row's color. */
    @Test
    fun leaveQuestionFromDetailsHasTheRowsColor() {
        assertDetailsQuestionHasRowsColor(directChat(), ChatConversationKindFfi.DIRECT, R.string.leave_chat)
    }

    /** Deleting an unnamed group of two from chat details shows it in its row's color. */
    @Test
    fun deleteQuestionFromDetailsHasTheRowsColor() {
        val action = R.string.chat_row_action_delete_group
        assertDetailsQuestionHasRowsColor(unnamedPair(), ChatConversationKindFfi.GROUP, action, retired = true)
    }

    /** A direct chat opened before its members load has the peer's color at once and keeps it when they arrive. */
    @Test
    fun headerKeepsItsColorWhenMembersLoad() {
        val item = directChat()
        val state = stateListing(item)
        val controller = ConversationController(state, item.group, initialIsDm = true)
        val frame = MarmotWindowTestFakes.conversationFrame(TITLE)
        val header = frame.header.copy(selected = checkNotNull(item.selectedPresentation), avatarAsset = null)
        controller.window.install(frame.copy(header = header))
        assertTrue("the header must open without members", controller.avatarAccount == null)
        composeRule.setUiOtherContent {
            Row {
                Box(Modifier.testTag("row")) { ChatListItemAvatar(item, state, OWNER, TITLE, 40.dp) }
                TopBarUnderTest(state, controller, openDetailsDescription = "Details")
            }
        }
        composeRule.waitForIdle()
        assertEquals("the header opens in the row's color", color("row"), color(HEADER_AVATAR))
        assertEquals("chat details opens in the same color", PEER, controller.avatarColorSeed)
        composeRule.runOnIdle {
            controller.members = PAIR
            controller.membersLoaded = true
        }
        composeRule.waitForIdle()
        assertEquals("the members must have loaded", PEER, controller.avatarAccount)
        assertEquals("the header keeps its color", color("row"), color(HEADER_AVATAR))
    }

    /** Every review of a group action passes the chat's color, and Edit group and chat details share one seed. */
    @Test
    fun reviewsAndDetailsUseTheChatsColor() {
        val seeds =
            mapOf(
                "ui/chats/ChatDepartureBatchDialog.kt" to "colorSeed = it.avatarColorSeed",
                "ui/chats/ChatListLocalDeleteConfirmation.kt" to "colorSeed = item.avatarColorSeed",
                "ui/group/GroupDetailsAddMembersRoute.kt" to "colorSeed = controller.avatarColorSeed",
                "ui/group/GroupDetailsScreen.kt" to "group = rememberConversationReviewGroup(",
                "ui/profile/ProfileAddToGroupsSections.kt" to "colorSeed = item.avatarColorSeed",
                "ui/profile/ProfileSheetGroupAdmin.kt" to "colorSeed = controller.avatarColorSeed",
                "ui/profile/ProfileSheetGroupPickers.kt" to "colorSeed = group.avatarColorSeed",
                "ui/group/GroupDetailsOverview.kt" to "seed = controller.avatarColorSeed",
                "ui/group/GroupEditScreen.kt" to "seed = controller.avatarColorSeed",
            )
        seeds.forEach { (file, seed) -> assertTrue("$file must use the chat's color", seed in mainSource(file)) }
        val offenders =
            mainKotlinFiles("ui").filter { file ->
                Regex("""\bseed\s*=[^,\n]*\bgroupIdHex""").containsMatchIn(file.readText())
            }
        assertTrue("these files color a chat from its group id alone: $offenders", offenders.isEmpty())
    }

    /** No composable colors an avatar from MDK's picture key, and the two chat-list surfaces share one seed. */
    @Test
    fun noScreenColorsAChatFromThePictureKey() {
        val offenders =
            mainKotlinFiles("ui").filter { file ->
                Regex("""\bseed\s*=[^,\n]*selectedAvatarSeed""").containsMatchIn(file.readText())
            }
        assertTrue("these files color an avatar from MDK's picture key: $offenders", offenders.isEmpty())
        val row = mainSource("ui/chats/ChatRowAvatar.kt").functionBody("ChatListItemAvatar")
        val storage = mainSource("ui/settings/ManageStorageSections.kt").functionBody("StorageChatRow")
        assertTrue("chat rows and pickers share the chat's color", "seed = item.avatarColorSeed" in row)
        assertTrue("Manage storage shares the chat's color", "seed = it.avatarColorSeed" in storage)
    }

    /** Renders [item]'s chat-list avatar beside the avatar the header draws for [headerSeed] and compares colors. */
    private fun assertRowHasColorOf(
        headerSeed: String,
        item: ChatListItem,
    ) {
        val state =
            UiOtherFixtures.appState(
                RuntimeEnvironment.getApplication(),
                OWNER,
                accounts = listOf(UiOtherFixtures.account(OWNER, SELF)),
                accountIdHexResolver = { SELF },
            )
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = OWNER)
        composeRule.setUiOtherContent {
            Row {
                Box(Modifier.testTag("row")) { ChatListItemAvatar(item, state, OWNER, TITLE, 64.dp) }
                Box(Modifier.testTag("header")) { Avatar(TITLE, headerSeed, 64.dp) }
                Box(Modifier.testTag("key")) { Avatar(TITLE, PICTURE_KEY, 64.dp) }
            }
        }
        composeRule.waitForIdle()
        assertNotEquals("the picture key must have its own color to prove anything", color("header"), color("key"))
        assertEquals("the row and the header must share one color", color("header"), color("row"))
    }

    /** Opens the question behind [action] in chat details, whose picture must have the color of [item]'s row. */
    private fun assertDetailsQuestionHasRowsColor(
        item: ChatListItem,
        kind: ChatConversationKindFfi,
        @StringRes action: Int,
        retired: Boolean = false,
    ) {
        val state = stateListing(item)
        val row =
            notificationChatListRow().copy(groupIdHex = GROUP, title = "", groupName = "", conversationKind = kind)
        val controller =
            ConversationController(
                state,
                item.group.copy(disbanded = retired),
                initialMemberSnapshot = GroupMemberSnapshot(PAIR),
                initialChatListRow = row,
            )
        val label = RuntimeEnvironment.getApplication().getString(action)
        assertSurfaceHasRowsColor(
            item = item,
            state = state,
            surfaceTag = null,
            open = { composeRule.onNodeWithText(label).performScrollTo().performClick() },
        ) { GroupDetailsScreen(state, controller, onBack = {}, onLeft = {}) }
    }

    /** Renders [surface] beside [item]'s row, runs [open], and checks for the row's color instead of the group's. */
    private fun assertSurfaceHasRowsColor(
        item: ChatListItem,
        state: WhiteNoiseAppState,
        surfaceTag: String?,
        open: () -> Unit = {},
        surface: @Composable () -> Unit,
    ) {
        composeRule.setUiOtherContent {
            Column {
                Row {
                    Box(Modifier.testTag("row")) { ChatListItemAvatar(item, state, OWNER, TITLE, 64.dp) }
                    Box(Modifier.testTag("group")) { Avatar(TITLE, GROUP, 64.dp) }
                }
                surface()
            }
        }
        composeRule.waitForIdle()
        val row = color("row")
        val group = color("group")
        assertNotEquals("the group's own color must differ to prove anything", row, group)
        open()
        composeRule.waitForIdle()
        val node =
            if (surfaceTag == null) {
                // Leaving reads the members off the main thread first, which waitForIdle does not wait for.
                composeRule.waitUntil(5_000) { composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNode(isDialog())
            } else {
                composeRule.onNodeWithTag(surfaceTag, useUnmergedTree = true)
            }
        val bitmap = node.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue("the surface must draw the row's color", row in pixels)
        if (surfaceTag != null) assertFalse("the surface draws the bare group's color", group in pixels)
    }

    /** An app state whose chat list shows [item]. */
    private fun stateListing(item: ChatListItem): WhiteNoiseAppState {
        val state =
            UiOtherFixtures.appState(
                RuntimeEnvironment.getApplication(),
                OWNER,
                accounts = listOf(UiOtherFixtures.account(OWNER, SELF)),
                accountIdHexResolver = { SELF },
            )
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = OWNER)
        val chats = ChatsController(state, OWNER) { _, _ -> emptyList() }
        chats.publishItemsForTest(listOf(item))
        state.attachChatsController(chats)
        return state
    }

    /** A direct chat without a picture. */
    private fun directChat() = chatItem(ChatConversationKindFfi.DIRECT, PresentationSourceFfi.PEER_FALLBACK, PEER)

    /** An unnamed chat of two people that MDK classifies as a group, so only its members name the peer. */
    private fun unnamedPair(): ChatListItem {
        val row =
            notificationChatListRow().copy(
                groupIdHex = GROUP,
                title = "",
                groupName = "",
                conversationKind = ChatConversationKindFfi.GROUP,
                lastMessage = null,
            )
        val item = chatListItemFromProjection(row, null, null, activeAccountIdHex = SELF, members = PAIR)
        check(item.avatarAccount == PEER)
        return item
    }

    /** The background color of the avatar tagged [tag], sampled above its initials. */
    private fun color(tag: String): Int {
        val bitmap = composeRule.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        return bitmap.getPixel(bitmap.width / 2, bitmap.height / 8)
    }

    /** A chat without a picture whose MDK placeholder carries its own key. */
    private fun chatItem(
        kind: ChatConversationKindFfi,
        source: PresentationSourceFfi,
        peerId: String?,
    ): ChatListItem {
        val named = if (peerId == null) TITLE else ""
        val row =
            notificationChatListRow().copy(
                groupIdHex = GROUP,
                title = named,
                groupName = named,
                conversationKind = kind,
                lastMessage = null,
            )
        val presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal(TITLE),
                avatar = SelectedAvatarFfi.Placeholder(PICTURE_KEY, source),
                titleSource = source,
                avatarSource = source,
                peerId = peerId,
                resolution = PresentationResolutionFfi.CACHED,
            )
        val item = chatListItemFromProjection(row, presentation, null, activeAccountIdHex = SELF)
        check(item.avatarAccount == peerId)
        return item
    }

    private companion object {
        const val OWNER = "a"
        const val TITLE = "Maya"
        const val PICTURE_KEY = "placeholder-key"
        val SELF = "11".repeat(32)
        val PEER = "22".repeat(32)
        val GROUP = "33".repeat(32)
        val PAIR =
            listOf(
                AppGroupMemberRecordFfi(SELF, OWNER, local = true),
                AppGroupMemberRecordFfi(PEER, null, local = false),
            )
        const val SURFACE = "surface"
        const val HEADER_AVATAR = "conversation.header.avatar"
    }
}
