package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.PendingInviteAvatarFetchGuardTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Who answers for a chat's pictures (#6279): the open page, the chat list of its account, or a picker that shows the
 * chats of another one. A chat nobody knows gets no pictures. [PendingInviteAvatarFetchGuardTest] is the gate that owns
 * the rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatPicturesTest {
    private val fixture = InvitedProfileFixture(directMessage = false)
    private val state get() = fixture.state

    /** Restores the process-wide image loader. */
    @After
    fun tearDown() = fixture.close()

    /** Until the chat's membership is read, only the user's own picture may be requested. */
    @Test
    fun aChatNobodyKnowsLoadsOnlyTheUsersOwnPicture() {
        val pictures = ChatPictures(state, ACCOUNT_REF, GROUP)
        assertEquals(false, pictures.allows(INVITER))
        assertEquals(true, pictures.allows(ACCOUNT))
        assertEquals("nothing withholds it either", false, pictures.isWithheld())
    }

    /** An open chat answers before the chat list has loaded, and not any more once it is closed. */
    @Test
    fun aClosedPageAnswersNoLonger() {
        val page = fixture.conversation(fixture.accepted())
        val pictures = ChatPictures(state, ACCOUNT_REF, GROUP, page)
        assertEquals(true, pictures.allows(INVITER))
        page.onCleared()
        assertEquals(false, pictures.allows(INVITER))
    }

    /** The share picker shows another account's chats from a list of its own, which answers while it is shown. */
    @Test
    fun aPickersListAnswersForItsOwnAccount() {
        val list = listOfAnotherAccount()
        val pictures = ChatPictures(state, OTHER_ACCOUNT, GROUP)
        assertEquals("before", false, pictures.allows(INVITER))
        state.attachedChatList.answering.showInPicker(list, shown = true)
        assertEquals("shown", true, pictures.allows(INVITER))
        assertEquals("the active account", false, ChatPictures(state, ACCOUNT_REF, GROUP).allows(INVITER))

        list.applyChatListRow(fixture.chatListRow(fixture.removed()))
        assertEquals("removed meanwhile", false, pictures.allows(INVITER))
        list.applyChatListRow(fixture.chatListRow(fixture.accepted()))
        state.attachedChatList.answering.showInPicker(list, shown = false)
        assertEquals("closed", false, pictures.allows(INVITER))
        list.onCleared()
    }

    /** The chats of an account that is not the active one, with one joined group. */
    private fun listOfAnotherAccount(): ChatsController =
        ChatsController(state, OTHER_ACCOUNT, memberSnapshotLoader = { _, _ -> emptyList() }).also {
            it.applyChatListRow(fixture.chatListRow(fixture.accepted()))
        }

    private companion object {
        const val OTHER_ACCOUNT = "account-b"
    }
}
