package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.key
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTargetValidation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DictationAppLockGraceTest {
    @Test
    fun translatedSendWaitsForVerifiedBackgroundGrace() =
        runTest {
            checkSendWhileProbeIsPending(AppLockCredentialAvailability.Available)
        }

    @Test
    fun translatedSendRetainsOriginalWhenBackgroundCredentialsAreMissing() =
        runTest {
            checkSendWhileProbeIsPending(AppLockCredentialAvailability.ConfirmedUnavailable)
        }

    private fun TestScope.checkSendWhileProbeIsPending(backgroundResult: AppLockCredentialAvailability) {
        val probeQueue = ArrayDeque<Runnable>()
        val io =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    probeQueue.addLast(block)
                }
            }
        var foreground = true
        val lock =
            appLockFailClosedTestController(
                scope = TestScope(StandardTestDispatcher(testScheduler)),
                persistenceDispatcher = io,
                initialRequired = true,
                inForeground = { foreground },
                probe = { if (foreground) AppLockCredentialAvailability.Available else backgroundResult },
            )
        lock.updateDelay(AppLockDelay.OneMinute)
        lock.onAppForegrounded()
        lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        val admission = AppLockDictationTranslation(lock)
        assertEquals(lock.lockGeneration, admission.admittedGeneration())
        val translated = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val fixture = translatedSendFixture(admission, translated, sent)
        val choice = ConversationDictationTranslationChoice("de")
        val original = "original words"
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
        fixture.controller.send()
        foreground = false
        lock.onAppBackgrounded(nowElapsedRealtime = 10_000L)
        fixture.platform.listener.onResult(original)
        runCurrent()

        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertTrue(translated.isEmpty())
        assertTrue(sent.isEmpty())
        while (probeQueue.isNotEmpty()) {
            probeQueue.removeFirst().run()
            runCurrent()
        }

        if (backgroundResult == AppLockCredentialAvailability.Available) {
            assertEquals(listOf(original), translated)
            assertEquals(listOf("translated words"), sent)
        } else {
            assertTrue(translated.isEmpty())
            assertTrue(sent.isEmpty())
            assertEquals(original, fixture.drafts.getValue(key()).text)
        }
    }

    private fun TestScope.translatedSendFixture(
        admission: AppLockDictationTranslation,
        translated: MutableList<String>,
        sent: MutableList<String>,
    ) = ConversationDictationControllerHarness().fixture(
        draft = TextFieldValue(""),
        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
        targetValidationScope = this,
        detachedTranslation = { _, choice ->
            ConversationDictationTranslation(choice, { admission.admittedGeneration() }) { text ->
                translated += text
                "translated words"
            }
        },
        translationAppLock = admission,
        sendTranscriptIfOriginUnchanged = { request ->
            request.beginDispatch().also { if (it) sent += request.payload }
        },
    )
}
