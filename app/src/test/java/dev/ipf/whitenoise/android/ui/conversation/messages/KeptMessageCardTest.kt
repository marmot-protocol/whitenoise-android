package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appMessageRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The kept-message card: titled, collapsed to a short preview until it is
 * long-pressed, paginated only when more than one message is kept, and absent
 * entirely once the stack empties.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-mdpi")
class KeptMessageCardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun anEmptyStackDrawsNothing() {
        render(KeptMessagesController())
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertDoesNotExist()
    }

    @Test
    fun oneKeptMessageShowsTitleAndPreview() {
        render(controllerWith("aa"))
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.floating_title)).assertIsDisplayed()
        composeRule.onNodeWithTag(KEPT_MESSAGE_TEXT_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KEPT_MESSAGE_PAGINATION_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(KEPT_MESSAGE_AUTHOR_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(KEPT_MESSAGE_SOURCE_TAG).assertDoesNotExist()
    }

    @Test
    fun builtInShortcodesRenderAsInlineArtwork() {
        render(controllerWith("aa"), author = "Alice :wn:", body = { "Ship it :marmot: :wn: `:marmot:`" })
        assertEquals(listOf(":marmot:", ":wn:"), inlineShortcodes(KEPT_MESSAGE_TEXT_TAG))
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf(":wn:"), inlineShortcodes(KEPT_MESSAGE_AUTHOR_TAG))
        composeRule.onNodeWithText("Ship it :marmot: :wn: `:marmot:`").assertIsDisplayed()
    }

    @Test
    fun severalKeptMessagesShowPagination() {
        render(controllerWith("aa", "bb"))
        composeRule.onNodeWithTag(KEPT_MESSAGE_PAGINATION_TAG).assertExists()
    }

    @Test
    fun longPressExpandsTheCard() {
        render(controllerWith("aa"))
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(KEPT_MESSAGE_EXPANDED_TAG).assertExists()
        composeRule.onNodeWithTag(KEPT_MESSAGE_AUTHOR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KEPT_MESSAGE_SOURCE_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KEPT_MESSAGE_COLLAPSE_TAG).assertExists()
    }

    @Test
    fun theOverflowMenuOffersTheKeptMessageActions() {
        render(controllerWith("aa"))
        composeRule.onNodeWithTag(KEPT_MESSAGE_MENU_TAG).performClick()
        composeRule.waitForIdle()
        listOf(
            R.string.go_to_message,
            R.string.floating_remove,
            R.string.floating_clear,
            R.string.floating_move_side,
            R.string.floating_move_top,
            R.string.floating_move_bottom,
        ).forEach { label ->
            composeRule.onNodeWithText(app.getString(label), substring = false).assertExists()
        }
    }

    @Test
    fun removingTheLastMessageDismissesTheCard() {
        val controller = controllerWith("aa")
        render(controller)
        composeRule.runOnIdle { controller.remove(KeptMessageKey(ACCOUNT, GROUP, "aa")) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertDoesNotExist()
        assertEquals(emptyList<KeptMessageKey>(), controller.keys(ACCOUNT))
    }

    private fun controllerWith(vararg ids: String): KeptMessagesController =
        KeptMessagesController().apply { ids.forEach { keep(KeptMessageKey(ACCOUNT, GROUP, it)) } }

    private fun inlineShortcodes(tag: String): List<String> =
        composeRule
            .onNodeWithTag(tag)
            .fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .flatMap { text -> text.getStringAnnotations(0, text.length).map { it.item } }

    /** Hosts the production overlay with one presentation per kept entry. */
    private fun render(
        controller: KeptMessagesController,
        author: String = "Alice",
        body: (String) -> String = { id -> "kept body $id" },
    ) {
        composeRule.setThemed {
            Box(Modifier.fillMaxSize()) {
                val entries =
                    rememberKeptMessageEntries(controller, ACCOUNT) { key ->
                        timelineMessage(key.messageIdHex)
                    }
                KeptMessagesOverlay(
                    state = KeptMessagesOverlayState(entries, controller, ACCOUNT),
                    composerHeight = 96.dp,
                    presentation = { entry ->
                        KeptMessagePresentation(
                            authorName = author,
                            body = body(entry.key.messageIdHex),
                            chatTitle = "Design",
                            timeLabel = "12:34",
                        )
                    },
                    onOpenMessage = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun timelineMessage(id: String): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                appMessageRecord(
                    messageIdHex = id,
                    groupIdHex = GROUP,
                    sender = "alice",
                    plaintext = "kept body $id",
                    recordedAt = 1_700_000_000uL,
                    receivedAt = 1_700_000_000uL,
                ),
            status = MessageStatus.Received,
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "group"
    }
}
