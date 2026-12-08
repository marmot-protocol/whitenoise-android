package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatsScreen
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Each production recipient search surface sends a pasted clip through the recipient paste policy, which refuses a
 * clip naming two people instead of inserting its raw text as a plain search field would. The callers no mounted
 * test reaches yet are still checked in source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class RecipientPasteConsumerWiringTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clipboard: ClipboardManager = context.getSystemService(ClipboardManager::class.java)

    /** Copies two people at once, which only the recipient paste policy refuses. */
    @Before
    fun copyTwoRecipients() {
        val clip = ClipData.newPlainText("first", ALICE_NPUB)
        clip.addItem(ClipData.Item(BOB_NPUB))
        clipboard.setPrimaryClip(clip)
    }

    /** Leaves no clip behind for the next test. */
    @After
    fun clearClipboard() {
        clipboard.clearPrimaryClip()
    }

    /** New message's search, opened from the chat list, pastes through the recipient policy. */
    @Test
    fun newMessageSearchRefusesAnAmbiguousPaste() =
        withNewMessageFlow { app ->
            pasteInto("new_message.searchField")
            assertRefused(app, "new_message.searchField")
        }

    /** New group's member search, opened from New message, pastes through the recipient policy. */
    @Test
    fun newGroupSearchRefusesAnAmbiguousPaste() =
        withNewMessageFlow { app ->
            composeRule.onNodeWithText(context.getString(R.string.new_group)).performClick()
            pasteInto("new_group.search")
            assertRefused(app, "new_group.search")
        }

    /** The contact picker that adds people to an existing chat pastes through the recipient policy. */
    @Test
    fun contactPickerSearchRefusesAnAmbiguousPaste() {
        val app = emptyAppState()
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    ContactPickerScreen(
                        appState = app,
                        title = "Choose people",
                        selected = mutableStateListOf(),
                        onBack = {},
                        onConfirm = {},
                    )
                }
            }
            composeRule.onNodeWithContentDescription(context.getString(R.string.paste)).performClick()
            composeRule.waitForIdle()
            assertEquals("", composeRule.onNode(hasSetTextAction(), useUnmergedTree = true).editableText())
            assertEquals(refusal, app.toast?.title)
        } finally {
            app.mutationsScope.cancel()
        }
    }

    /** Adding people from a conversation or from chat details opens the contact picker covered above. */
    @Test
    fun conversationAndChatDetailsAddPeopleThroughTheContactPicker() {
        assertTrue(source("ui/conversation/ConversationScreen.kt").contains("ContactPickerScreen("))
        assertTrue(source("ui/group/GroupDetailsAddMembersRoute.kt").contains("ContactPickerScreen("))
    }

    /** The generic flow search field, used for non-recipient searches, keeps ordinary paste. */
    @Test
    fun genericSearchFieldRemainsOutsideTheRecipientPastePolicy() {
        val genericField = source("ui/chats/newchat/ChatFlowComponents.kt")

        assertFalse(genericField.contains("RecipientPastePolicy"))
        assertFalse(genericField.contains("RecipientSearchField("))
    }

    /** Opens New message from the production chat screen and always releases its jobs. */
    private fun withNewMessageFlow(exercise: (WhiteNoiseAppState) -> Unit) {
        val app = emptyAppState()
        val controller = ChatsController(app, requireNotNull(app.activeAccountRef)) { _, _ -> emptyList() }
        controller.isLoading = false
        try {
            composeRule.setContent { WhiteNoiseTheme { ChatsScreen(app, controller, {}, { _, _, _, _ -> }) } }
            composeRule.onNodeWithText(context.getString(R.string.new_chat)).performClick()
            exercise(app)
        } finally {
            controller.onCleared()
            app.mutationsScope.cancel()
        }
    }

    /** Taps the paste affordance inside the field tagged [fieldTag]. */
    private fun pasteInto(fieldTag: String) {
        composeRule
            .onNode(
                hasContentDescription(context.getString(R.string.paste)) and hasAnyAncestor(hasTestTag(fieldTag)),
                useUnmergedTree = true,
            ).performClick()
    }

    /** The field tagged [fieldTag] stayed empty and the surface told the person their paste was refused. */
    private fun assertRefused(
        app: WhiteNoiseAppState,
        fieldTag: String,
    ) {
        composeRule.waitForIdle()
        assertEquals("", composeRule.onNodeWithTag(fieldTag, useUnmergedTree = true).editableText())
        assertEquals(refusal, app.toast?.title)
    }

    private val refusal = AppText.Resource(R.string.error_invalid_identity_reference)

    /** The comment-stripped text of the main source file at [relativePath] below the app package. */
    private fun source(relativePath: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).first(File::isFile).motionOwnerSource()

    /** The editable text of this field node. */
    private fun SemanticsNodeInteraction.editableText(): String {
        val text = fetchSemanticsNode().config[SemanticsProperties.EditableText]
        return text.text
    }

    private companion object {
        const val ALICE_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val BOB_NPUB = "npub1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zygse4sl3h"
    }
}
