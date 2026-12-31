package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.PasteIntoDraft
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode.SendOnFinish
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * Another reply can be opened in a chat while a recording for that chat waits its turn. The recording then belongs to
 * no reply any more, but its words still belong to the chat's draft. Uses the real recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationChangedReplyTest {
    private val takes = mutableListOf<Take>()

    /** Ends the threads of the recorders and the streams. */
    @After
    fun tearDown() = takes.forEach { it.end() }

    /** The recording still goes on when its turn comes, and the service is busy in between. */
    @Test
    fun aRecordingThatGoesOnReachesTheDraftHoweverItEnds() {
        for (reply in listOf("waiting", null)) {
            for (finish in Finish.entries) {
                val take = Take(finish)
                take.queue(reply)
                take.recorder.say()
                take.openReply = "other"

                take.promote()
                take.answer("one")
                take.recorder.say()
                take.serviceIsBusy()
                take.finish()
                take.sayTheLastWord()
                take.answer("two")
                take.answer("three")

                take.assertDrafted("$finish reply=$reply", "one two three", phrases = 3)
            }
        }
    }

    /** The recording ended before its turn came. */
    @Test
    fun aRecordingThatEndedReachesTheDraftHoweverItEnded() {
        for (reply in listOf("waiting", null)) {
            for (mode in listOf(PasteIntoDraft, SendOnFinish, null)) {
                val take = Take(if (mode == SendOnFinish) Finish.Send else Finish.Paste)
                take.queue(reply)
                take.recorder.say()
                take.recorder.awaitHeard()
                take.controller.sealFollowUp(mode)
                take.sayTheLastWord()
                take.openReply = "other"

                take.promote()
                take.serviceIsBusy()
                take.answer("one")
                take.answer("two")

                take.assertDrafted("$mode reply=$reply", "one two", phrases = 2)
            }
        }
    }

    /** The other reply, or an edit, was open when the chat closed, which is the last time that anyone can tell. */
    @Test
    fun aRecordingWhoseReplyChangedBeforeTheChatClosedReachesTheDraft() {
        for (reply in listOf("waiting", null)) {
            for (edited in listOf(null, "edited")) {
                val take = Take(Finish.Send)
                take.queue(reply)
                take.recorder.say()
                take.recorder.awaitHeard()
                take.controller.sealFollowUp(SendOnFinish)
                take.sayTheLastWord()
                take.close(shownReply = if (edited == null) "other" else null, edited = edited)

                take.promote()
                take.answer("one")
                take.answer("two")

                take.assertDrafted("reply=$reply edited=$edited", "one two", phrases = 2)
            }
        }
    }

    /** The foreground service or the microphone may not be there for a recording that is already going on. */
    @Test
    fun aRecordingThatGoesOnSurvivesAStartThatIsRefused() {
        val refusals =
            mapOf<String, Take.() -> Unit>(
                "service" to { serviceStarts = false },
                "microphone" to { platform.access = ConversationDictationMicrophoneAccess.MicrophoneMuted },
                "speech service" to { platform.recognitionInstalled = false },
            )
        for ((name, refuse) in refusals) {
            val take = Take(Finish.Paste)
            take.queue(null)
            take.recorder.say()
            take.recorder.awaitHeard()
            take.refuse()

            take.promote()
            take.recorder.say()

            take.assertKept(name)
        }
    }

    /** The reply can also change after the turn came, while the foreground service is still starting. */
    @Test
    fun aReplyThatChangesWhileTheServiceStartsKeepsTheRecording() {
        val take = Take(Finish.Paste)
        take.queue(null)
        take.recorder.say()
        take.recorder.awaitHeard()
        take.holdsService = true
        take.promote()
        take.openReply = "other"

        take.serviceReady()
        take.recorder.say()

        take.assertKept("reply")
    }

    /** What ends a recording that goes on. */
    private enum class Finish { Paste, Send, SilenceThatPastes, SilenceThatSends }

    /** One recording for chat "second" that waits behind a dictation for chat "first". */
    private inner class Take(
        private val finish: Finish,
    ) {
        val recorder = DictationPhraseRecorder()
        private val heard = ByteArrayOutputStream()
        private val drafts = mutableMapOf<String, TextFieldValue>()
        private val sent = mutableListOf<String>()
        private var session: DictationStreamSession? = null
        private val scheduler = ConversationDictationControllerHarness.FakeTimeoutScheduler()
        private val buffer = ConversationDictationAudioChunkBuffer(2L, PHRASE.size, maxBufferedBytes = PHRASE.size * 8)
        private val capture =
            ConversationDictationCallerAudio(
                device = recorder,
                buffer = buffer,
                pipeWriter = { _, source, offset, length ->
                    heard.write(source, offset, length)
                    length
                },
            )
        private val owner = ConversationDictationCaptureOwner { capture }
        private val first =
            ConversationDictationTarget("a", "first", TextFieldValue(), 0L, ConversationDictationMode.InApp)
        val platform = DictationRecorderPlatform(owner) { session = it }

        /** The reply that the second chat's composer shows. */
        var openReply: String? = null
        private var chatOpen = true
        var serviceStarts = true
        var holdsService = false
        lateinit var serviceReady: () -> Unit
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, group -> ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L) },
                writeDraft = { _, group, _, value ->
                    drafts[group] = value
                    0L
                },
                targetReplyAvailable = { _, _, reply -> (reply == openReply).takeIf { chatOpen } },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                elapsedRealtime = scheduler::now,
                scheduleTimeout = scheduler::schedule,
                finishAfterSilenceMillis = { SILENCE_MILLIS.takeIf { finish >= Finish.SilenceThatPastes } },
                silenceDeliveryMode = { if (finish == Finish.SilenceThatSends) SendOnFinish else PasteIntoDraft },
                startDurableSession = { _, ready ->
                    serviceReady = ready
                    if (serviceStarts && !holdsService) ready()
                    serviceStarts
                },
                targetValidationScope = CoroutineScope(Dispatchers.Unconfined),
                sendTranscriptIfOriginUnchanged = { request ->
                    request.beginDispatch().also { if (it) sent += request.payload }
                },
            ).apply {
                nextSessionId = 1L
                state = ConversationDictationState.Processing(1L, first)
                finishRequested = true
                foregroundMicrophoneRequired = false
            }

        init {
            takes += this
        }

        /** Starts the recording that waits, as a reply to [reply]. */
        fun queue(reply: String?) {
            openReply = reply
            assertTrue(controller.queueDictation("a", "second", reply))
        }

        /** Leaves the chat while its composer shows [shownReply] or edits the message [edited]. */
        fun close(
            shownReply: String?,
            edited: String?,
        ) {
            controller.noteMountedOriginDetaching("a", "second", shownReply, edited)
            chatOpen = false
        }

        /** Gives the recording its turn. */
        fun promote() = controller.complete(first)

        /** Ends the recording as the case asks, after which one more phrase may still arrive. */
        fun finish() {
            recorder.awaitHeard()
            when (finish) {
                Finish.Paste -> controller.paste()
                Finish.Send -> controller.send()
                else -> {
                    platform.silenceMillis = SILENCE_MILLIS
                    scheduler.advanceBy(SILENCE_MILLIS)
                }
            }
            assertTrue("$finish did not end the recording", controller.finishRequested)
        }

        /** One more phrase was on its way when the recording ended. It is kept before the recorder closes. */
        fun sayTheLastWord() {
            recorder.say()
            awaitCondition { capture.closed }
        }

        /** Answers the request once it has its audio, and lets the wait before the next request pass. */
        fun answer(text: String) {
            awaitRequest()
            requireNotNull(session).also { session = null }.listener.onResult(text)
            scheduler.advanceBy(RESTART_MILLIS)
        }

        /** The service refuses the request once, and the audio is asked again after a wait. */
        fun serviceIsBusy() {
            awaitRequest()
            heard.reset()
            repeat(answered()) { heard.write(PHRASE) }
            val refused = requireNotNull(session).also { session = null }
            refused.listener.onError(ConversationDictationFailure.RecognizerBusy)
            scheduler.advanceBy(RESTART_MILLIS)
        }

        /** Every word reached the draft of its own chat, nothing was sent and the service heard all [phrases]. */
        fun assertDrafted(
            case: String,
            text: String,
            phrases: Int,
        ) {
            assertEquals(case, text, drafts["second"]?.text)
            assertEquals(case, setOf("second"), drafts.keys)
            assertEquals(case, emptyList<String>(), sent)
            assertEquals(case, List(phrases) { PHRASE.toList() }.flatten(), heard.toByteArray().toList())
            assertEquals(case, ConversationDictationState.Idle, controller.state)
        }

        /** The recording ended visibly, and Retry can still recognize all of it. */
        fun assertKept(case: String) {
            assertTrue("$case ${controller.state}", controller.state is ConversationDictationState.Failed)
            awaitCondition { capture.closed }
            assertTrue(case, owner.hasPending())
            assertEquals(case, PHRASE.size * 2, buffer.bufferedBytes)
        }

        /** Ends the threads. */
        fun end() {
            recorder.say()
            capture.discard {}
        }

        /** Runs the main thread until the current request has its audio. */
        private fun awaitRequest() =
            awaitCondition("the request never got its audio: ${controller.state}") {
                shadowOf(Looper.getMainLooper()).idle()
                session?.stream?.fullyFed() == true
            }

        /** How many phrases the service has already recognized. */
        private fun answered() = controller.accumulatedTranscript.split(' ').count(String::isNotBlank)
    }

    private companion object {
        const val SILENCE_MILLIS = 3_000L

        /** The longest wait before the next request in these cases. */
        const val RESTART_MILLIS = 500L

        /** The PCM of one read, which fills a chunk. */
        val PHRASE = DictationPhraseRecorder.PHRASE
    }
}
