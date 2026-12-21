package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.window.OnBackInvokedCallback
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

/** The slash-command list (#4462) and the Agent commands shortcut (#4463) in the production composer. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AgentCommandSuggestionsScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var observed = TextFieldValue()

    /** Typing `/` lists the agent's commands, and a pick replaces the slash with the command. */
    @Test fun listLight() {
        render(listOf(claude))
        type("/")
        capture("list_light")
        pick("compact", "/compact ")
    }

    /** At 200% text, two-line descriptions and argument hints stay readable in the list. */
    @Test fun listLargeFontLight() {
        render(listOf(claude), fontScale = 2f)
        type("/")
        capture("list_large_font")
        pick("model", "/model ")
    }

    /** Typed text filters the list, and a contains-match can still be picked. */
    @Test fun listFilteredDark() {
        render(listOf(claude), dark = true)
        type("/co")
        composeRule.onNodeWithTag("composer.agent_command.model").assertDoesNotExist()
        capture("list_filtered_dark")
        pick("autocompact", "/autocompact ")
    }

    /** Several agents in a group: rows grouped by agent, and a pick also mentions that agent. */
    @Test fun groupedRtl() {
        render(listOf(claude, codex), rtl = true, mentions = true)
        type("/")
        composeRule.onNodeWithText("Claude").assertIsDisplayed()
        capture("list_grouped_rtl")
        // The list is lazy, so scroll it to rows that are not composed yet.
        val inSuggestions = hasAnyAncestor(hasTestTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG))
        val list = composeRule.onNode(hasScrollToNodeAction() and inSuggestions)
        list.performScrollToNode(hasText("Codex"))
        composeRule.onNodeWithText("Codex").assertIsDisplayed()
        list.performScrollToNode(hasTestTag("composer.agent_command.review"))
        pick("review", "@npub1codex /review ")
    }

    /** Without agent commands `/` stays plain text and the shortcut is hidden. */
    @Test fun withoutAgentsSlashStaysLiteral() {
        render(emptyList(), toolbar = withCommands)
        type("/")
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").assertDoesNotExist()
    }

    /** A Commands tap leaves Emoji open when the addressed agent has no commands. */
    @Test fun commandsWithoutRowsLeaveEmojiPickerOpen() {
        val draft = "@npub1codex "
        val commands = listOf(claude, codex.copy(commands = emptyList()))
        render(commands, mentions = true, toolbar = withCommands, draft = draft, animationsEnabled = false)
        val inlineEmojiSearch = composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG)
        inlineEmojiSearch.assertDoesNotExist()
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Emoji.id}").performClick()
        inlineEmojiSearch.assertIsDisplayed()
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        inlineEmojiSearch.assertIsDisplayed()
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
        assertEquals(draft, observed.text)
    }

    /** On an empty draft the shortcut types `/` and opens the list; tapping it again clears `/` and closes it. */
    @Test fun toolbarShortcutInAgentChatLight() {
        render(listOf(claude), toolbar = withCommands)
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").assertIsDisplayed()
        capture("toolbar_light")
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("/", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
    }

    /** Over existing text the shortcut opens the full list without editing, and the pick goes in front. */
    @Test fun toolbarShortcutOverDraftDark() {
        render(
            listOf(claude),
            toolbar = withCommands,
            dark = true,
            draft = "keep it short",
            animationsEnabled = false,
        )
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("keep it short", observed.text)
        capture("toolbar_open_dark")
        pick("compact", "/compact keep it short")
    }

    /** With the keyboard closed the toolbar shortcut types `/` and opens the list without raising the keyboard. */
    @Test fun toolbarShortcutKeepsKeyboardClosed() {
        composerImePaneHeightMemory.clear()
        var keyboardShows = 0
        render(
            listOf(claude),
            toolbar = withCommands,
            softwareKeyboardController = countingKeyboard { keyboardShows++ },
        )
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("/", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).assertIsNotFocused()
        assertEquals(0, keyboardShows)
        // Back closes the list and takes out the `/` the shortcut typed.
        Espresso.pressBack()
        composeRule.waitForIdle()
        assertEquals("", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
        assertEquals(0, keyboardShows)
    }

    /** A command pick requests the keyboard even if focus stays on the draft. */
    @Test fun pickingACommandRequestsTheKeyboardWhenTheDraftAlreadyHasFocus() {
        var keyboardShows = 0
        render(
            listOf(claude),
            toolbar = withCommands,
            softwareKeyboardController = countingKeyboard { keyboardShows++ },
        )
        type("notes")
        composeRule.onNode(hasSetTextAction()).assertIsFocused()
        val initialShows = keyboardShows
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals(initialShows, keyboardShows)
        pick("compact", "/compact notes")
        assertEquals(initialShows + 1, keyboardShows)
    }

    /** From the Plus menu, where Commands sits by default, it types `/` and opens the list with the keyboard closed. */
    @Test fun plusMenuShortcutOpensListWithKeyboardClosed() {
        composerImePaneHeightMemory.clear()
        var keyboardShows = 0
        render(
            listOf(claude),
            toolbar = ComposerToolbarSettings(),
            softwareKeyboardController = countingKeyboard { keyboardShows++ },
        )
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation.attachment.menu.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("/", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
        assertEquals(0, keyboardShows)
    }

    /**
     * A conversation rehydrates its saved draft after the composer mounts, replacing the text owner. The Plus menu's
     * Commands row must type `/` into the replacement the editor shows, not the retired owner.
     */
    @Test fun plusMenuCommandsWritesTheCurrentTextOwnerAfterDraftRehydration() {
        val (retired, current) = renderAndRehydrate(ComposerToolbarSettings())
        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation.attachment.menu.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertCommandsOpenedIn(current(), retired)
    }

    /** The pinned Commands button shares the menu row's callback, so it must follow the rehydrated owner too. */
    @Test fun pinnedCommandsWritesTheCurrentTextOwnerAfterDraftRehydration() {
        val (retired, current) = renderAndRehydrate(withCommands)
        composeRule.onNodeWithTag("composer.shortcut.${ComposerShortcut.Commands.id}").performClick()
        composeRule.waitForIdle()
        assertCommandsOpenedIn(current(), retired)
    }

    /**
     * A finished dictation replaces the text owner with its transcript. If that lands while the Plus menu is closing
     * after a Commands tap, the queued action must read the transcript and open the list over it, not type `/` over it.
     */
    @Test fun plusMenuCommandsQueuedDuringExitKeepsAReplacingTranscript() {
        var revision by mutableIntStateOf(0)
        var owner: ComposerTextState? = null
        render(listOf(claude), toolbar = ComposerToolbarSettings(), animationsEnabled = true) {
            val draft = if (revision == 0) "" else TRANSCRIPT
            rememberComposerTextState(DRAFT_KEY, TextFieldValue(draft, TextRange(draft.length)), revision)
                .also { owner = it }
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("conversation.attachment.menu.${ComposerShortcut.Commands.id}").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertEquals("", owner!!.valueState.value.text)
            revision++
        }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation.attachment.menu").assertDoesNotExist()
        assertEquals(TRANSCRIPT, owner!!.valueState.value.text)
        assertEquals("", observed.text)
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
    }

    /** Renders with a hoisted text owner and replaces it once, as a conversation's draft hydration does. */
    private fun renderAndRehydrate(toolbar: ComposerToolbarSettings): Pair<ComposerTextState, () -> ComposerTextState> {
        var revision by mutableIntStateOf(0)
        var owner: ComposerTextState? = null
        render(listOf(claude), toolbar = toolbar) {
            rememberComposerTextState(DRAFT_KEY, externalRevision = revision).also { owner = it }
        }
        val retired = owner!!
        composeRule.runOnIdle { revision++ }
        composeRule.waitForIdle()
        assertNotSame(retired, owner)
        return retired to { owner!! }
    }

    /** Checks that Commands wrote `/` into [current] and opened the list, leaving [retired] empty. */
    private fun assertCommandsOpenedIn(
        current: ComposerTextState,
        retired: ComposerTextState,
    ) {
        assertEquals(TextFieldValue("/", TextRange(1)), current.valueState.value)
        assertEquals("", retired.valueState.value.text)
        assertEquals("/", observed.text)
        composeRule.onNodeWithText("/").assertIsDisplayed()
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertIsDisplayed()
    }

    /** Pressing Back while Plus is closing cancels a queued Commands tap so draft, keyboard and list stay closed. */
    @Test fun plusMenuCommandsBackDuringExitCancelsOpenAndKeepsKeyboardClosed() {
        composerImePaneHeightMemory.clear()
        var keyboardShows = 0
        val keyboardController =
            object : SoftwareKeyboardController {
                override fun show() {
                    keyboardShows++
                }

                override fun hide() = Unit
            }
        var overlayBack: OnBackInvokedCallback? = null
        val registrar =
            ComposerOverlayBackRegistrar { _, callback ->
                overlayBack = callback
                val unregister: () -> Unit = { if (overlayBack === callback) overlayBack = null }
                unregister
            }
        render(
            commands = listOf(claude),
            toolbar = ComposerToolbarSettings(),
            animationsEnabled = true,
            overlayBackRegistrar = registrar,
            softwareKeyboardController = keyboardController,
        )
        composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation.attachment.menu").assertIsDisplayed()
        assertNotNull(overlayBack)
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("conversation.attachment.menu.${ComposerShortcut.Commands.id}").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertEquals("", observed.text)
            assertEquals(0, keyboardShows)
            assertNotNull(overlayBack)
            overlayBack!!.onBackInvoked()
        }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation.attachment.menu").assertDoesNotExist()
        assertNull(overlayBack)
        assertEquals("", observed.text)
        assertEquals(0, keyboardShows)
        composeRule.onNode(hasSetTextAction()).assertIsNotFocused()
        composeRule.onNodeWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG).assertDoesNotExist()
    }

    /** The toolbar editor offers the Agent commands row in light theme. */
    @Test fun editorRowLight() = captureEditor("editor_light", dark = false)

    /** The toolbar editor offers the Agent commands row in dark theme. */
    @Test fun editorRowDark() = captureEditor("editor_dark", dark = true)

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

    /** Records keyboard show requests without opening a real IME in the screenshot fixture. */
    private fun countingKeyboard(onShow: () -> Unit) =
        object : SoftwareKeyboardController {
            override fun show() = onShow()

            override fun hide() = Unit
        }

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

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_agent_commands_$name.png")
    }

    /** Renders the production composer with [commands], optional saved [toolbar] settings and a [draft]. */
    @Suppress("LongParameterList")
    private fun render(
        commands: List<AgentCommandSet>,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        mentions: Boolean = false,
        toolbar: ComposerToolbarSettings? = null,
        draft: String = "",
        animationsEnabled: Boolean = true,
        overlayBackRegistrar: ComposerOverlayBackRegistrar? = null,
        softwareKeyboardController: SoftwareKeyboardController? = null,
        waitForIdle: Boolean = true,
        textState: (@Composable () -> ComposerTextState)? = null,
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
            ShotsTheme(darkTheme = dark, fontScale = fontScale, rtl = rtl) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides animationsEnabled) {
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
                                overlayBackRegistrar = overlayBackRegistrar,
                                softwareKeyboardController =
                                    softwareKeyboardController ?: LocalSoftwareKeyboardController.current,
                                textState = textState?.invoke() ?: rememberComposerTextState(null, observed),
                            )
                        }
                    }
                }
            }
        }
        if (waitForIdle) composeRule.waitForIdle()
    }

    private companion object {
        const val TAG = "agent_commands.snapshot"
        const val DRAFT_KEY = "agent_commands.draft"
        const val TRANSCRIPT = "Ship it today"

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
