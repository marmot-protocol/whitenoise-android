package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Dictate button stays in the composer while a sent message is being edited. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w420dp-h780dp-mdpi")
class ComposerEditDictationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val platform = IdlePlatform()
    private val edits = ConversationUnsavedEdits().apply { messageId = MESSAGE }
    private val text = ComposerTextState(DRAFT, unsavedEdits = edits)
    private var draftWrites = 0
    private val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(DRAFT, 0L) },
            writeDraft = { _, _, _, _ ->
                draftWrites += 1
                1L
            },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            mountedEdits = { _, _ -> edits },
        )

    /** Starts each test without a keyboard height another test in this JVM remembered for the same window. */
    @Before
    fun clearRememberedKeyboardHeight() {
        composerImePaneHeightMemory.clear()
    }

    /** One tap starts a dictation that belongs to the edit, not to the unsent draft. */
    @Test
    fun toolbarDictateStartsInTheEdit() {
        render(ComposerToolbarSettings(listOf(ComposerShortcut.Dictation), ComposerToolbarLayout.AlwaysExpanded))
        startDictation()
        composeRule.onNodeWithContentDescription(context.getString(R.string.cancel)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertDoesNotExist()
        composeRule.runOnIdle { controller.cancel() }
    }

    /** A toolbar without the shortcut still offers Dictate from the Plus menu. */
    @Test
    fun plusMenuDictateStartsInTheEdit() {
        render(ComposerToolbarSettings(listOf(ComposerShortcut.Emoji), ComposerToolbarLayout.AlwaysExpanded))
        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.onNodeWithTag("conversation.attachment.menu.dictation").performScrollTo().performClick()
        assertDictatingIntoTheEdit()
        composeRule.runOnIdle { controller.cancel() }
    }

    /** A pinned Dictate stays in the toolbar while a message is edited. */
    @Test
    fun editWithDictate() {
        val pinned = listOf(ComposerShortcut.Dictation, ComposerShortcut.Emoji)
        render(ComposerToolbarSettings(pinned, ComposerToolbarLayout.AlwaysExpanded))
        composeRule.onNodeWithContentDescription(context.getString(R.string.dictate_text)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/composer_edit_dictation_idle.png")
    }

    /** Send publishes a message, so an edit's dictation shows Cancel and Paste only. */
    @Test
    fun editWhileDictating() {
        render(ComposerToolbarSettings(listOf(ComposerShortcut.Dictation), ComposerToolbarLayout.AlwaysExpanded))
        startDictation()
        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/composer_edit_dictation_active.png")
        composeRule.runOnIdle { controller.cancel() }
    }

    /** Taps the pinned Dictate control. */
    private fun startDictation() {
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.dictate_text))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertDictatingIntoTheEdit()
    }

    /** Dictation targets the edited message and its text, and has not written to the draft. */
    private fun assertDictatingIntoTheEdit() {
        composeRule.runOnIdle {
            assertEquals(MESSAGE, controller.state.target?.editingMessageId)
            assertEquals(
                EDIT,
                controller.state.target
                    ?.capturedDraft
                    ?.text,
            )
            assertEquals(0, draftWrites)
        }
    }

    /** Shows the composer mid-edit with the given [toolbar]. */
    private fun render(toolbar: ComposerToolbarSettings) {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString("composer_toolbar_v1", toolbar.encode())
            .commit()
        val appState = emptyAppState()
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    Box(Modifier.width(420.dp).height(300.dp), contentAlignment = Alignment.BottomCenter) {
                        ComposerBar(
                            appState = appState,
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            initialDraft = DRAFT,
                            editingMessageId = MESSAGE,
                            editingInitialText = EDIT,
                            draftAccountRef = ACCOUNT,
                            draftGroupIdHex = CHAT,
                            dictationController = controller,
                            dictationAccountRef = ACCOUNT,
                            dictationGroupIdHex = CHAT,
                            textState = text,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** A recognizer that grants every precondition and only answers when a test tells it to. */
    private class IdlePlatform : ConversationDictationPlatform {
        lateinit var listener: ConversationDictationRecognitionListener

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun createSession(listener: ConversationDictationRecognitionListener) =
            object : ConversationDictationRecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }.also { this.listener = listener }
    }

    private companion object {
        const val ACCOUNT = "account"
        const val CHAT = "chat"
        const val MESSAGE = "message"
        const val EDIT = "Let’s meet at noon"
        val DRAFT = TextFieldValue("Unsent draft")
    }
}
