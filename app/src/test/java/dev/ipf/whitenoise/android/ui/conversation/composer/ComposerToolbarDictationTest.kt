package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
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
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private typealias DictationSession = ConversationDictationRecognitionSession

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w420dp-h780dp-mdpi")
class ComposerToolbarDictationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var text: ComposerTextState
    private var storedDraft = TextFieldValue()
    private var storedRevision = 0L
    private var owner by mutableStateOf(DICTATION_ACCOUNT to DICTATION_CHAT)
    private val replacementDraft = TextFieldValue("Replacement draft")
    private val platform = ListeningPlatform()
    private var cameraCalls = 0
    private var leaves = 0

    /** Starts each test without a keyboard height another test in this JVM remembered for the same window. */
    @Before
    fun clearRememberedKeyboardHeight() {
        composerImePaneHeightMemory.clear()
    }

    /** Edit Cancel needs its own touch target even while dictation replaces Send. */
    @Test fun narrowRtlEditCancelClearsDictation() = assertEditCancelClear(280, 100, LayoutDirection.Rtl)

    /** Narrow expanded toolbars still need separate edit and dictation outcomes. */
    @Test fun narrowEditCancelClearsDictation() = assertEditCancelClear(200, 600, LayoutDirection.Ltr)

    /** Check semantic bounds and touch bounds on the real composer with an active recognition session. */
    private fun assertEditCancelClear(
        width: Int,
        height: Int,
        direction: LayoutDirection,
    ) {
        val style = RowStyle(direction = direction, fontScale = 2f, width = width, edit = "An edit ".repeat(20))
        val controller = renderDictating(listOf(ComposerShortcut.Camera), height, style)
        try {
            val cancel = composeRule.onNodeWithTag(COMPOSER_EDIT_CANCEL_TAG).assertIsDisplayed().fetchSemanticsNode()
            val actions = composeRule.onNodeWithTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG).fetchSemanticsNode()
            val target = cancel.touchBoundsInRoot
            val controls = actions.boundsInRoot
            assertTrue("Cancel keeps a full target: $target", target.width >= 48f && target.height >= 48f)
            assertTrue("dictation remains reachable: $controls", controls.width >= 48f)
            assertFalse("Cancel $target overlaps dictation $controls", target.overlaps(controls))
        } finally {
            controller.cancel()
        }
    }

    /** A tall row keeps every mandatory dictation outcome reachable beside the full optional toolbar. */
    @Test fun activeControlsSurviveManyActionsAndARemovedLauncher() = assertActiveControls(360)

    /** A narrow tall row scrolls the mandatory outcomes rather than overlapping the optional toolbar groups. */
    @Test fun narrowActiveControlsScrollWithoutOverlappingTheOptionalToolbar() = assertActiveControls(200)

    /** A short narrow row keeps readable input and scrollable outcomes, with no room spent on an Emoji entry. */
    @Test fun shortNarrowActiveRowKeepsInputAndScrollableMandatoryOutcomes() = assertActiveControls(200, 100)

    /** A short dictation row keeps an enabled Emoji entry that opens the picker without stopping dictation. */
    @Test
    fun shortActiveRowKeepsAnEmojiEntryWhileDictationRuns() {
        val controller = renderDictating(listOf(ComposerShortcut.Camera, ComposerShortcut.Paste), height = 100)
        try {
            composeRule.onAllNodesWithTag("composer.shortcuts").assertCountEquals(0)
            val emoji =
                composeRule
                    .onNodeWithTag(COMPOSER_DICTATION_EMOJI_TAG, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            val editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("the entry stays clear of the input", emoji.right <= editor.left + 1f)
            listOf(R.string.send, R.string.paste_dictation_transcript, R.string.cancel).forEach { label ->
                composeRule.onNodeWithContentDescription(context.getString(label)).assertIsDisplayed()
            }
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.open_emoji_picker))
                .assertIsEnabled()
                .performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithContentDescription(context.getString(R.string.show_keyboard)).assertIsDisplayed()
            assertDictationStillRunning(controller)
            assertEquals(0, cameraCalls)
        } finally {
            controller.cancel()
        }
    }

    /** At 200% system text, nonlinear scaling gives the editor less room than the commands' linear text reserve. */
    @Test
    @Config(fontScale = 2f, qualifiers = "+w464dp")
    fun shortRowEmojiNeverNarrowsTheCommandsAtLargeSystemText() {
        val controller = renderDictating(listOf(ComposerShortcut.Camera), height = 100, style = RowStyle(width = 464))
        try {
            val commands =
                composeRule
                    .onNodeWithTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG)
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertTrue("the widest commands keep their full viewport", commands.width >= 191f)
        } finally {
            controller.cancel()
        }
    }

    /** The short row's Emoji entry sits at the start of a light, left-to-right row. */
    @Test fun shortActiveRowEmojiLight() = captureShortRow("light")

    /** In a dark right-to-left row the Emoji entry moves to the right-hand start, mirrored with the commands. */
    @Test fun shortActiveRowEmojiDarkRtl() = captureShortRow("dark_rtl", dark = true, rtl = true)

    /** At 1.5x text in a landscape-wide row, the Emoji entry still fits beside a readable editor and the commands. */
    @Test
    @Config(qualifiers = "+w640dp")
    fun shortActiveRowEmojiLargeFont() = captureShortRow("large_font", fontScale = 1.5f, width = 640)

    /** A toolbar emoji picked while listening survives Paste beside the transcript, ending the transaction. */
    @Test
    fun emojiPickedMidDictationSurvivesFinalization() {
        val controller = renderDictating(listOf(ComposerShortcut.Emoji))
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.open_emoji_picker)).performClick()
            pickGrinningFace()
            assertEquals("😀", storedDraft.text)

            composeRule
                .onNodeWithContentDescription(context.getString(R.string.paste_dictation_transcript))
                .performClick()
            platform.listener.onResult("hello there")
            composeRule.waitForIdle()

            assertEquals(FINALIZED_DRAFT, storedDraft.text)
            assertEquals(FINALIZED_DRAFT, text.valueState.value.text)
            assertFalse(controller.isOwnedBy(DICTATION_ACCOUNT, DICTATION_CHAT))
        } finally {
            controller.cancel()
        }
    }

    /** A right-side Emoji works during dictation while Camera and the picker's screen exits stay unavailable. */
    @Test
    fun rightPinnedEmojiAddsToTheDraftWhileDictationRuns() {
        val controller =
            renderDictating(
                shortcuts = listOf(ComposerShortcut.Emoji, ComposerShortcut.Camera),
                rightShortcuts = setOf(ComposerShortcut.Emoji),
            )
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.attachment_camera)).assertIsNotEnabled()
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.open_emoji_picker))
                .assertIsEnabled()
                .performClick()
            pickGrinningFace()

            assertEquals("😀", text.valueState.value.text)
            assertDictationStillRunning(controller)
            composeRule.onNodeWithTag(EMOJI_PICKER_BROWSE_SETS_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag(EMOJI_PICKER_SETTINGS_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(0, cameraCalls + leaves)
        } finally {
            controller.cancel()
        }
    }

    /** The Plus menu offers Emoji while dictation runs and leaves out attachments, Dictate and Customize. */
    @Test
    fun plusMenuOffersEmojiButNoAttachmentsWhileDictationRuns() {
        val controller = renderDictating(listOf(ComposerShortcut.More))
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("conversation.attachment.menu").assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.attachment_camera)).assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.composer_customize)).assertDoesNotExist()
            composeRule.onNodeWithTag("conversation.attachment.menu.dictation").assertDoesNotExist()
            composeRule.onNodeWithTag("conversation.attachment.menu.emoji").performClick()
            pickGrinningFace()

            assertEquals("😀", text.valueState.value.text)
            assertDictationStillRunning(controller)
            assertEquals(0, cameraCalls)
        } finally {
            controller.cancel()
        }
    }

    /** With Emoji and Paste both pinned, Plus would offer nothing during dictation, so it stays disabled. */
    @Test
    fun plusIsDisabledDuringDictationWhenItsMenuHasNoDraftEdit() {
        val controller = renderDictating(listOf(ComposerShortcut.More, ComposerShortcut.Emoji, ComposerShortcut.Paste))
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).assertIsNotEnabled()
            composeRule.onNodeWithContentDescription(context.getString(R.string.open_emoji_picker)).assertIsEnabled()
        } finally {
            controller.cancel()
        }
    }

    /** An emoji touch started in the old chat cannot finish in the next chat. */
    @Test
    fun pickerTapCannotEditAfterChatSwitch() = assertRetiredPickerCannotEdit(DICTATION_ACCOUNT to "another-chat")

    /** A change of account also retires the picker when the conversation key is otherwise the same. */
    @Test
    fun pickerTapCannotEditAfterAccountSwitch() = assertRetiredPickerCannotEdit("another-account" to DICTATION_CHAT)

    /** Switches owners during a real touch gesture, then confirms a fresh picker edits the replacement draft. */
    private fun assertRetiredPickerCannotEdit(nextOwner: Pair<String, String>) {
        val controller = renderDictating(listOf(ComposerShortcut.Emoji))
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.open_emoji_picker)).performClick()
            grinningFace().assertIsEnabled().performTouchInput { down(center) }
            composeRule.runOnIdle { owner = nextOwner }
            composeRule.onRoot().performTouchInput { up() }

            composeRule.onNodeWithTag(EMOJI_PICKER_GRID_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(replacementDraft, text.valueState.value)
            assertEquals("", storedDraft.text)

            composeRule.onNodeWithContentDescription(context.getString(R.string.open_emoji_picker)).performClick()
            pickGrinningFace()
            assertEquals("😀Replacement draft", text.valueState.value.text)
            assertEquals("", storedDraft.text)
        } finally {
            controller.cancel()
        }
    }

    /** A selected overflow action still waiting for popup exit cannot open the next account’s picker. */
    @Test
    fun overflowEmojiCannotOpenAfterAccountSwitch() {
        val controller = renderDictating(listOf(ComposerShortcut.More))
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.attach_options)).performClick()
            val action = clickAction(composeRule.onNodeWithTag("conversation.attachment.menu.emoji"))
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnIdle {
                action()
                owner = "another-account" to DICTATION_CHAT
            }
            composeRule.mainClock.autoAdvance = true

            composeRule.onNodeWithTag("conversation.attachment.menu").assertDoesNotExist()
            composeRule.onNodeWithTag(EMOJI_PICKER_GRID_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(replacementDraft, text.valueState.value)
        } finally {
            composeRule.mainClock.autoAdvance = true
            controller.cancel()
        }
    }

    /** Captures an attached action so the test can accept it and switch drafts in the same UI turn. */
    private fun clickAction(node: SemanticsNodeInteraction): () -> Boolean =
        checkNotNull(
            node
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action,
        )

    /** Captures the short active dictation row with its Emoji entry as `composer_dictation_short_emoji_[name]`. */
    private fun captureShortRow(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        width: Int = 420,
    ) {
        val style = RowStyle(dark, if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, fontScale, width)
        val controller = renderDictating(listOf(ComposerShortcut.Camera), height = 100, style = style)
        try {
            composeRule.onNodeWithTag(COMPOSER_DICTATION_EMOJI_TAG, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/composer_dictation_short_emoji_$name.png")
        } finally {
            controller.cancel()
        }
    }

    /** Theme, layout direction, text scale and width in dp that a composer render uses. */
    private data class RowStyle(
        val dark: Boolean = false,
        val direction: LayoutDirection = LayoutDirection.Ltr,
        val fontScale: Float = 1f,
        val width: Int = 420,
        val edit: String? = null,
    )

    /** Renders the composer [height] dp tall in [style] while dictating, re-presenting the draft on completion. */
    private fun renderDictating(
        shortcuts: List<ComposerShortcut>,
        height: Int = 780,
        style: RowStyle = RowStyle(),
        rightShortcuts: Set<ComposerShortcut> = ComposerToolbarSettings().rightShortcuts,
    ): ConversationDictationController {
        saveToolbar(ComposerToolbarSettings(shortcuts, ComposerToolbarLayout.AlwaysExpanded, rightShortcuts))
        val controller = listeningController()
        val appState = emptyAppState()
        composeRule.setContent {
            val (account, chat) = owner
            val dictationOrigin = account == DICTATION_ACCOUNT && chat == DICTATION_CHAT
            val presentation = controller.completionRevision(account, chat)
            val ownerKey = composerDraftOwnerKey(account, chat)
            val initial = if (dictationOrigin) storedDraft else replacementDraft
            text = rememberComposerTextState(ownerKey, initial, presentation)
            CompositionLocalProvider(LocalLayoutDirection provides style.direction) {
                WhiteNoiseTheme(darkTheme = style.dark, fontScale = style.fontScale) {
                    Surface {
                        Box(
                            Modifier.width(style.width.dp).height(height.dp),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            ComposerBar(
                                appState = appState,
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onCaptureFromCamera = { cameraCalls++ },
                                initialDraft = initial,
                                editingMessageId = style.edit?.let { "message" },
                                editingInitialText = style.edit,
                                onDraftChange =
                                    conversationDictationDraftWriter(
                                        controller,
                                        account,
                                        chat,
                                        presentation,
                                    ) { value, changed ->
                                        if (dictationOrigin) {
                                            storedDraft = value
                                            if (changed) storedRevision += 1
                                        }
                                    },
                                draftKey = ownerKey,
                                draftAccountRef = account,
                                draftGroupIdHex = chat,
                                dictationController = controller,
                                dictationAccountRef = account,
                                dictationGroupIdHex = chat,
                                textState = text,
                                recentEmojis = listOf("😀"),
                                onBrowseEmojiSets = { leaves++ },
                                onOpenEmojiSettings = { leaves++ },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return controller
    }

    /** Selects the seeded recent emoji before any matching catalog items. */
    private fun grinningFace(): SemanticsNodeInteraction = composeRule.onAllNodesWithText("😀").onFirst()

    /** Picks the grinning face and lets the draft update. */
    private fun pickGrinningFace() {
        grinningFace().performClick()
        composeRule.waitForIdle()
    }

    /** Asserts that [controller]'s dictation still owns this chat's draft and still needs its completion. */
    private fun assertDictationStillRunning(controller: ConversationDictationController) {
        assertTrue(controller.isOwnedBy(DICTATION_ACCOUNT, DICTATION_CHAT))
        assertTrue(controller.completionControlsRequired)
    }

    /** Checks that mandatory dictation outcomes remain reachable beside the configured toolbar. */
    @Suppress("LongMethod")
    private fun assertActiveControls(
        width: Int,
        height: Int = 600,
    ) {
        saveToolbar(
            ComposerToolbarSettings(
                ComposerShortcut.entries - ComposerShortcut.Dictation,
                ComposerToolbarLayout.AlwaysExpanded,
            ),
        )
        val appState = emptyAppState()
        val controller = listeningController()
        val draft = ComposerTextState(TextFieldValue())
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    Surface {
                        Box(Modifier.width(width.dp).height(height.dp), contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                appState = appState,
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onCaptureFromCamera = {},
                                onPickFromGallery = {},
                                onPickDocument = {},
                                onShareLocation = {},
                                onShareUser = {},
                                onShareContact = {},
                                onCreatePoll = {},
                                dictationController = controller,
                                dictationAccountRef = DICTATION_ACCOUNT,
                                dictationGroupIdHex = DICTATION_CHAT,
                                textState = draft,
                            )
                        }
                    }
                }
            }
            composeRule.mainClock.advanceTimeBy(300)
            val toolbars =
                if (height >= 300) {
                    composeRule.onAllNodesWithTag("composer.shortcuts").fetchSemanticsNodes().map { it.boundsInRoot }
                } else {
                    emptyList()
                }
            val controls =
                composeRule
                    .onNodeWithTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertTrue("completion controls retain a usable viewport", controls.width >= 48f)
            if (height >= 300) {
                assertTrue("physical shortcut groups are present", toolbars.isNotEmpty())
                toolbars.forEach { toolbar ->
                    assertTrue(
                        "each optional group stays clear of mandatory controls",
                        toolbar.right <= controls.left + 1f ||
                            toolbar.left >= controls.right - 1f ||
                            toolbar.bottom <= controls.top + 1f ||
                            toolbar.top >= controls.bottom - 1f,
                    )
                }
            } else {
                val editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
                assertTrue("short active row reserves usable input", editor.width >= 95f)
                assertTrue("input stays clear of completion commands", editor.right <= controls.left + 1f)
            }
            if (height == 100) {
                composeRule.onNodeWithTag(COMPOSER_DICTATION_EMOJI_TAG, useUnmergedTree = true).assertDoesNotExist()
                composeRule.onRoot().captureRoboImage("src/test/snapshots/composer_dictation_short_narrow.png")
            }
            composeRule.mainClock.autoAdvance = true
            listOf(R.string.send, R.string.paste_dictation_transcript, R.string.cancel).forEach { label ->
                val button =
                    composeRule
                        .onNodeWithContentDescription(context.getString(label))
                        .performScrollTo()
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                assertTrue(
                    "each mandatory glyph slot can be fully reached",
                    button.boundsInRoot.width >= 35f && button.boundsInRoot.height >= 47f,
                )
                assertTrue(
                    "each compact command retains a 48dp touch target",
                    button.touchBoundsInRoot.width >= 47f && button.touchBoundsInRoot.height >= 47f,
                )
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
            controller.cancel()
        }
    }

    /** Persists [settings] as the composer toolbar the next render reads. */
    private fun saveToolbar(settings: ComposerToolbarSettings) {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString("composer_toolbar_v1", settings.encode())
            .commit()
    }

    /** A dictation controller, reading and writing the stored draft, whose recognizer listens for this test's chat. */
    private fun listeningController(): ConversationDictationController {
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(storedDraft, storedRevision) },
                writeDraft = { _, _, expected, value ->
                    if (expected != storedRevision) {
                        null
                    } else {
                        storedDraft = value
                        storedRevision += 1
                        storedRevision
                    }
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            )
        assertTrue(controller.requestStart(DICTATION_ACCOUNT, DICTATION_CHAT, storedDraft))
        platform.listener.onReady()
        return controller
    }

    /** A recognizer that grants every precondition and hands this test its listener to deliver results through. */
    private class ListeningPlatform : ConversationDictationPlatform {
        lateinit var listener: ConversationDictationRecognitionListener

        /** Microphone permission is always granted. */
        override fun hasRecordAudioPermission() = true

        /** Recognition is always available. */
        override fun recognitionAvailable() = true

        /** Keeps [listener] for the test and returns a session with no platform side effects. */
        override fun createSession(listener: ConversationDictationRecognitionListener): DictationSession {
            this.listener = listener
            return object : ConversationDictationRecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
        }
    }

    private companion object {
        const val DICTATION_ACCOUNT = "synthetic-account"
        const val DICTATION_CHAT = "synthetic-chat"
        const val FINALIZED_DRAFT = "😀 hello there"
    }
}
