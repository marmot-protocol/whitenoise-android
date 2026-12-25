package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.translation.LocalConversationTranslation
import dev.ipf.whitenoise.android.translation.LocalTranslationPreferences
import dev.ipf.whitenoise.android.translation.MESSAGE_TRANSLATION_TOGGLE_TEST_TAG
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.translationTestSession
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.LocalVoiceTranscription
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The real bubble of a received voice note translates its shown transcripts from the menu and one side button. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class MessageBubbleTranscriptTranslationTest : MessageBubbleV2ControllerScreenshotTest() {
    private val transcripts =
        VoiceTranscriptionScope(appState.receivedVoiceTranscripts, ACCOUNT_REF, automatic = true, GROUP_ID)
    private val translateLabel = context.getString(R.string.translation_title)

    /** Every text the translator received, in order. */
    private val requested = mutableListOf<String>()
    private var menuOpen by mutableStateOf(false)
    private var rowMounted by mutableStateOf(true)

    /** Without a caption, Translate waits for the transcript, replaces it in place, and never asks twice. */
    @Test
    fun aVoiceNoteWithoutACaptionIsTranslatedFromItsMenu() {
        val item = voiceNote(caption = "", recordings = 1)
        show(item)
        openMenu(item)
        composeRule.messageAction(translateLabel).assertDoesNotExist()
        composeRule.runOnIdle { menuOpen = false }

        finishTranscript(item, recording = 0, "Bonjour")
        assertShown("Bonjour")
        translateFromMenu(item)
        assertShown("EN:Bonjour")
        assertNotShown("Bonjour")

        sideButton().performClick()
        assertShown("Bonjour")
        composeRule.runOnIdle { rowMounted = false }
        composeRule.runOnIdle { rowMounted = true }
        assertShown("Bonjour")
        sideButton().performClick()
        assertShown("EN:Bonjour")
        assertEquals(listOf("Bonjour"), requested)
    }

    /** Hiding the transcript takes its translation and the side button with it, and showing it brings both back. */
    @Test
    fun hidingTheTranscriptHidesItsTranslation() {
        val item = voiceNote(caption = "", recordings = 1)
        show(item)
        finishTranscript(item, recording = 0, "Bonjour")
        translateFromMenu(item)
        assertShown("EN:Bonjour")

        composeRule.runOnIdle { transcripts.setShown(item.record.messageIdHex, false) }
        assertNotShown("EN:Bonjour")
        composeRule.onAllNodesWithTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG).assertCountEquals(0)
        composeRule.runOnIdle { transcripts.setShown(item.record.messageIdHex, true) }
        assertShown("EN:Bonjour")
        assertEquals(listOf("Bonjour"), requested)
    }

    /** The caption and each recording keep their own text while one button switches all of them. */
    @Test
    fun aCaptionAndTwoRecordingsAreTranslatedTogether() {
        val item = voiceNote(caption = "Salut", recordings = 2)
        show(item)
        finishTranscript(item, recording = 0, "Bonjour")
        finishTranscript(item, recording = 1, "Bonsoir")
        val originals = listOf("Salut", "Bonjour", "Bonsoir")
        translateFromMenu(item)
        originals.forEach {
            assertShown("EN:$it")
            assertNotShown(it)
        }
        composeRule.onAllNodesWithTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG).assertCountEquals(1)

        sideButton().performClick()
        originals.forEach {
            assertShown(it)
            assertNotShown("EN:$it")
        }
        assertEquals(originals, requested)
    }

    /** A received message with [recordings] voice attachments. */
    private fun voiceNote(
        caption: String,
        recordings: Int,
    ): TimelineMessage =
        fileTimelineMessage(
            index = 1,
            fileName = "",
            caption = caption,
            attachments = List(recordings) { "voice-$it.ogg" to "audio/ogg" },
        )

    /** Shows the production bubble with the first-use notice already accepted. */
    private fun show(item: TimelineMessage) {
        val preferences = TranslationPreferences(context).apply { acceptProviderNotice() }
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val session =
                remember {
                    translationTestSession(scope) {
                        requested += it
                        "EN:$it"
                    }
                }
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalVoiceTranscription provides transcripts,
                    LocalConversationTranslation provides session,
                    LocalTranslationPreferences provides preferences,
                ) {
                    Surface(Modifier.fillMaxWidth()) {
                        if (rowMounted) {
                            ConversationMsgMediaFixtures
                                .MsgMediaBubble(
                                    item = item,
                                    controller = controller,
                                    appState = appState,
                                    isActionMenuOpen = menuOpen,
                                    onActionMenuOpenChange = { menuOpen = it },
                                ).Content()
                        }
                    }
                }
            }
        }
    }

    /** Recognition of one recording of [item] ends with [text]. */
    private fun finishTranscript(
        item: TimelineMessage,
        recording: Int,
        text: String,
    ) {
        val key = voicePlaybackKey(item.record.messageIdHex, recording, 1uL)
        composeRule.runOnIdle {
            transcripts.storeResult(key, AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, text))
        }
    }

    /** Opens the message menu. It stays hidden until its copy of the voice row is drawn, which a capture does here. */
    private fun openMenu(item: TimelineMessage) {
        composeRule.runOnIdle { menuOpen = true }
        val row = composeRule.onNodeWithTag(messageBubbleRowTestTag(item.record.messageIdHex))
        val more = context.getString(R.string.more_message_actions)
        composeRule.waitUntil(MENU_WAIT_MS) {
            row.captureToImage()
            composeRule.onAllNodesWithText(more).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Chooses Translate in the message menu, as a reader does. */
    private fun translateFromMenu(item: TimelineMessage) {
        openMenu(item)
        composeRule.messageAction(translateLabel).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** The one button beside the bubble that switches between translation and original. */
    private fun sideButton() = composeRule.onNodeWithTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG)

    /** The bubble shows [text] exactly once. */
    private fun assertShown(text: String) {
        composeRule.onAllNodesWithText(text, useUnmergedTree = true).assertCountEquals(1)
    }

    /** The bubble does not show [text] anywhere. */
    private fun assertNotShown(text: String) {
        composeRule.onAllNodesWithText(text, useUnmergedTree = true).assertCountEquals(0)
    }

    private companion object {
        const val MENU_WAIT_MS = 5_000L
    }
}
