package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.installedEmojiFixture
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Typing a character recomposes the configured composer once, not again for its own layout write-backs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerKeystrokeRecompositionTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var text: ComposerTextState

    /** Ensures no composition tracer outlives a test. */
    @After
    @OptIn(InternalComposeTracingApi::class)
    fun clearTracer() {
        Composer.setTracer(null)
    }

    /** Checks that a character typed on the same line recomposes the pill once and each toolbar slot at most once. */
    @Test
    fun sameLineCharacterRecomposesThePillAndToolbarOnce() {
        render()
        val field = composeRule.onNode(hasSetTextAction())
        field.performClick()
        field.performTextInput("Hello")
        composeRule.waitForIdle()

        val counts = mutableMapOf<String, Int>()
        countComposableRuns(counts) {
            repeat(TYPED_CHARACTERS) {
                field.performTextInput("a")
                composeRule.waitForIdle()
            }
        }

        assertEquals("Same-line typing must not restart ComposerBar: $counts", 0, counts.getOrDefault("ComposerBar", 0))
        assertEquals("Hello" + "a".repeat(TYPED_CHARACTERS), text.valueState.value.text)
        val pillRuns = counts.getOrDefault("ComposerPill", 0)
        assertEquals("ComposerPill must recompose once per character: $counts", TYPED_CHARACTERS, pillRuns)
        val actionRuns = counts.getOrDefault("ComposerConfiguredAction", 0)
        assertTrue(
            "Each toolbar slot recomposes at most once per character: $counts",
            actionRuns <= TYPED_CHARACTERS * TOOLBAR_SLOTS,
        )
    }

    /** Moves the caret on the production input and checks that the bar and send slot stay idle. */
    @Test
    fun caretMoveOnlyRestartsDraftContent() {
        render()
        val field = composeRule.onNode(hasSetTextAction())
        field.performClick()
        field.performTextInput("Hello")
        composeRule.waitForIdle()

        val counts = mutableMapOf<String, Int>()
        val selection = TextRange(2)
        countComposableRuns(counts) {
            field.performTextInputSelection(selection)
            composeRule.waitForIdle()
        }

        assertEquals(selection, text.valueState.value.selection)
        assertTrue(
            "The editor must render the new selection: $counts",
            counts.getOrDefault("ComposerDraftEditor", 0) > 0,
        )
        assertEquals("Caret movement must leave ComposerBar idle: $counts", 0, counts.getOrDefault("ComposerBar", 0))
        assertEquals("Caret movement must leave Send idle: $counts", 0, counts.getOrDefault("ComposerSendSlot", 0))
    }

    /** Height changes refresh the transition layout; a caret move with the same height leaves it idle. */
    @Test
    fun transitionLayoutObservesOnlyTheResolvedHeight() {
        val field = mutableStateOf(TextFieldValue("Hello", selection = TextRange(5)))
        val layouts = mutableListOf<Float>()
        composeRule.setContent {
            val targetHeight =
                rememberComposerTransitionHeight(active = true) {
                    field.value.text.length
                        .toFloat()
                }
            SideEffect { layouts += targetHeight }
        }

        composeRule.runOnIdle {
            assertEquals(listOf(5f), layouts)
            field.value = field.value.copy(selection = TextRange(2))
        }
        composeRule.runOnIdle {
            assertEquals(listOf(5f), layouts)
            field.value = TextFieldValue("New draft", selection = TextRange(3))
        }
        composeRule.runOnIdle { assertEquals(listOf(5f, 9f), layouts) }
    }

    /** The picker deletes a rendered emoji even when each new artwork request is still pending. */
    @Test
    fun pickerBackspaceUsesArtworkAlreadyDrawnByTheEditor() {
        val code = ":party_parrot:"
        val art = EmojiArt.Decoded(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap())
        var requests = 0
        val installed =
            InstalledEmojiPicker(mapOf(code to installedEmojiFixture("party_parrot", "party"))) {
                if (++requests == 1) art else awaitCancellation()
            }
        render(
            initial = TextFieldValue(code, selection = TextRange(code.length)),
            emoji = CustomEmojiSet(emptyList(), installed = installed),
        )
        val field = composeRule.onNode(hasSetTextAction())
        composeRule.waitUntil(5_000) {
            field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == COMPOSER_EMOJI_SLOT
        }

        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.open_emoji_picker))
            .onFirst()
            .performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.emoji_backspace)).performClick()

        composeRule.runOnIdle { assertEquals("", text.valueState.value.text) }
    }

    /** Checks that the automatic composer still grows for a second and a third line. */
    @Test
    fun newLinesStillGrowTheAutomaticComposer() {
        render()
        val field = composeRule.onNode(hasSetTextAction())
        field.performClick()
        field.performTextInput("first")
        composeRule.waitForIdle()
        val oneLine = composerHeight()

        field.performTextInput("\nsecond")
        composeRule.waitForIdle()
        val twoLines = composerHeight()
        field.performTextInput("\nthird")
        composeRule.waitForIdle()
        val threeLines = composerHeight()

        assertTrue("a second line must grow the composer ($oneLine -> $twoLines)", twoLines > oneLine)
        assertTrue("a third line must grow the composer ($twoLines -> $threeLines)", threeLines > twoLines)
    }

    /** Returns the composer's rendered height in pixels. */
    private fun composerHeight(): Float =
        composeRule
            .onNodeWithTag(COMPOSER_TAG)
            .fetchSemanticsNode()
            .boundsInRoot.height

    /** Renders a ComposerBar with a three-shortcut toolbar and a fresh text state. */
    private fun render(
        initial: TextFieldValue = TextFieldValue(),
        emoji: CustomEmojiSet = CustomEmojiSet.Empty,
    ) {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString(
                "composer_toolbar_v1",
                ComposerToolbarSettings(
                    listOf(ComposerShortcut.More, ComposerShortcut.Camera, ComposerShortcut.Emoji),
                ).encode(),
            ).commit()
        val appState = emptyAppState()
        text = ComposerTextState(initial)
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides emoji) {
                WhiteNoiseTheme {
                    Surface {
                        Box(Modifier.width(360.dp).height(600.dp), contentAlignment = Alignment.BottomCenter) {
                            ComposerBar(
                                appState = appState,
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onCaptureFromCamera = {},
                                onPickFromGallery = {},
                                textState = text,
                                modifier = Modifier.testTag(COMPOSER_TAG),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Counts composable runs by simple name while [block] executes. */
    @OptIn(InternalComposeTracingApi::class)
    private fun countComposableRuns(
        counts: MutableMap<String, Int>,
        block: () -> Unit,
    ) {
        Composer.setTracer(
            object : CompositionTracer {
                /** Traces all composable executions while installed. */
                override fun isTraceInProgress() = true

                /** Counts each composable run by its simple name. */
                override fun traceEventStart(
                    key: Int,
                    dirty1: Int,
                    dirty2: Int,
                    info: String,
                ) {
                    val simpleName = info.substringBefore(" (").substringAfterLast('.')
                    counts[simpleName] = counts.getOrDefault(simpleName, 0) + 1
                }

                /** Scope exits need no bookkeeping. */
                override fun traceEventEnd() = Unit
            },
        )
        try {
            block()
        } finally {
            Composer.setTracer(null)
        }
    }

    private companion object {
        const val COMPOSER_TAG = "composer.keystroke"
        const val TYPED_CHARACTERS = 5
        const val TOOLBAR_SLOTS = 3
    }
}
