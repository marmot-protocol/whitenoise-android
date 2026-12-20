package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every native read decodes new Markdown arrays, so an unchanged chat row must still fold and project as unchanged:
 * the held row stays put and the published items keep their instance, which is what lets Compose skip every row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatListRowRereadEqualityTest {
    /** A live re-read of an unchanged row hits the fold dedup and keeps the held row. */
    @Test
    fun rereadRowFoldsAsUnchanged() {
        val controller = boundController()
        controller.foldChatRow(read())
        val held = controller.chatRowsByGroup.getValue(GROUP_ID)
        assertNotEquals(held, read())

        controller.foldChatRow(read(), ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH)
        controller.foldChatRow(read())

        assertSame(held, controller.chatRowsByGroup.getValue(GROUP_ID))
    }

    /** A window re-read of unchanged rows publishes nothing new, so Compose skips every row. */
    @Test
    fun rereadWindowKeepsPublishedItems() {
        val controller = boundController()
        controller.replaceChatRows(listOf(read()))
        controller.recompute()
        val published = controller.items

        controller.replaceChatRows(listOf(read()))
        controller.recompute()

        assertSame(published, controller.items)
    }

    /** A changed preview still publishes a new projection. */
    @Test
    fun changedPreviewStillPublishes() {
        val controller = boundController()
        controller.replaceChatRows(listOf(read()))
        controller.recompute()
        val published = controller.items

        controller.replaceChatRows(listOf(read(text = "edited")))
        controller.recompute()

        assertNotSame(published, controller.items)
    }

    /** A visible controller bound to one account, without native subscriptions. */
    private fun boundController(): ChatsController {
        val appState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(StateBMemoryDrafts()),
                accountIdHexResolver = { null },
                accounts = listOf(stateBAccount(ACCOUNT_REF, ACCOUNT_ID)),
                activeAccountRef = ACCOUNT_REF,
            )
        return ChatsController(appState).also { controller ->
            ChatsController::class.java
                .getDeclaredField("accountRef")
                .apply { isAccessible = true }
                .set(controller, ACCOUNT_REF)
            controller.setChatListVisible(true)
        }
    }

    /** One native read of the same row: equal content, freshly allocated Markdown arrays. */
    private fun read(text: String = "- item"): ChatListRowFfi =
        stateBChatRow().copy(
            groupIdHex = GROUP_ID,
            title = "Chat",
            lastMessage =
                stateBChatPreview().copy(
                    messageIdHex = MESSAGE_ID,
                    sender = "sender",
                    plaintext = text,
                    contentTokens = stateBNestedMarkdown(text),
                    timelineAt = 200uL,
                ),
            activitySortAt = 200uL,
            updatedAt = 200uL,
        )

    private companion object {
        private const val ACCOUNT_REF = "alice"
        private const val ACCOUNT_ID = "account-alice"
        private const val GROUP_ID = "group-reread"
        private val MESSAGE_ID = "c".repeat(64)
    }
}
