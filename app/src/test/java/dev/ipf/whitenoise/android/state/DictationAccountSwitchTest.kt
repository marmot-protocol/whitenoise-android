package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationAudioChunkBuffer
import dev.ipf.whitenoise.android.audio.ConversationDictationCallerAudio
import dev.ipf.whitenoise.android.audio.ConversationDictationCaptureOwner
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.DictationLanding
import dev.ipf.whitenoise.android.audio.DictationPhraseRecorder
import dev.ipf.whitenoise.android.audio.DictationRecorderPlatform
import dev.ipf.whitenoise.android.audio.DictationStreamSession
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.audio.onShellLanded
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Another account becomes active while a dictation still needs the speech service. Both accounts are in the same chat
 * and each has its own draft there. Uses the controller that the app builds, with its accounts, drafts and chat
 * screens, and the real recorder, buffer and stream. Only the microphone and the speech service are replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class DictationAccountSwitchTest {
    private val recorder = DictationPhraseRecorder()
    private val heard = ByteArrayOutputStream()
    private val phrase = DictationPhraseRecorder.PHRASE
    private val capture =
        ConversationDictationCallerAudio(
            device = recorder,
            buffer = ConversationDictationAudioChunkBuffer(2L, phrase.size, maxBufferedBytes = phrase.size * 8),
            pipeWriter = { _, source, offset, length ->
                heard.write(source, offset, length)
                length
            },
        )
    private var session: DictationStreamSession? = null
    private val app =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBMemoryDrafts()),
            accountIdHexResolver = { null },
            accounts = listOf(stateBAccount(SPEAKING, "id-a"), stateBAccount(OTHER, "id-b")),
            activeAccountRef = SPEAKING,
        )
    private val dictation = app.conversationDictation.also(::replaceTheSpeechService)
    private var chat = openChat(SPEAKING)

    /** Ends the threads of the recorder and the stream. */
    @After
    fun tearDown() {
        recorder.say()
        capture.discard {}
    }

    /** The service was busy and the recording goes on, with the other account's chat already in front. */
    @Test
    fun aSwitchDuringARetryWaitKeepsTheWordsInTheirOwnAccount() {
        start()
        recorder.say()
        awaitRequest().listener.onError(ConversationDictationFailure.RecognizerBusy)
        heard.reset()

        switchAccount()
        assertTrue("${dictation.state}", dictation.state is ConversationDictationState.Listening)
        assertNull("the next request did not wait", session)
        letTheWaitPass()
        answer("one")
        recorder.say()
        recorder.awaitHeard()
        dictation.paste()
        sayTheLastWord()
        answer("two")
        answer("three")

        assertWordsOnlyInTheirOwnAccount()
    }

    /** The recording is over and two of its phrases still wait for the service. */
    @Test
    fun aSwitchDuringTheDrainKeepsTheWordsInTheirOwnAccount() {
        start()
        recorder.say()
        recorder.say()
        recorder.awaitHeard()
        dictation.paste()
        sayTheLastWord()
        answer("one")

        switchAccount()
        assertTrue("${dictation.state}", dictation.finishRequested)
        answer("two")
        answer("three")

        assertWordsOnlyInTheirOwnAccount()
    }

    /** Send still waits for the words when the chat closes, and later nobody could ask it about the reply. */
    @Test
    fun aReplyIsGivenUpAsItsChatClosesOnlyIfItsMessageIsGone() {
        val target = hexId(1)
        chat.replyingTo = timelineAppMessage(target)
        start(reply = target)
        recorder.say()
        dictation.send()
        sayTheLastWord()

        app.detachConversationController(chat)
        assertNull(dictation.originReplyInvalidatedSessionId)

        app.attachConversationController(chat)
        chat.removeDepartedRows(setOf(target))
        app.detachConversationController(chat)
        assertEquals(checkNotNull(dictation.state.sessionId), dictation.originReplyInvalidatedSessionId)
    }

    /** Exchanges only the hardware behind the app's controller, which has no other way in. */
    private fun replaceTheSpeechService(controller: ConversationDictationController) {
        val owner = ConversationDictationCaptureOwner { capture }
        ConversationDictationController::class.java
            .getDeclaredField("platform")
            .apply { isAccessible = true }
            .set(controller, DictationRecorderPlatform(owner) { session = it })
    }

    /** Shows the chat on the screen of [account]. */
    private fun openChat(account: String) =
        ConversationController(
            appState = app,
            initialGroup = stateBGroupRecord().copy(groupIdHex = CHAT),
            accountRefOverride = account,
        ).also(app::attachConversationController)

    /** Starts to dictate behind the text of the speaking account's draft, and agrees to the first-use notice. */
    private fun start(reply: String? = null) {
        app.setDraft(SPEAKING, CHAT, TextFieldValue("Mine"))
        app.setDraft(OTHER, CHAT, TextFieldValue("Theirs"))
        land(SPEAKING)
        dictation.requestStart(SPEAKING, CHAT, TextFieldValue("Mine", TextRange("Mine".length)), reply)
        dictation.acceptDisclosure()
        dictation.onDurableServiceReady(checkNotNull(dictation.notificationSessionToken) { "${dictation.state}" })
    }

    /** Activates the other account as the app does. Its screen for the same chat replaces the first one. */
    private fun switchAccount() {
        assertTrue(runBlocking { app.setActiveAccount(OTHER) })
        assertEquals(OTHER, app.activeAccountRef)
        val left = chat
        chat = openChat(OTHER)
        app.detachConversationController(left)
        land(OTHER)
    }

    /** The shell shows the chat of [account]. */
    private fun land(account: String) {
        dictation.onShellLanded(DictationLanding(ConversationDictationKey.from(account, CHAT)))
    }

    /** One more phrase was on its way when Paste ended the recording. */
    private fun sayTheLastWord() {
        recorder.say()
        awaitCondition { capture.closed }
    }

    /** Lets the wait before the next request pass. */
    private fun letTheWaitPass() = shadowOf(Looper.getMainLooper()).idleFor(WAIT_MILLIS, TimeUnit.MILLISECONDS)

    /** Answers the current request, and lets the wait before the next one pass. */
    private fun answer(text: String) {
        awaitRequest().listener.onResult(text)
        letTheWaitPass()
    }

    /** Runs the main thread until the current request has its audio, and takes the request. */
    private fun awaitRequest(): DictationStreamSession {
        awaitCondition("the request never got its audio: ${dictation.state}") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        return checkNotNull(session).also { session = null }
    }

    /** All three phrases are in the speaking account's draft. The other account's draft is as it was. */
    private fun assertWordsOnlyInTheirOwnAccount() {
        assertEquals(ConversationDictationState.Idle, dictation.state)
        assertEquals("Mine one two three", app.draftFor(SPEAKING, CHAT))
        assertEquals("Theirs", app.draftFor(OTHER, CHAT))
        assertEquals(List(PHRASES) { phrase.toList() }.flatten(), heard.toByteArray().toList())
    }

    private companion object {
        const val SPEAKING = "account-a"
        const val OTHER = "account-b"
        const val CHAT = "chat"
        const val PHRASES = 3

        /** The wait before the next request in these cases. */
        const val WAIT_MILLIS = 500L
    }
}
