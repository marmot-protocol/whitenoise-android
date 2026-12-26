package dev.ipf.whitenoise.android.core

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.rememberMessageTextCopy
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Chat-list search matches a last-message placeholder in the app's language, and never an empty-chat placeholder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatListSearchLocalizedPreviewTest {
    @get:Rule val rule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appState = UiOtherFixtures.appState(context, activeAccountRef = null)
    private val photo =
        chat(
            "aa",
            "Hikers",
            StateRecords.chatListPreview(
                "01".repeat(32),
                plaintext = "",
                attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                attachmentCount = 1u,
            ),
        )
    private val deleted = chat("bb", "Team", StateRecords.chatListPreview("02".repeat(32), deleted = true))
    private val empty = chat("cc", "Family", lastMessage = null)

    /** A German photo placeholder is found as "Foto", the word the row shows, and not as the English "Photo". */
    @Test
    @Config(qualifiers = "de")
    fun germanPlaceholdersMatchTheRowLanguage() {
        assertEquals(listOf(photo.id), search("Foto"))
        assertEquals(emptyList<String>(), search("Photo"))
        assertEquals(listOf(deleted.id), search(context.getString(R.string.message_deleted_preview)))
    }

    /** A chat without messages has no preview text, so "no" or the empty-chat line matches nothing. */
    @Test fun chatsWithoutMessagesAreNotFoundByTheirEmptyPlaceholder() {
        assertEquals(emptyList<String>(), search("no"))
        assertEquals(emptyList<String>(), search("No messages yet"))
        assertEquals(listOf(empty.id), search("Family"))
    }

    /** Searches the three chats for [query] with the copy the chat list composes in the current locale. */
    private fun search(query: String): List<String> {
        val (titleCopy, messageCopy) = copies
        return applyChatListSearchAndFilter(listOf(photo, deleted, empty), query, appState, titleCopy, messageCopy)
            .map { it.id }
    }

    /** The title and message copy the chat list composes in the test's locale. */
    private val copies: Pair<GroupTitleCopy, MessageTextCopy> by lazy {
        lateinit var composed: Pair<GroupTitleCopy, MessageTextCopy>
        rule.setContent { composed = rememberGroupTitleCopy() to rememberMessageTextCopy() }
        rule.waitForIdle()
        composed
    }

    /** A named group chat whose row's last message is [lastMessage]. */
    private fun chat(
        idByte: String,
        name: String,
        lastMessage: ChatListMessagePreviewFfi?,
    ): ChatListItem {
        val id = idByte.repeat(32)
        return ChatListItem(
            group = StateRecords.groupRecord(groupIdHex = id, nostrGroupIdHex = id, name = name),
            latest = null,
            otherMemberAccount = null,
            memberCount = 3,
            memberSnapshot = null,
            projection =
                StateRecords.chatListRow(groupIdHex = id, title = name, groupName = name, lastMessage = lastMessage),
        )
    }
}
