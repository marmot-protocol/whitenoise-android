package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Empty and non-empty chat lists enter New message through the production chat screen's one flow host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class NewMessageEntryRouteCoverageTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The empty list's New chat action opens the New message flow. */
    @Test
    fun emptyListNewChatActionOpensTheNewMessageFlow() =
        withChatsScreen(rows = emptyList()) {
            composeRule.onNodeWithTag(NEW_MESSAGE_FLOW_TAG).assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.new_chat)).performClick()
            composeRule.onNodeWithTag(NEW_MESSAGE_FLOW_TAG).assertIsDisplayed()
        }

    /** A list with chats opens the same New message flow from its floating pen. */
    @Test
    fun nonEmptyListPenOpensTheNewMessageFlow() =
        withChatsScreen(rows = listOf("group")) {
            composeRule.onNodeWithTag(NEW_MESSAGE_FLOW_TAG).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).performClick()
            composeRule.onNodeWithTag(NEW_MESSAGE_FLOW_TAG).assertIsDisplayed()
        }

    /** Mounts the production chat screen over [rows] and always releases its jobs. */
    private fun withChatsScreen(
        rows: List<String>,
        exercise: () -> Unit,
    ) {
        val app = emptyAppState()
        val controller = ChatsController(app, requireNotNull(app.activeAccountRef)) { _, _ -> emptyList() }
        controller.items = rows.map { chatListItemFromProjection(chatRow(it)) }
        controller.isLoading = false
        try {
            composeRule.setContent { WhiteNoiseTheme { ChatsScreen(app, controller, {}, { _, _, _, _ -> }) } }
            exercise()
        } finally {
            controller.onCleared()
            app.mutationsScope.cancel()
        }
    }

    private companion object {
        /** A control only the New message flow host composes. */
        const val NEW_MESSAGE_FLOW_TAG = "new_message.agentSettings"
    }
}
