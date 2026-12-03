package dev.ipf.whitenoise.android.ui.conversation.messages

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.SelectionCopyClipboard
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageTextSelectionTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun selectTextActionFollowsMoreActionsAndInvokesItsCallback() {
        var selectTextClicks = 0
        renderActionMenu(canCopyText = true, onSelectText = { selectTextClicks++ })

        composeRule.onNodeWithText(string(R.string.copy)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.more_message_actions)).performClick()
        composeRule.onNodeWithText(string(R.string.select_text)).assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(1, selectTextClicks)
        composeRule.onNodeWithText(string(R.string.copy)).assertDoesNotExist()
    }

    @Test
    fun textActionsAreHiddenWhenTheBubbleHasNoText() {
        renderActionMenu(canCopyText = false, canSelectText = false)

        composeRule.onNodeWithText(string(R.string.select_text)).assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.copy)).assertDoesNotExist()
    }

    @Test
    fun wholeMessageCopyRemainsVisibleWhenRenderedTextCannotBeSelected() {
        renderActionMenu(canCopyText = true, canSelectText = false)

        composeRule.onNodeWithText(string(R.string.select_text)).assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.copy)).assertIsDisplayed()
    }

    @Test
    fun messageActionMenuOffersDeleteOnlyForCancellableOptimisticRows() {
        val optimistic = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = false)
        val acceptedPending = MessageDeleteCapability(canDeleteForMe = false, canDeleteForEveryone = false)
        val deleteCapability = mutableStateOf(optimistic)

        renderActionMenu(canCopyText = false, canDelete = { deleteCapability.value.canDeleteAtAll })
        composeRule.onNodeWithText(string(R.string.delete)).assertIsDisplayed()

        composeRule.runOnIdle { deleteCapability.value = acceptedPending }
        composeRule.onNodeWithText(string(R.string.delete)).assertDoesNotExist()
    }

    @Test
    fun selectionDismissRegionIgnoresBubbleTapAndDismissesChromeTap() {
        var dismissals = 0
        composeRule.setContent {
            var bubbleBounds by remember { mutableStateOf<Rect?>(null) }
            WhiteNoiseTheme {
                Box(
                    modifier =
                        Modifier
                            .size(240.dp)
                            .dismissTextSelectionOnOutsideTap(
                                active = true,
                                selectedBoundsInWindow = bubbleBounds,
                                onDismiss = { dismissals++ },
                            ),
                ) {
                    Box(
                        Modifier
                            .size(80.dp)
                            .align(Alignment.Center)
                            .onGloballyPositioned { bubbleBounds = it.boundsInWindow() }
                            .testTag("selected-bubble"),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("outside-chrome"),
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("selected-bubble").performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(0, dismissals) }

        composeRule.onNodeWithTag("outside-chrome").performTouchInput {
            down(Offset(8f, 8f))
            moveBy(Offset(viewConfiguration.touchSlop + 24f, 0f))
            up()
        }
        composeRule.runOnIdle { assertEquals(0, dismissals) }

        composeRule.onNodeWithTag("outside-chrome").performTouchInput { click(Offset(8f, 8f)) }
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test
    fun selectionClipboardExitsModeAfterTheCopyCompletes() =
        runTest {
            val delegate = RecordingClipboard()
            var copyCompletions = 0
            var confirmations = 0
            var failures = 0
            val copier =
                ClipboardCopier(
                    ApplicationProvider.getApplicationContext(),
                    confirmCopied = { confirmations++ },
                    reportNotCopied = { failures++ },
                )
            val clipboard = SelectionCopyClipboard(delegate, copier, sensitive = true) { copyCompletions++ }
            val selectedText = ClipEntry(ClipData.newPlainText("message selection", "partial text"))

            clipboard.setClipEntry(selectedText)

            assertEquals(selectedText, delegate.clipEntry)
            val extras = selectedText.clipData.description.extras
            assertTrue(extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
            assertEquals(1, copyCompletions)
            assertEquals(1, confirmations)

            clipboard.setClipEntry(null)
            assertEquals(null, delegate.clipEntry)
            assertEquals(1, copyCompletions)
            assertEquals(1, confirmations)

            delegate.refuseWrites = true
            clipboard.setClipEntry(selectedText)
            assertEquals(null, delegate.clipEntry)
            assertEquals(1, copyCompletions)
            assertEquals(1, confirmations)
            assertEquals(1, failures)
        }

    @Test
    fun nearestNonWhitespaceOffsetKeepsThePressedWord() {
        assertEquals(7, nearestNonWhitespaceOffset("hello world", 7))
    }

    @Test
    fun nearestNonWhitespaceOffsetSeedsAtTheClosestWordAcrossWhitespace() {
        assertEquals(8, nearestNonWhitespaceOffset("hello   world", 6))
        assertEquals(8, nearestNonWhitespaceOffset("hello   world", 7))
    }

    @Test
    fun nearestNonWhitespaceOffsetReturnsNullForTextWithoutAWord() {
        assertEquals(null, nearestNonWhitespaceOffset("   \n", 1))
        assertEquals(null, nearestNonWhitespaceOffset("", 0))
    }

    @Test
    fun selectionSeedUsesThePressedWordAcrossMultipleTextNodes() {
        val firstKey = Any()
        val secondKey = Any()
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                Row {
                    CaptureSelectableText(firstKey, "alpha") { layouts[firstKey] = it }
                    Spacer(Modifier.width(12.dp))
                    CaptureSelectableText(secondKey, "beta gamma") { layouts[secondKey] = it }
                }
            }
        }
        composeRule.waitForIdle()

        val second = checkNotNull(layouts[secondKey])
        val gammaBounds = second.layoutResult.getBoundingBox(6)
        val press = second.coordinates.localToWindow(gammaBounds.center)

        assertEquals(TextRange(10, 15), textSelectionSeedRange(layouts.values, press))
    }

    /** Compose's registered text sequence, including unreported leaves, owns the global range. */
    @Test
    fun selectionSeedUsesTheAuthoritativeComposeSelectableOrder() {
        val firstKey = Any()
        val targetKey = Any()
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                Row {
                    CaptureSelectableText(firstKey, "alpha") { layouts[firstKey] = it }
                    Spacer(Modifier.width(12.dp))
                    CaptureSelectableText(targetKey, "beta gamma") { layouts[targetKey] = it }
                }
            }
        }
        composeRule.waitForIdle()

        val target = checkNotNull(layouts[targetKey])
        val press = target.coordinates.localToWindow(target.layoutResult.getBoundingBox(6).center)

        assertEquals(
            TextRange(16, 21),
            textSelectionSeedRange(
                layouts = layouts.values,
                pressInWindow = press,
                selectionOrderedTexts =
                    listOf(
                        AnnotatedString("marker"),
                        AnnotatedString("alpha"),
                        AnnotatedString("beta gamma"),
                    ),
            ),
        )
    }

    /** Identical leaves use registrar identity instead of selecting the first equal value. */
    @Test
    fun selectionSeedDisambiguatesRepeatedSelectableTextByIdentity() {
        val targetKey = Any()
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                CaptureSelectableText(targetKey, "repeat target") { layouts[targetKey] = it }
            }
        }
        composeRule.waitForIdle()

        val target = checkNotNull(layouts[targetKey])
        val targetText = target.layoutResult.layoutInput.text
        val press = target.coordinates.localToWindow(target.layoutResult.getBoundingBox(7).center)

        assertEquals(
            TextRange(20, 26),
            textSelectionSeedRange(
                layouts = layouts.values,
                pressInWindow = press,
                selectionOrderedTexts =
                    listOf(
                        AnnotatedString("repeat target"),
                        targetText,
                    ),
            ),
        )
    }

    @Test
    fun actionMenuPressMapsToGlobalOffsetAcrossTextNodes() {
        val firstKey = Any()
        val secondKey = Any()
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                Row {
                    CaptureSelectableText(firstKey, "First item") { layouts[firstKey] = it }
                    CaptureSelectableText(secondKey, "Second item") { layouts[secondKey] = it }
                }
            }
        }
        composeRule.waitForIdle()

        val second = checkNotNull(layouts[secondKey])
        val press = second.coordinates.localToWindow(second.layoutResult.getBoundingBox(1).center)

        val offset = textOffsetAtWindowPosition(layouts.values, press)
        val visibleText = concatenatedVisibleText(layouts.values)
        assertEquals(
            1,
            speakableSentenceIndexAtVisibleOffset(
                visibleText = visibleText,
                speakableText = "First item. Second item.",
                visibleOffset = offset,
                locale = Locale.US,
            ),
        )
        assertEquals(null, textOffsetAtWindowPosition(layouts.values, null))
        assertEquals(null, textOffsetAtWindowPosition(layouts.values, Offset(-20f, -20f)))
    }

    @Test
    fun selectedTextOffsetRequiresAnUnambiguousMatch() {
        val key = Any()
        val text = "Unique. Repeat. Repeat."
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                CaptureSelectableText(key, text) { layouts[key] = it }
            }
        }
        composeRule.waitForIdle()

        assertEquals(
            0,
            visibleOffsetFromSelection(layouts.values, listOf(AnnotatedString("Unique"))),
        )
        assertEquals(
            null,
            visibleOffsetFromSelection(layouts.values, listOf(AnnotatedString("Repeat"))),
        )
        assertEquals(
            text.lastIndexOf("Repeat"),
            visibleOffsetFromSelection(
                layouts = layouts.values,
                selectedTexts = listOf(AnnotatedString("Repeat")),
                preferredVisibleOffset = text.lastIndexOf("Repeat") + 1,
            ),
        )
    }

    @Test
    fun selectedTextOffsetMapsAcrossRenderedMarkdownLeaves() {
        val introKey = Any()
        val targetKey = Any()
        val continuationKey = Any()
        val layouts = mutableMapOf<Any, SelectableTextLayout>()
        composeRule.setContent {
            WhiteNoiseTheme {
                Row {
                    CaptureSelectableText(introKey, "Intro.") { layouts[introKey] = it }
                    Spacer(Modifier.width(12.dp))
                    CaptureSelectableText(targetKey, "Target starts") { layouts[targetKey] = it }
                    Spacer(Modifier.width(12.dp))
                    CaptureSelectableText(continuationKey, "continues") { layouts[continuationKey] = it }
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(
            "Intro. ".length,
            visibleOffsetFromSelection(
                layouts = layouts.values,
                selectedTexts =
                    listOf(
                        AnnotatedString("Target"),
                        AnnotatedString("continues"),
                    ),
            ),
        )
    }

    @Test
    fun selectionLayoutReportsDuringScrollDoNotRecompose() {
        val registry = SelectableTextLayoutRegistry()
        lateinit var scrollState: ScrollState
        var compositions = 0

        composeRule.setContent {
            scrollState = rememberScrollState()
            // Mirror MessageBubble's synchronous gesture-time snapshot read.
            // The registry is deliberately not snapshot state, so later layout
            // reports must not invalidate this composition.
            registry.snapshot()
            SideEffect { compositions++ }
            WhiteNoiseTheme {
                Column(
                    Modifier
                        .height(64.dp)
                        .verticalScroll(scrollState),
                ) {
                    Spacer(Modifier.height(32.dp))
                    CaptureSelectableText("message", "alpha beta") {
                        registry.update(it.key, it.layoutResult, it.coordinates)
                    }
                    Spacer(Modifier.height(160.dp))
                }
            }
        }
        composeRule.waitForIdle()

        val initialCompositions = compositions
        val initialTop =
            registry
                .snapshot()
                .single()
                .coordinates
                .boundsInWindow()
                .top
        composeRule.runOnIdle { scrollState.dispatchRawDelta(24f) }
        composeRule.waitForIdle()
        val scrolledTop =
            registry
                .snapshot()
                .single()
                .coordinates
                .boundsInWindow()
                .top

        assertTrue("the layout reporter must observe the programmatic scroll", scrolledTop < initialTop)
        assertEquals("ordinary scrolling must not recompose the message", initialCompositions, compositions)
    }

    @Composable
    private fun CaptureSelectableText(
        key: Any,
        text: String,
        onCaptured: (SelectableTextLayout) -> Unit,
    ) {
        val tracker = remember { SelectableTextLayoutTracker() }

        fun reportIfReady() {
            val layoutResult = tracker.layoutResult ?: return
            val coordinates = tracker.coordinates ?: return
            onCaptured(SelectableTextLayout(key, layoutResult, coordinates))
        }

        Text(
            text = text,
            modifier =
                Modifier.onGloballyPositioned {
                    tracker.coordinates = it
                    reportIfReady()
                },
            onTextLayout = {
                tracker.layoutResult = it
                reportIfReady()
            },
        )
    }

    private fun renderActionMenu(
        canCopyText: Boolean,
        canSelectText: Boolean = canCopyText,
        canDelete: () -> Boolean = { false },
        onSelectText: () -> Unit = {},
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                MessageActionMenu(
                    expanded = true,
                    anchorBoundsInWindow = null,
                    anchorWindowYPx = 0f,
                    canReply = false,
                    canReact = false,
                    canDelete = canDelete(),
                    canEdit = false,
                    canForward = false,
                    canSelect = false,
                    canCopyText = canCopyText,
                    canSpeak = false,
                    canSelectText = canSelectText,
                    canSave = false,
                    quickReactionEmojis = emptyList(),
                    onDismissRequest = {},
                    onReact = {},
                    onOpenEmojiPicker = {},
                    onReply = {},
                    onEdit = {},
                    onForward = {},
                    onSelect = {},
                    onSelectText = onSelectText,
                    onCopyText = {},
                    onSpeak = {},
                    onSave = {},
                    onInfo = {},
                    onDelete = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(resId)

    private class RecordingClipboard : Clipboard {
        var clipEntry: ClipEntry? = null
        var refuseWrites = false

        override suspend fun getClipEntry(): ClipEntry? = clipEntry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            if (refuseWrites) throw SecurityException("Clipboard write refused")
            this.clipEntry = clipEntry
        }
    }
}
