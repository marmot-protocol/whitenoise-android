package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The slash-command list (#4462) and the Agent commands shortcut (#4463) in the production composer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentCommandSuggestionsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var observed = TextFieldValue()

    /** Typing `/` lists the agent's commands, and a pick replaces the slash with the command. */
    @Test
    fun listLight() {
        render(listOf(claude))
        type("/")
        capture("list_light")
        pick("compact", "/compact ")
    }

    /** At 200% text, two-line descriptions and argument hints stay readable in the list. */
    @Test
    fun listLargeFontLight() {
        render(listOf(claude), fontScale = 2f)
        type("/")
        capture("list_large_font")
        pick("model", "/model ")
    }

    /** Typed text filters the list, and a contains-match can still be picked. */
    @Test
    fun listFilteredDark() {
        render(listOf(claude), dark = true)
        type("/co")
        composeRule.onNodeWithTag("composer.agent_command.model").assertDoesNotExist()
        capture("list_filtered_dark")
        pick("autocompact", "/autocompact ")
    }

    /** Several agents in a group: rows grouped by agent, and a pick also mentions that agent. */
    @Test
    fun groupedRtl() {
        render(listOf(claude, codex), rtl = true, mentions = true)
        type("/")
        composeRule.onNodeWithText("Claude").assertIsDisplayed()
        capture("list_grouped_rtl")
        composeRule.onNodeWithText("Codex").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("composer.agent_command.review").performScrollTo()
        pick("review", "@npub1codex /review ")
    }

    /** Without agent commands `/` stays plain text and the shortcut is hidden. */
    @Test
    fun withoutAgentsSlashStaysLiteral() {
        render(emptyList(), toolbar = withCommands)
        type("/")
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").assertDoesNotExist()
    }

    /** On an empty draft the shortcut types `/` and opens the list. */
    @Test
    fun toolbarShortcutInAgentChatLight() {
        render(listOf(claude), toolbar = withCommands)
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").assertIsDisplayed()
        capture("toolbar_light")
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("/", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
    }

    /** Over existing text the shortcut opens the full list without editing, and the pick goes in front. */
    @Test
    fun toolbarShortcutOverDraftDark() {
        render(listOf(claude), toolbar = withCommands, dark = true, draft = "keep it short")
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("keep it short", observed.text)
        capture("toolbar_open_dark")
        pick("compact", "/compact keep it short")
    }

    /** The toolbar editor offers the Agent commands row in light theme. */
    @Test
    fun editorRowLight() = captureEditor("editor_light", dark = false)

    /** The toolbar editor offers the Agent commands row in dark theme. */
    @Test
    fun editorRowDark() = captureEditor("editor_dark", dark = true)

    /** Renders the toolbar editor with the shortcut on, scrolls to its Agent commands row and captures the editor. */
    private fun captureEditor(
        name: String,
        dark: Boolean,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface {
                    Box(Modifier.width(360.dp).height(700.dp).testTag(TAG)) {
                        ComposerToolbarEditor(
                            ComposerToolbarEditState(withCommands),
                            false,
                            { _, complete -> complete(false) },
                            {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("composer.customize.label.${ComposerShortcut.Commands.id}").performScrollTo()
        composeRule.onNodeWithText("Agent commands").assertIsDisplayed()
        capture(name)
    }

    /** Focuses the composer field and types [text]. */
    private fun type(text: String) {
        composeRule.onNode(hasSetTextAction()).performClick().performTextInput(text)
        composeRule.waitForIdle()
    }

    /** Picks the command row [name] and checks the resulting text, caret, closed list and kept focus. */
    private fun pick(
        name: String,
        expected: String,
    ) {
        composeRule.onNodeWithTag("composer.agent_command.$name").performClick()
        composeRule.waitForIdle()
        assertEquals(expected, observed.text)
        // The caret waits after the command for its arguments.
        assertEquals(TextRange(expected.indexOf("/$name ") + name.length + 2), observed.selection)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).assertIsFocused()
    }

    /** Records the tagged snapshot box as the baseline `composer_agent_commands_[name].png`. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_agent_commands_$name.png")
    }

    /** Renders the production composer with [commands], optional saved [toolbar] settings and a [draft]. */
    private fun render(
        commands: List<AgentCommandSet>,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        mentions: Boolean = false,
        toolbar: ComposerToolbarSettings? = null,
        draft: String = "",
    ) {
        observed = TextFieldValue(draft, TextRange(draft.length))
        val appState =
            toolbar?.let { settings ->
                context
                    .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .putString("composer_toolbar_v1", settings.encode())
                    .commit()
                emptyAppState()
            }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    Surface(Modifier.width(360.dp).height(480.dp)) {
                        Box(Modifier.testTag(TAG), contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                appState = appState,
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                initialDraft = observed,
                                onDraftChange = { value, _ -> observed = value },
                                mentionCandidates = if (mentions) members else emptyList(),
                                mentionPickerEnabled = mentions,
                                agentCommands = commands,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TAG = "agent_commands.snapshot"

        val claude =
            AgentCommandSet(
                "aa",
                "Claude",
                listOf(
                    AgentSessionCommand("compact", "", "Summarise the conversation so far to free up context"),
                    AgentSessionCommand("model", "<name>", "Switch the model for this session"),
                    AgentSessionCommand("autocompact", "on|off", "Compact automatically when context runs low"),
                    AgentSessionCommand("clear", "", null),
                ),
            )
        val codex =
            AgentCommandSet(
                "bb",
                "Codex",
                listOf(
                    AgentSessionCommand("review", "[path]", "Review the current changes"),
                    AgentSessionCommand("compact", "", "Summarise the conversation"),
                ),
            )
        val members =
            listOf(
                MentionComposer.Candidate(accountIdHex = "aa", npub = "npub1claude", displayName = "Claude"),
                MentionComposer.Candidate(accountIdHex = "bb", npub = "npub1codex", displayName = "Codex"),
            )
        val withCommands =
            ComposerToolbarSettings(
                listOf(ComposerShortcut.More, ComposerShortcut.Emoji, ComposerShortcut.Commands),
            )
    }
}
