package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationTranslationHandoverTest : ConversationDictationControllerHarness() {
    @Test
    fun aProviderChangeWhileWaitingForSendKeepsTheOriginalTranscript() =
        runTest {
            for (mounted in listOf(true, false)) {
                var providerCurrent = true
                val enteredSend = CompletableDeferred<String>()
                val releaseSend = CompletableDeferred<Unit>()
                val sent = mutableListOf<String>()
                val choice = ConversationDictationTranslationChoice("de")
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        detachedTranslation = { _, captured ->
                            ConversationDictationTranslation(captured, { 1L.takeIf { providerCurrent } }) { "de: $it" }
                        },
                        sendTranscriptIfOriginUnchanged = { request ->
                            enteredSend.complete(request.payload)
                            releaseSend.await()
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                    )
                f.controller.composerTranslationBinding =
                    ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                        ConversationDictationTranslation(choice, { 0L }) { "de: $it" }
                    }
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), outgoingTranslation = choice)
                f.controller.send()
                if (!mounted) f.controller.composerTranslationBinding = null
                f.platform.listener.onResult("dictated")
                runCurrent()
                assertTrue(enteredSend.isCompleted)
                assertEquals("de: dictated", enteredSend.await())

                providerCurrent = false
                releaseSend.complete(Unit)
                advanceUntilIdle()

                assertTrue(sent.isEmpty())
                assertEquals("dictated", f.drafts.getValue(key()).text)
            }
        }
}
