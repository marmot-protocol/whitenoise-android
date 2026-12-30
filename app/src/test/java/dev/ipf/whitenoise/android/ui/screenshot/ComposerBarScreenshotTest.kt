package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.TimelineReplyDisplay
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.RecordingStripLeading
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pixel baseline for the composer bar leaf in its idle (empty) and drafted
 * states. App state and the voice controller stay null, so only the pure
 * input surface is pinned.
 */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ComposerBarScreenshotTest : ShotsComposeTest() {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test fun composerPasteNarrowLargeAmoledRtl() {
        render(
            darkTheme = true,
            amoled = true,
            draft = "",
            width = 280,
            fontScale = 1.6f,
            rtl = true,
            attachmentsEnabled = true,
        )
        composeRule.onNodeWithTag("composer.paste").assertIsDisplayed()
    }

    @Test fun composerBarIdleLight() = captureRendered("composer_bar_idle_light.png", darkTheme = false)

    @Test fun composerBarIdleDark() = captureRendered("composer_bar_idle_dark.png", darkTheme = true)

    @Test fun composerBarIdleAmoled() = captureRendered("composer_bar_idle_amoled.png", darkTheme = true, amoled = true)

    /** Records the unchanged short draft height and action row in the default theme. */
    @Test fun composerBarDraftLight() {
        captureRendered("composer_bar_draft_light.png", darkTheme = false, draft = "Draft message text")
    }

    @Test fun composerBarLongDraftLight() {
        renderLongComposer(darkTheme = false)
        capture("composer_bar_long_draft_light.png", LONG_TAG)
    }

    /** Records the end caret after automatic growth and internal scrolling. */
    @Test fun composerBarLongDraftEndSelectionLight() {
        renderLongComposer(darkTheme = false, selectionAtEnd = true)
        capture("composer_bar_long_draft_end_selection_light.png", LONG_TAG)
    }

    /** Larger RTL text still leaves the editor and send controls inside the safe viewport. */
    @Test fun composerBarAutomaticLongDraftLargeRtl() {
        renderLongComposer(darkTheme = true, largeRtl = true, selectionAtEnd = true)
        capture("composer_bar_auto_long_draft_large_rtl.png", LONG_TAG)
    }

    /** Captures the first and settled frames after one long bulk replacement. */
    @Test fun composerBulkPasteFirstNextAndSettledFrames() {
        renderBulkPasteComposer()
        val field = composeRule.onNode(hasSetTextAction())
        val root = composeRule.onNodeWithTag(BULK_PASTE_TAG)
        val replacement = (1..18).joinToString("\n") { line -> "Bulk paste caret frame $line stays visible." }
        field.performClick()
        composeRule.mainClock.autoAdvance = false
        try {
            field.performTextReplacement(replacement)
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnIdle { }
            root.captureRoboImage("src/test/snapshots/composer_bulk_paste_first_frame.png")
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnIdle { }
            repeat(30) { composeRule.mainClock.advanceTimeByFrame() }
            composeRule.runOnIdle { }
            root.captureRoboImage("src/test/snapshots/composer_bulk_paste_settled.png")
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** The accessible resize action expands a long dark composer to full screen at large font in RTL. */
    @Test fun composerBarFullScreenLargeRtl() {
        renderLongComposer(darkTheme = true, largeRtl = true)
        val action =
            composeRule
                .onNodeWithContentDescription(app.getString(R.string.composer_resize))
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single()
        composeRule.runOnUiThread { check(action.action()) }
        composeRule.waitForIdle()
        capture("composer_bar_full_screen_large_rtl.png", LONG_TAG)
    }

    /** Captures the app-owned listening controls in the compact large-font composer. */
    @Test fun composerDictationListeningCompactLargeFont() =
        captureRendered(
            "composer_dictation_listening_compact_large_font.png",
            darkTheme = false,
            draft = "Draft message text",
            width = 320,
            fontScale = 1.6f,
            dictationPreview = DictationPreview.Listening,
        )

    /** Captures explicit Paste processing in the compact large-font RTL composer. */
    @Test fun composerDictationProcessingCompactLargeFontRtl() =
        captureRendered(
            "composer_dictation_processing_compact_large_font_rtl.png",
            darkTheme = true,
            draft = "Draft message text",
            width = 320,
            fontScale = 1.6f,
            rtl = true,
            dictationPreview = DictationPreview.Processing,
        )

    /** Captures idle dictation availability alongside an active reply preview. */
    @Test fun composerDictationIdleWithReplyCompactLargeFont() =
        captureRendered(
            "composer_dictation_idle_reply_compact_large_font.png",
            darkTheme = false,
            draft = "Reply draft",
            width = 320,
            fontScale = 1.6f,
            dictationPreview = DictationPreview.Idle,
            showReply = true,
        )

    @Test fun composerDictationAvailabilityKeepsEmojiStableCompactLight() =
        captureRendered(
            "composer_dictation_idle_compact_light.png",
            darkTheme = false,
            draft = "Draft message text",
            width = 320,
            dictationPreview = DictationPreview.Idle,
        )

    @Test fun composerLineThresholdIsStableAtLargeFontInRtl() =
        captureRendered(
            "composer_line_threshold_large_font_rtl.png",
            darkTheme = false,
            draft = "#938 close as done, win obtained",
            width = 300,
            fontScale = 1.45f,
            rtl = true,
            dictationPreview = DictationPreview.Idle,
            attachmentsEnabled = true,
        )

    /** Editing an existing message keeps dictation available beside the edit controls. */
    @Test fun composerDictationEditConstraintCompactRtl() =
        captureRendered(
            "composer_dictation_edit_compact_rtl.png",
            darkTheme = true,
            draft = "Preserved draft",
            width = 320,
            rtl = true,
            dictationPreview = DictationPreview.Idle,
            showEdit = true,
        )

    @Test fun composerDictationIsVisuallyDistinctFromVoiceNoteOnBlankDraft() =
        withVoiceRecording { voiceRecording ->
            render(
                darkTheme = false,
                draft = "",
                width = 320,
                dictationPreview = DictationPreview.Idle,
                voiceRecordingController = voiceRecording,
            )
            composeRule.onNodeWithContentDescription(app.getString(R.string.dictate_text)).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(app.getString(R.string.voice_message_record)).assertIsDisplayed()
            capture("composer_dictation_and_voice_note_idle_compact.png")
        }

    @Test fun voiceRecordingStripUnlockedLight() =
        withVoiceRecording { voiceRecording ->
            composeRule.mainClock.autoAdvance = false
            composeRule.setThemedSurface(modifier = Modifier.width(320.dp).testTag(RECORDING_STRIP_TAG)) {
                RecordingStripLeading(controller = voiceRecording)
            }
            composeRule.mainClock.advanceTimeBy(350L)
            capture("composer_voice_recording_strip_unlocked_light.png", RECORDING_STRIP_TAG)
        }

    /** A reply to our other device's received record shows the same author label as a local send. */
    @Test fun replyToLinkedDeviceShowsYou() {
        render(darkTheme = false, draft = "", showReply = true, ownerAccountIdHex = "ALICE")
        composeRule.onNodeWithText(app.getString(R.string.reply_you)).assertIsDisplayed()
        capture("composer_reply_other_own_device.png")
    }

    /** Verifies another chat's app-owned controls are not duplicated in this composer. */
    @Test fun composerDefersOtherChatDictationControlToTheAppRoot() {
        render(
            darkTheme = false,
            draft = "Draft message text",
            width = 320,
            dictationPreview = DictationPreview.ElsewhereListening,
        )
        composeRule.onNodeWithContentDescription(app.getString(R.string.dictation_cancel)).assertDoesNotExist()
        composeRule.onNodeWithText("Draft message text").assertIsDisplayed()
    }

    /** Verifies cross-chat dictation suppresses a voice-note control that cannot acquire the microphone. */
    @Test fun crossChatDictationReplacesVoiceNoteWithoutADeadMicControl() =
        withVoiceRecording { voiceRecording ->
            render(
                darkTheme = false,
                draft = "",
                width = 320,
                dictationPreview = DictationPreview.ElsewhereListening,
                voiceRecordingController = voiceRecording,
            )
            composeRule.onNodeWithContentDescription(app.getString(R.string.dictation_cancel)).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(app.getString(R.string.voice_message_record)).assertDoesNotExist()
        }

    @Test fun composerReplyShowsConvergenceWarning() {
        val warning = "May not be visible to everyone"
        var cancelled = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ComposerBar(
                    replyingTo = replyRecord(),
                    replyingToDisplay =
                        TimelineReplyDisplay(
                            sender = "alice",
                            body = "Parent message",
                            warning = warning,
                        ),
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = { cancelled += 1 },
                    onSend = { _, _ -> },
                )
            }
        }
        composeRule.onNodeWithText(warning).assertIsDisplayed()
        assertAccessoryInsideSurface(R.string.cancel_reply)
        composeRule.onNodeWithContentDescription(app.getString(R.string.cancel_reply)).performClick()
        assertEquals(1, cancelled)
    }

    private fun assertAccessoryInsideSurface(label: Int) {
        val surface = composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).fetchSemanticsNode().boundsInRoot
        val accessory = composeRule.onNodeWithContentDescription(app.getString(label)).fetchSemanticsNode().boundsInRoot
        val editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val border =
            composeRule
                .onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue(accessory.left >= surface.left && accessory.right <= surface.right)
        assertTrue(accessory.top >= border.bottom && accessory.bottom <= editor.top)
        assertTrue(editor.bottom <= surface.bottom)
        assertTrue(editor.width > 0f && editor.height > 0f)
    }

    private fun capture(
        fileName: String,
        tag: String = TAG,
    ) = composeRule.onNodeWithTag(tag).captureRoboImage("src/test/snapshots/$fileName")

    private fun captureRendered(
        fileName: String,
        darkTheme: Boolean,
        amoled: Boolean = false,
        draft: String = "",
        width: Int = 360,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        dictationPreview: DictationPreview? = null,
        showReply: Boolean = false,
        showEdit: Boolean = false,
        attachmentsEnabled: Boolean = false,
    ) {
        render(
            darkTheme = darkTheme,
            amoled = amoled,
            draft = draft,
            width = width,
            fontScale = fontScale,
            rtl = rtl,
            dictationPreview = dictationPreview,
            showReply = showReply,
            showEdit = showEdit,
            attachmentsEnabled = attachmentsEnabled,
        )
        capture(fileName)
    }

    private fun withVoiceRecording(block: (VoiceRecordingController) -> Unit) {
        val controller = previewVoiceRecordingController()
        try {
            block(controller)
        } finally {
            controller.release()
        }
    }

    private fun render(
        darkTheme: Boolean,
        amoled: Boolean = false,
        draft: String,
        width: Int = 360,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        dictationPreview: DictationPreview? = null,
        showReply: Boolean = false,
        ownerAccountIdHex: String? = null,
        showEdit: Boolean = false,
        voiceRecordingController: VoiceRecordingController? = null,
        attachmentsEnabled: Boolean = false,
    ) {
        val dictation = dictationPreview?.let { createDictationPreview(it, TextFieldValue(draft)) }
        composeRule.setScaledSurface(
            look = ShotsLook(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, rtl = rtl),
            modifier = Modifier.width(width.dp).testTag(TAG),
        ) {
            ComposerBar(
                replyingTo = replyRecord().takeIf { showReply },
                ownerAccountIdHex = ownerAccountIdHex,
                replyingToDisplay = TimelineReplyDisplay("alice", "Parent message").takeIf { showReply },
                messageTextCopy = MessageTextCopy.Default,
                onCancelReply = {},
                onSend = { _, _ -> },
                onPickFromGallery = {}.takeIf { attachmentsEnabled },
                onPickDocument = {}.takeIf { attachmentsEnabled },
                initialDraft = TextFieldValue(draft),
                editingMessageId = "edited-message".takeIf { showEdit },
                editingInitialText = "Message being edited".takeIf { showEdit },
                dictationController = dictation,
                dictationAccountRef = dictation?.let { ACCOUNT },
                dictationGroupIdHex = dictation?.let { GROUP },
                voiceRecordingController = voiceRecordingController,
            )
        }
    }

    private fun renderLongComposer(
        darkTheme: Boolean,
        largeRtl: Boolean = false,
        selectionAtEnd: Boolean = false,
    ) {
        val draft =
            if (selectionAtEnd) {
                (1..16).joinToString("\n") { line -> "Composer caret regression line $line." }
            } else {
                "A thoughtful long message starts here.\n" +
                    "It keeps growing naturally line by line.\n" +
                    "The controls remain easy to reach.\n" +
                    "Nothing in the draft is replaced.\n" +
                    "The final paragraph stays visible while editing."
            }
        composeRule.setScaledSurface(
            look = ShotsLook(darkTheme = darkTheme, fontScale = if (largeRtl) 1.45f else 1f, rtl = largeRtl),
            modifier = Modifier.width(360.dp).height(720.dp),
        ) {
            Box {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> },
                    onPickFromGallery = {},
                    onPickDocument = {},
                    initialDraft =
                        TextFieldValue(
                            text = draft,
                            selection = if (selectionAtEnd) TextRange(draft.length) else TextRange.Zero,
                        ),
                    modifier = Modifier.testTag(LONG_TAG),
                )
            }
        }
        composeRule.waitForIdle()
    }

    /**
     * Captures the composer partway through a bulk replacement, past the height animation's former
     * 160ms clock but before the 220ms editing row lands.
     *
     * On separate clocks the height was already final at this point while the editor was still
     * widening, so it asserted a height the narrower row could not honour — a draft wrapping to three
     * compact lines but two editing ones sat in a two-line box. Sharing one clock, the height is still
     * growing here. It is a separate capture so the settled sequence keeps its own frame timing; adding
     * an advance to that test moved only the caret's blink phase.
     */
    @Test fun composerBulkPasteMidTransitionFrame() {
        // Empty and unfocused, so the composer is genuinely compact: the text arriving is what requests
        // the editing row, and the width animates alongside the height instead of having settled already.
        renderBulkPasteComposer(initialDraft = "")
        val field = composeRule.onNode(hasSetTextAction())
        val root = composeRule.onNodeWithTag(BULK_PASTE_TAG)
        // Short enough that the row is still growing toward its target here. The long draft used by the
        // settled sequence reaches the automatic ceiling well before this point, where every clock looks
        // alike, so it could not tell the two apart.
        val replacement = (1..3).joinToString("\n") { line -> "Bulk paste line $line." }
        composeRule.mainClock.autoAdvance = false
        try {
            field.performTextReplacement(replacement)
            composeRule.mainClock.advanceTimeBy(BULK_PASTE_MID_TRANSITION_MILLIS)
            composeRule.runOnIdle { }
            root.captureRoboImage("src/test/snapshots/composer_bulk_paste_mid_transition.png")
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Renders a composer at the bottom of a fixed phone viewport, holding [initialDraft]. */
    private fun renderBulkPasteComposer(initialDraft: String = "Short") {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.width(360.dp).height(720.dp).testTag(BULK_PASTE_TAG)) {
                    Box(contentAlignment = Alignment.BottomCenter) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            initialDraft = TextFieldValue(initialDraft),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun previewVoiceRecordingController() =
        VoiceRecordingController(
            context = app,
            outputDirectory = app.cacheDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            onPermissionRequest = { true },
            onRecordingComplete = { _, _ -> },
            onError = {},
        )

    private fun createDictationPreview(
        preview: DictationPreview,
        draft: TextFieldValue,
    ): ConversationDictationController {
        val platform = ShotsFakeDictationPlatform()
        val controller = shotsDictationController(platform, draft, elapsedRealtime = { 0L })
        when (preview) {
            DictationPreview.Idle -> Unit
            DictationPreview.Listening -> {
                controller.requestStart(ACCOUNT, GROUP, draft)
                platform.listener.onReady()
            }
            DictationPreview.Processing -> {
                controller.requestStart(ACCOUNT, GROUP, draft)
                platform.listener.onReady()
                controller.paste()
            }
            DictationPreview.ElsewhereListening -> {
                controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, draft)
                platform.listener.onReady()
            }
        }
        return controller
    }

    private fun replyRecord() =
        StateRecords.messageRecord(
            messageIdHex = "parent",
            sender = "alice",
            plaintext = "Parent message",
        )

    private companion object {
        /** Sampled past the height animation's former 160ms clock, before the 220ms editing row lands. */
        const val BULK_PASTE_MID_TRANSITION_MILLIS = 182L
        const val TAG = "composer-bar"
        const val LONG_TAG = "long-composer-bar"
        const val BULK_PASTE_TAG = "bulk-paste-composer"
        const val RECORDING_STRIP_TAG = "composer-voice-recording-strip"
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val OTHER_ACCOUNT = "other-account"
        const val OTHER_GROUP = "other-group"
    }

    private enum class DictationPreview {
        Idle,
        Listening,
        Processing,
        ElsewhereListening,
    }
}
