package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListKeyboardTraversalTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val openedChats = mutableListOf<String>()
    private val openedProfiles = mutableListOf<String>()

    /** A direct-chat avatar must not become a hidden Tab stop between chats. */
    @Test fun tabMovesBetweenChatRowsAndEnterOpensTheFocusedChat() {
        renderRows()
        val direct = composeRule.onNodeWithTag("chat.row.g1")
        val group = composeRule.onNodeWithTag("chat.row.g2")
        direct.performSemanticsAction(SemanticsActions.RequestFocus)
        direct.assertIsFocused()

        direct.performKeyInput { pressKey(Key.Tab) }
        group.assertIsFocused()
        group.performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        direct.assertIsFocused()
        direct.performKeyInput { pressKey(Key.Tab) }
        group.performKeyInput { pressKey(Key.Enter) }

        composeRule.runOnIdle {
            assertEquals(listOf("g2"), openedChats)
            assertTrue(openedProfiles.isEmpty())
        }
    }

    /** D-pad navigation and activation use the same chat row targets as Tab and Enter. */
    @Test fun dpadMovesBetweenChatRowsAndCenterOpensTheFocusedChat() {
        renderRows()
        val direct = composeRule.onNodeWithTag("chat.row.g1")
        val group = composeRule.onNodeWithTag("chat.row.g2")
        direct.performSemanticsAction(SemanticsActions.RequestFocus)
        direct.performKeyInput { pressKey(Key.DirectionDown) }
        group.assertIsFocused()
        group.performKeyInput { pressKey(Key.DirectionUp) }
        direct.assertIsFocused()
        direct.performKeyInput { pressKey(Key.DirectionCenter) }

        composeRule.runOnIdle {
            assertEquals(listOf("g1"), openedChats)
            assertTrue(openedProfiles.isEmpty())
        }
    }

    /** The avatar tap and the row's accessibility action both open the same profile. */
    @Test fun directChatKeepsTheAvatarTapAndAccessibleProfileAction() {
        renderRows()
        val direct = composeRule.onNodeWithTag("chat.row.g1")
        direct.performTouchInput { click(Offset(40f, center.y)) }
        val action =
            direct
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsActions.CustomActions)
                .orEmpty()
                .single { it.label == context.getString(R.string.chat_list_search_open_profile) }
        composeRule.runOnIdle {
            assertTrue(action.action())
            assertEquals(List(2) { ChatRowPortFixtures.DRAFT_MENTION_NPUB }, openedProfiles)
            assertTrue(openedChats.isEmpty())
        }
    }

    /** Mounts the production chat rows in their lazy-list focus container. */
    private fun renderRows() {
        val state =
            ChatRowPortFixtures.state(context).apply {
                profiles.npubs.put(
                    ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX,
                    ChatRowPortFixtures.DRAFT_MENTION_NPUB,
                )
            }
        val row = ChatRowPortFixtures.item()
        val direct =
            row.copy(
                group = row.group.copy(name = ""),
                presentationOtherMemberAccount = ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX,
                presentationMemberCount = 2,
                projection = checkNotNull(row.projection).copy(conversationKind = ChatConversationKindFfi.DIRECT),
            )
        val group =
            row.copy(
                group = row.group.copy(groupIdHex = "g2"),
                projection = checkNotNull(row.projection).copy(groupIdHex = "g2"),
            )
        var inputMode: InputModeManager? = null
        composeRule.setUiOtherContent {
            inputMode = LocalInputModeManager.current
            LazyColumn(Modifier.fillMaxWidth()) {
                items(listOf(direct, group), key = ChatListItem::id) { ChatEntry(state, it) }
            }
        }
        composeRule.runOnIdle { assertTrue(checkNotNull(inputMode).requestInputMode(InputMode.Keyboard)) }
    }

    /** Records exactly which production row callback receives the input. */
    @Composable
    private fun ChatEntry(
        state: WhiteNoiseAppState,
        row: ChatListItem,
    ) {
        ChatListRow(
            item = row,
            appState = state,
            isMuted = false,
            selectionMode = false,
            selected = false,
            onOpen = { openedChats += row.id },
            onOpenProfile = { openedProfiles += it },
            onOpenActions = {},
            onDragSelectionStart = {},
            onDragSelection = { false },
            onDragSelectionEnd = {},
            onDragSelectionCancel = {},
            rangeDragActive = false,
            onToggleSelection = {},
        )
    }
}
