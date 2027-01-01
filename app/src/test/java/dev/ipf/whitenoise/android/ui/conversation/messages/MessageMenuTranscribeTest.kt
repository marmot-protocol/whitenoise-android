package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Transcribe chosen in the message menu, on the real bubble of a received voice message. */
@Config(qualifiers = "en-rUS-w400dp-h1200dp-mdpi")
class MessageMenuTranscribeTest : MessageMenuTestHost() {
    private val item = voiceNote(recordings = 2)
    private val busy =
        AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = AttachmentSpeechFailure.PROVIDER_BUSY)

    /**
     * The bubble shows the transcript, and then why the second recording has none, exactly as it does when the menu
     * was never opened. The text alone proves nothing, since a frozen bubble has it too but draws its old picture.
     */
    @Test
    fun theBubbleShowsTheTranscriptAndTheError() {
        showBubble(item)
        finishRecognition(item, recording = 0, transcript("Bonjour"))
        val untouched = picture()
        composeRule.runOnIdle { transcripts.setShown(item.record.messageIdHex, true) }
        val withTranscript = picture()
        finishRecognition(item, recording = 1, busy)
        val withError = picture()
        composeRule.runOnIdle { transcripts.setShown(item.record.messageIdHex, false) }
        assertTrue("hiding the result restores the first picture", untouched.sameAs(picture()))
        assertFalse(untouched.sameAs(withTranscript))
        assertFalse(withTranscript.sameAs(withError))

        longPress()
        choose(MessageActionKind.Transcribe)
        assertTrue("the transcript is drawn", withTranscript.sameAs(picture()))
        finishRecognition(item, recording = 1, busy)
        assertTrue("the error is drawn", withError.sameAs(picture()))
    }

    /** A new long-press opens the menu again after Transcribe. */
    @Test
    fun aLongPressOpensTheMenuAgain() {
        showBubble(item)
        finishRecognition(item, recording = 0, transcript("Bonjour"))
        longPress()
        choose(MessageActionKind.Transcribe)

        longPress()
        composeRule.runOnIdle { assertEquals(2, menuOpenings) }
    }

    /** Presses the bubble as a person does, and waits for its menu. */
    private fun longPress() {
        val bubble = messageBubbleColumnTestTag(item.record.messageIdHex)
        composeRule.onNodeWithTag(bubble, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.awaitMessageMenu(item.record.messageIdHex)
    }

    /** What the row draws now. */
    private fun picture(): Bitmap {
        composeRule.waitForIdle()
        return composeRule
            .onNodeWithTag(messageBubbleRowTestTag(item.record.messageIdHex))
            .captureToImage()
            .asAndroidBitmap()
    }
}
