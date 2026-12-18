package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatFoldersScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun clearFolderPreferences() {
        app
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test fun customFolderChatCountUpdatesWhenMembershipChangesWhileComposed() {
        val accountRef = ACCOUNT_REF
        val appState =
            UiOtherFixtures.appState(app, accountRef, accounts = listOf(activeAccount()))
        val chatsController = ChatsController(appState)
        appState.attachChatsController(chatsController)
        setChatsControllerItems(chatsController, listOf(chatItem("g1")))
        val folder = appState.chatFolderPreferences.createFolder(accountRef, "Work")!!
        composeRule.setUiOtherContent { Surface { ChatFoldersScreen(appState = appState, onBack = {}) } }
        composeRule.onNodeWithTag(CHAT_FOLDERS_CONTENT_TAG).performScrollToNode(hasText("Work"))
        val zeroChats = app.resources.getQuantityString(R.plurals.chat_folder_chat_count, 0, 0)
        composeRule.onNode(hasText("Work") and hasText(zeroChats)).assertIsDisplayed()
        composeRule.runOnUiThread {
            appState.chatFolderPreferences.setChatInFolder(accountRef, folder.id, "g1", included = true)
        }
        composeRule.waitForIdle()
        val oneChat = app.resources.getQuantityString(R.plurals.chat_folder_chat_count, 1, 1)
        composeRule.onNode(hasText("Work") and hasText(oneChat)).assertIsDisplayed()
    }

    private fun setChatsControllerItems(
        controller: ChatsController,
        items: List<ChatListItem>,
    ) {
        controller.items = items
    }

    /** Returns the running active account summary for the chat folders screen. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)

    private fun chatItem(groupIdHex: String): ChatListItem =
        ChatListItem(
            group = group(groupIdHex),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = null,
            projection =
                UiOtherFixtures.chatListRow(groupIdHex, "Group $groupIdHex").copy(updatedAt = 1uL),
        )

    private fun group(id: String) =
        UiOtherFixtures.groupRecord(id, "nostr-$id").copy(
            endpoint = "endpoint-$id",
            encryptedMedia = encryptedMedia(),
        )

    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")

    private companion object {
        const val ACCOUNT_REF = "acct-a"
        val ACCOUNT_HEX = "a".repeat(64)
    }
}
