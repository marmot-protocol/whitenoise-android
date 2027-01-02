package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Runs the real controller and audio buffer on recorded PCM, while the test plays the speech service. */
abstract class ConversationDictationRecordedAudioHarness : ConversationDictationControllerHarness() {
    private val sent = mutableListOf<String>()

    /** Starts a dictation whose first request is [pcm], up to a pause, and whose provider was fed all of it. */
    internal fun recording(
        pcm: ByteArray,
        buffer: ConversationDictationAudioChunkBuffer = continuousBuffer(),
        replyTo: String? = null,
        finishAfterSilenceMillis: Long? = null,
        mountedEdit: ConversationUnsavedEdits? = null,
        replyDeleted: (String?) -> Boolean = { false },
        allowDraftWrite: () -> Boolean = { true },
        replyAvailable: (String?) -> Boolean? = { true },
    ): Fixture {
        val f =
            fixture(
                draft = TextFieldValue(""),
                finishAfterSilenceMillis = { finishAfterSilenceMillis },
                mountedEdits = { mountedEdit },
                targetReplyAvailable = replyAvailable,
                targetReplyDeleted = replyDeleted,
                allowDraftWrite = allowDraftWrite,
                targetValidationScope = CoroutineScope(Dispatchers.Unconfined),
                sendTranscriptIfOriginUnchanged = {
                    it.beginDispatch().also { accepted -> if (accepted) sent += it.payload }
                },
            )
        f.platform.audioBuffer = buffer
        f.platform.pendingCallerAudio = true
        f.platform.useRealAudioSettlements = true
        capture(f, pcm)
        buffer.sealCurrentIfAtLeast(2)
        assertTrue("no request to hear", buffer.hasPending)
        val editId = mountedEdit?.messageId
        val draft = editId?.let { mountedEdit?.openMessageEditor(it)?.currentValue } ?: TextFieldValue("")
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, draft, replyTo, editingMessageId = editId))
        f.platform.listener.onReady()
        return f
    }

    /** Records [pcm] as the microphone would. */
    internal fun capture(
        f: Fixture,
        pcm: ByteArray,
    ) {
        assertTrue("the audio limit was reached", f.platform.audioBuffer!!.append(pcm, pcm.size, hasSpeech = true))
    }

    /** Ends the recording with Paste or Send, as [mode] says. */
    internal fun finish(
        f: Fixture,
        mode: ConversationDictationDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
    ) {
        f.platform.audioBuffer!!.finish()
        when (mode) {
            ConversationDictationDeliveryMode.PasteIntoDraft -> f.controller.paste()
            ConversationDictationDeliveryMode.SendOnFinish -> f.controller.send()
        }
    }

    /** Lets each following request start and gives it one of [answers]; null is a request without words. */
    internal fun answerPieces(
        f: Fixture,
        vararg answers: String?,
    ) = answers.forEach { answer ->
        f.scheduler.advanceBy(RESTART_MILLIS)
        if (answer == null) {
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        } else {
            f.platform.listener.onResult(answer)
        }
    }

    /** The recorder seals what it captured last, and Paste waits for its [answer]. */
    internal fun hearTheRest(
        f: Fixture,
        answer: String,
    ) {
        f.platform.audioBuffer!!.finish()
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.controller.paste()
        f.platform.listener.onResult(answer)
    }

    /** The draft or the sent message holds exactly [text], and no audio is left behind. */
    internal fun assertDelivered(
        f: Fixture,
        text: String,
        mode: ConversationDictationDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
    ) {
        val pasted = mode == ConversationDictationDeliveryMode.PasteIntoDraft
        assertEquals(if (pasted) text else "", f.drafts.getValue(key()).text)
        assertEquals(if (pasted) emptyList() else listOf(text), sent)
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Idle)
        assertFalse(f.platform.audioBuffer!!.hasPending)
        sent.clear()
    }

    /** Nothing was sent, and Retry still has audio to hear. Returns the state for the reason and the text. */
    internal fun assertKeptForRetry(f: Fixture): ConversationDictationState.Failed {
        assertEquals(emptyList<String>(), sent)
        assertTrue("${f.controller.state}", f.controller.canRetryRetainedAudio)
        assertTrue(f.platform.audioBuffer!!.hasPending)
        return f.controller.state as ConversationDictationState.Failed
    }

    /** What a service hears in the three pieces of [minute]. */
    internal fun pieces(minute: Int): Array<String> {
        val wordsPerPiece = WORDS_PER_MINUTE / 3
        return Array(3) { dictationWords(wordsPerPiece, minute * WORDS_PER_MINUTE + it * wordsPerPiece) }
    }

    /** Answers [minute] with two words and each of its pieces in full. The pieces take four minutes together. */
    internal fun slowSecondHearing(
        f: Fixture,
        minute: Int,
    ) {
        slowAnswer(f, dictationWords(2, minute * WORDS_PER_MINUTE))
        pieces(minute).forEach { slowAnswer(f, it) }
    }

    /** Lets the next request start, and answers it just before the shortest limit after Paste. */
    internal fun slowAnswer(
        f: Fixture,
        text: String,
    ) {
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(SLOW_ANSWER_MILLIS)
        f.platform.listener.onResult(text)
    }

    internal companion object {
        const val RESTART_MILLIS = 500L
        const val SLOW_ANSWER_MILLIS = 80_000L

        /** The words of one full minute in the long recording tests. */
        const val WORDS_PER_MINUTE = 105
    }
}
