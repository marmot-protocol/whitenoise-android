package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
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

    /** The background color of the avatar tagged [tag], sampled above its initials. */
    private fun color(tag: String): Int {
        val bitmap = composeRule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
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
    }
}
