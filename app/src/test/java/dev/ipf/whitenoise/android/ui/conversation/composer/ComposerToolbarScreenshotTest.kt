package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ComposerVoicePlacement
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerToolbarScreenshotTest : ShotsComposeTest() {
    @Test fun defaultLight() = capture("default_light", ComposerToolbarSettings())

    @Test fun denseLeftSingleLineLive() = capture("dense_left_single_line_live", denseLeft)

    @Test fun denseLeftSingleLineShortHeight() = capture("dense_left_single_line_short_height", denseLeft, height = 180)

    @Test fun denseLeftVoiceSingleLineLive() = capture("dense_left_voice_single_line_live", denseLeftVoice)

    /** A left voice launcher keeps its slot when a draft turns the trailing action into Send. */
    @Test fun denseLeftVoiceSingleLineDraft() {
        capture("dense_left_voice_single_line_draft", denseLeftVoice, draft = "A draft")
    }

    @Test fun denseRightVoiceTyping() = capture("dense_right_voice_typing", rightVoice, probeVoice = true)

    /** A right voice launcher keeps its physical side while typing in a right-to-left layout. */
    @Test fun denseRightVoiceTypingRtl() {
        capture("dense_right_voice_typing_rtl", rightVoice, rtl = true, probeVoice = true)
    }

    @Test fun defaultDark() = capture("default_dark", ComposerToolbarSettings(), dark = true)

    @Test fun defaultAmoled() = capture("default_amoled", ComposerToolbarSettings(), dark = true, amoled = true)

    @Test fun expandedLight() = capture("expanded_light", custom)

    @Test fun expandedDark() = capture("expanded_dark", custom, dark = true)

    @Test fun expandedAmoled() = capture("expanded_amoled", custom, dark = true, amoled = true)

    @Test fun wrappedRtlLargeFont() {
        capture(
            "wrapped_rtl_large",
            ComposerToolbarSettings(
                ComposerShortcut.entries,
                ComposerToolbarLayout.AlwaysExpanded,
                rightShortcuts =
                    setOf(
                        ComposerShortcut.Emoji,
                        ComposerShortcut.Paste,
                        ComposerShortcut.Dictation,
                        ComposerShortcut.VoiceNote,
                    ),
            ),
            dark = true,
            amoled = true,
            rtl = true,
            large = true,
        )
        assertWrappedRowsUseCompactPitch()
    }

    @Test fun editorLight() = capture("editor_light", custom, editor = true)

    @Test fun editorDark() = capture("editor_dark", custom, dark = true, editor = true)

    @Test fun editorAmoled() = capture("editor_amoled", custom, dark = true, amoled = true, editor = true)

    @Test fun editorCompactVoiceAtDoubleFont() =
        capture(
            "editor_compact_voice_double_font",
            ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.VoiceNote)),
            dark = true,
            amoled = true,
            editor = true,
            fontScale = 2f,
        )

    /** The voice placement row stays on one line at an enlarged font, ending at a visible Reset button. */
    @Test fun editorVoiceRowAndResetAtLargeFont() =
        capture(
            "editor_voice_reset_large_font",
            custom,
            dark = true,
            amoled = true,
            editor = true,
            fontScale = 1.3f,
            scrollToReset = true,
        )

    /** A switched-off voice row keeps its label and checkbox but hides its placement choices. */
    @Test fun editorVoiceOff() {
        capture("editor_voice_off", custom.copy(voiceEnabled = false), dark = true, amoled = true, editor = true)
        composeRule
            .onNodeWithTag("composer.customize.label.${ComposerShortcut.VoiceNote.id}")
            .performScrollTo()
            .assertIsOff()
        ComposerVoicePlacement.entries.forEach { placement ->
            composeRule.onNodeWithTag("composer.customize.voice.${placement.name.lowercase()}").assertDoesNotExist()
        }
    }

    @Test fun editorNarrowOverflowAtDoubleFont() =
        capture(
            "editor_narrow_overflow_double_font",
            ComposerToolbarSettings(ComposerShortcut.entries, ComposerToolbarLayout.AlwaysExpanded),
            dark = true,
            amoled = true,
            editor = true,
            fontScale = 2f,
            width = 240,
        )

    @Test fun shortHeightWrappedActions() =
        capture(
            "short_height_wrapped",
            ComposerToolbarSettings(
                ComposerShortcut.entries,
                ComposerToolbarLayout.AlwaysExpanded,
                rightShortcuts =
                    setOf(
                        ComposerShortcut.Emoji,
                        ComposerShortcut.Paste,
                        ComposerShortcut.Dictation,
                        ComposerShortcut.VoiceNote,
                    ),
            ),
            dark = true,
            amoled = true,
            large = true,
            height = 180,
        )

    @Suppress("LongMethod", "LongParameterList") // One production render fixture varies only visible case inputs.
    private fun capture(
        name: String,
        settings: ComposerToolbarSettings,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        large: Boolean = false,
        editor: Boolean = false,
        height: Int = if (editor) 700 else 360,
        fontScale: Float = if (large) 1.5f else 1f,
        width: Int = 360,
        draft: String = "",
        probeVoice: Boolean = false,
        scrollToReset: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString("composer_toolbar_v1", settings.encode())
            .commit()
        val voiceController =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                onPermissionRequest = { true },
                onRecordingComplete = { _, _ -> },
                onError = {},
            )
        val appState = emptyAppState()
        val textState = ComposerTextState(TextFieldValue(draft))
        val editState = ComposerToolbarEditState(settings)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                Surface {
                    Box(
                        Modifier.width(width.dp).height(height.dp).testTag("toolbar.snapshot"),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        if (editor) {
                            ComposerToolbarEditor(editState, false, { _, complete -> complete(false) }, {})
                        } else {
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
                                textState = textState,
                                voiceRecordingController = voiceController.takeIf { name.startsWith("dense") },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val beforeTyping =
            if (probeVoice) {
                settings.shortcuts.associateWith { shortcut ->
                    composeRule.onNodeWithTag("composer.shortcut.${shortcut.id}").fetchSemanticsNode().boundsInRoot
                }
            } else {
                emptyMap()
            }

        fun assertShortcutPositions(stage: String) {
            beforeTyping.forEach { (shortcut, before) ->
                val after =
                    composeRule.onNodeWithTag("composer.shortcut.${shortcut.id}").fetchSemanticsNode().boundsInRoot
                assertEquals("$name $stage ${shortcut.id} x", before.center.x, after.center.x, 1f)
                assertEquals("$name $stage ${shortcut.id} y", before.center.y, after.center.y, 1f)
            }
        }
        if (probeVoice) {
            composeRule.onNode(hasSetTextAction()).performTextReplacement("A draft")
            composeRule.waitForIdle()
            assertShortcutPositions("typed")
        }
        if (editor) assertEditorPreview(settings, height, width, fontScale)
        if (scrollToReset) assertVoiceRowFitsAndResetVisible(width)
        assertDenseToolbarGeometry(name, settings, editor)
        composeRule.onNodeWithTag("toolbar.snapshot").captureRoboImage("src/test/snapshots/composer_toolbar_$name.png")
        if (probeVoice) {
            composeRule.onNode(hasSetTextAction()).performTextReplacement("")
            composeRule.waitForIdle()
            assertShortcutPositions("cleared")
            composeRule.onNodeWithTag("composer.voice.launcher").assertIsDisplayed()
        }
    }

    private fun assertDenseToolbarGeometry(
        name: String,
        settings: ComposerToolbarSettings,
        editor: Boolean,
    ) {
        if (!name.startsWith("dense")) return
        val ancestor =
            if (editor) {
                hasAnyAncestor(hasTestTag("composer.toolbar.preview"))
            } else {
                hasAnyAncestor(hasTestTag("toolbar.snapshot"))
            }
        val surface =
            composeRule
                .onNode(hasTestTag(COMPOSER_PILL_SURFACE_TAG) and ancestor)
                .fetchSemanticsNode()
                .boundsInRoot
        val scrollToAction = name.endsWith("_short_height")
        val centers =
            settings.normalized().shortcuts.map { shortcut ->
                val node = composeRule.onNode(hasTestTag("composer.shortcut.${shortcut.id}") and ancestor)
                if (scrollToAction) node.performScrollTo().assertIsDisplayed()
                val bounds = node.fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "$name ${shortcut.id} center outside $surface: $bounds",
                    bounds.center.x >= surface.left && bounds.center.x <= surface.right,
                )
                shortcut.id to bounds.center
            }
        if (scrollToAction) {
            val first = settings.normalized().shortcuts.first()
            composeRule.onNode(hasTestTag("composer.shortcut.${first.id}") and ancestor).performScrollTo()
        }
        println("Dense toolbar actual centers $name surface=$surface slots=$centers")
    }

    @Test fun denseSixLeftVoiceLive() = capture("dense_six_left_voice_live", denseVoice(6))

    /** Seven actions across both sides tighten spacing to stay cleanly on a single bottom row. */
    @Test fun denseSevenBothSidesSingleRowLight() =
        capture(
            "dense_seven_both_sides_single_row_light",
            ComposerToolbarSettings(
                listOf(
                    ComposerShortcut.More,
                    ComposerShortcut.Camera,
                    ComposerShortcut.Gallery,
                    ComposerShortcut.Files,
                    ComposerShortcut.Emoji,
                    ComposerShortcut.Paste,
                    ComposerShortcut.VoiceNote,
                ),
                rightShortcuts = setOf(ComposerShortcut.Emoji, ComposerShortcut.Paste, ComposerShortcut.VoiceNote),
            ),
        )

    /** Nine actions genuinely overflow: primary actions remain anchored on the bottom row beside Send. */
    @Test fun denseNineOverflowBottomAnchoredDark() =
        capture(
            "dense_nine_overflow_bottom_anchored_dark",
            ComposerToolbarSettings(
                listOf(
                    ComposerShortcut.More,
                    ComposerShortcut.Camera,
                    ComposerShortcut.Gallery,
                    ComposerShortcut.Files,
                    ComposerShortcut.Location,
                    ComposerShortcut.Person,
                    ComposerShortcut.Contact,
                    ComposerShortcut.Emoji,
                    ComposerShortcut.Paste,
                ),
                ComposerToolbarLayout.AlwaysExpanded,
                rightShortcuts = setOf(ComposerShortcut.Emoji, ComposerShortcut.Paste),
            ),
            dark = true,
            amoled = true,
        )

    /** Builds a dense left-side toolbar of [count] shortcuts that includes the voice launcher. */
    private fun denseVoice(count: Int) =
        ComposerToolbarSettings(
            listOf(
                ComposerShortcut.More,
                ComposerShortcut.Camera,
                ComposerShortcut.Gallery,
                ComposerShortcut.VoiceNote,
                ComposerShortcut.Files,
                ComposerShortcut.Location,
            ).take(count),
            rightShortcuts = emptySet(),
        )

    private val rightVoice =
        ComposerToolbarSettings(
            listOf(ComposerShortcut.More, ComposerShortcut.VoiceNote),
            rightShortcuts = setOf(ComposerShortcut.VoiceNote),
        )

    private val denseLeft =
        ComposerToolbarSettings(
            listOf(ComposerShortcut.More, ComposerShortcut.Camera, ComposerShortcut.Gallery, ComposerShortcut.Files),
            rightShortcuts = emptySet(),
        )

    private val denseLeftVoice =
        ComposerToolbarSettings(
            listOf(
                ComposerShortcut.More,
                ComposerShortcut.Camera,
                ComposerShortcut.Gallery,
                ComposerShortcut.VoiceNote,
            ),
            rightShortcuts = emptySet(),
        )

    private val custom =
        ComposerToolbarSettings(
            listOf(
                ComposerShortcut.Camera,
                ComposerShortcut.Gallery,
                ComposerShortcut.More,
                ComposerShortcut.Emoji,
            ),
            ComposerToolbarLayout.AlwaysExpanded,
            rightShortcuts =
                setOf(
                    ComposerShortcut.Emoji,
                    ComposerShortcut.Paste,
                    ComposerShortcut.Dictation,
                    ComposerShortcut.VoiceNote,
                ),
        )

    /** Send keeps its place in every placement, including a pinned voice slot. */
    private fun assertPreviewSendOnShortcutRow(
        settings: ComposerToolbarSettings,
        previewAncestor: SemanticsMatcher,
        firstBounds: Rect,
        surface: Rect,
    ) {
        val primary =
            composeRule
                .onNodeWithTag("composer.toolbar.preview.primary")
                .fetchSemanticsNode()
                .boundsInRoot
        // A wrapped toolbar keeps Send on one of its shortcut rows.
        val rowCenters =
            settings
                .normalized()
                .shortcuts
                .mapNotNull { shortcut ->
                    composeRule
                        .onAllNodes(hasTestTag("composer.shortcut.${shortcut.id}") and previewAncestor)
                        .fetchSemanticsNodes()
                        .firstOrNull()
                        ?.boundsInRoot
                        ?.center
                        ?.y
                }
        assertTrue(rowCenters.any { kotlin.math.abs(it - primary.center.y) <= 1f })
        if (rowCenters.all { kotlin.math.abs(it - firstBounds.center.y) <= 1f }) {
            assertEquals(firstBounds.center.y, primary.center.y, 1f)
        }
        assertTrue(primary.top >= surface.top && primary.bottom <= surface.bottom)
    }

    /** Wrapped icon rows advance by the compact 36dp pitch instead of a full 48dp target. */
    private fun assertWrappedRowsUseCompactPitch() {
        val tops =
            composeRule
                .onAllNodes(
                    SemanticsMatcher("shortcut slot") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("composer.shortcut.") == true
                    },
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
                .map { it.boundsInRoot.top }
                .distinctBy { Math.round(it) }
                .sorted()
        assertTrue("expected wrapped rows: $tops", tops.size >= 2)
        val pitch = ComposerShortcutPitch.value * composeRule.density.density
        tops.zipWithNext { upper, lower -> assertEquals(pitch, lower - upper, 1f) }
    }

    private fun assertVoiceRowFitsAndResetVisible(width: Int) {
        val row =
            composeRule
                .onNodeWithTag("composer.customize.label.${ComposerShortcut.VoiceNote.id}")
                .performScrollTo()
                .fetchSemanticsNode()
                .boundsInRoot
        // Every placement sits beside the label on a single line, fully inside the row.
        ComposerVoicePlacement.entries.forEach { placement ->
            val choice =
                composeRule
                    .onNodeWithTag("composer.customize.voice.${placement.name.lowercase()}")
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertTrue(choice.top >= row.top && choice.bottom <= row.bottom)
            assertTrue(choice.right <= width * composeRule.density.density)
        }
        composeRule.onNodeWithTag("composer.customize.reset").performScrollTo().assertIsDisplayed()
    }

    private fun assertEditorPreview(
        settings: ComposerToolbarSettings,
        height: Int,
        width: Int,
        fontScale: Float,
    ) {
        // The real preview must reserve its controls, not merely paint an empty 48dp outline.
        val previewAncestor = hasAnyAncestor(hasTestTag("composer.toolbar.preview"))
        val attachments =
            setOf(
                ComposerShortcut.Camera,
                ComposerShortcut.Gallery,
                ComposerShortcut.Files,
                ComposerShortcut.Location,
                ComposerShortcut.Person,
                ComposerShortcut.Contact,
                ComposerShortcut.Poll,
            )
        val firstShortcut =
            settings.normalized().shortcuts.first {
                it != ComposerShortcut.More || (attachments - settings.shortcuts.toSet()).isNotEmpty()
            }
        val first = composeRule.onNode(hasTestTag("composer.shortcut.${firstShortcut.id}") and previewAncestor)
        if (height < 300) first.performScrollTo()
        first.assertIsDisplayed()
        val surface =
            composeRule
                .onNode(hasTestTag(COMPOSER_PILL_SURFACE_TAG) and previewAncestor)
                .fetchSemanticsNode()
                .boundsInRoot
        val firstBounds = first.fetchSemanticsNode().boundsInRoot
        assertTrue(firstBounds.top >= surface.top && firstBounds.bottom <= surface.bottom)
        assertPreviewSendOnShortcutRow(settings, previewAncestor, firstBounds, surface)
        if (width == 240) {
            // The inert preview still lets the last configured row scroll into view.
            composeRule
                .onNode(hasTestTag("composer.shortcut.poll") and previewAncestor)
                .performScrollTo()
                .assertIsDisplayed()
        }
        if (fontScale >= 2f) {
            val choiceBounds = composeRule.onNodeWithText("Always expanded").getUnclippedBoundsInRoot()
            val minimumChoiceWidth = minOf(96.dp * fontScale, (width - 24 - 32).dp)
            assertTrue(choiceBounds.right - choiceBounds.left >= minimumChoiceWidth)
            val selectedLabel =
                composeRule.onNodeWithTag(
                    "composer.customize.name.${firstShortcut.id}",
                    useUnmergedTree = true,
                )
            val labelBounds = selectedLabel.getUnclippedBoundsInRoot()
            val minimumLabelWidth = minOf(96.dp * fontScale, (width - 24 - 24 - 48 - 16).dp)
            assertTrue(labelBounds.right - labelBounds.left >= minimumLabelWidth)
        }
    }
}
