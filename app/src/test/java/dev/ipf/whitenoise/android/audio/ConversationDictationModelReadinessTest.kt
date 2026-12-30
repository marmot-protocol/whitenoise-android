package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Dictation explains a missing speech model before it opens the microphone, and never waits on silence (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationModelReadinessTest : ConversationDictationControllerHarness() {
    /** Each blocking answer names its own problem, with no recording started and the draft untouched. */
    @Test
    fun aBlockingAnswerStopsBeforeTheMicrophoneOpens() {
        val expected =
            mapOf(
                OfflineSpeechModelReadiness.SetupNeeded to ConversationDictationFailure.SpeechModelNeeded,
                OfflineSpeechModelReadiness.DownloadPending to ConversationDictationFailure.SpeechModelDownloading,
                OfflineSpeechModelReadiness.LanguageUnsupported to
                    ConversationDictationFailure.SpeechLanguageUnsupported,
            )
        for ((readiness, failure) in expected) {
            for (inline in listOf(true, false)) {
                val fixture = fixture(readiness.takeIf { inline })
                fixture.start()
                if (!inline) fixture.platform.speechModelQuestions.single()(readiness)

                val failed = fixture.controller.state as ConversationDictationState.Failed
                assertEquals("$readiness inline=$inline", failure, failed.reason)
                assertTrue("$readiness inline=$inline", fixture.platform.sessions.isEmpty())
                assertFalse("$readiness inline=$inline", fixture.controller.ownsMicrophone)
                assertEquals("Draft", fixture.drafts.getValue(key()).text)
            }
        }
    }

    /** A usable model, and one the provider says nothing about, both record as before. */
    @Test
    fun readyAndUnknownAnswersStartRecording() {
        for (readiness in listOf(OfflineSpeechModelReadiness.Ready, OfflineSpeechModelReadiness.Unknown)) {
            for (inline in listOf(true, false)) {
                val fixture = fixture(readiness.takeIf { inline })
                fixture.start()
                if (!inline) fixture.platform.speechModelQuestions.single()(readiness)

                val session = fixture.platform.sessions.single()
                assertTrue("$readiness inline=$inline", session.started)
            }
        }
    }

    /** While the answer is on its way the controls show the check, and nothing records yet. */
    @Test
    fun anOpenQuestionShowsTheCheckAndHoldsTheMicrophone() {
        val fixture = fixture(null)
        fixture.start()

        assertTrue(fixture.controller.state is ConversationDictationState.CheckingProvider)
        assertTrue(fixture.platform.sessions.isEmpty())
        assertFalse(fixture.controller.ownsMicrophone)
    }

    /** A platform that never answers only delays the recording, and its late answer cannot end it. */
    @Test
    fun aSilentPlatformStartsRecordingAfterTheSafetyBound() {
        val fixture = fixture(null)
        fixture.start()

        fixture.scheduler.runDelay(MODEL_READINESS_SAFETY_TIMEOUT_MILLIS)
        val session = fixture.platform.sessions.single()
        assertTrue(session.started)
        fixture.platform.speechModelQuestions.single()(OfflineSpeechModelReadiness.SetupNeeded)

        assertFalse(fixture.controller.state is ConversationDictationState.Failed)
        assertEquals(1, fixture.platform.sessions.size)
    }

    /** Cancelling during the check closes the question, and its late answer starts or reports nothing. */
    @Test
    fun cancellingDuringTheCheckIgnoresTheLateAnswer() {
        val fixture = fixture(null)
        fixture.start()
        val answer = fixture.platform.speechModelQuestions.single()

        fixture.controller.cancel()
        answer(OfflineSpeechModelReadiness.Ready)
        answer(OfflineSpeechModelReadiness.SetupNeeded)

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertTrue(fixture.platform.sessions.isEmpty())
        assertEquals(1, fixture.platform.speechModelQuestionsCancelled)
    }

    /** An answer for the first dictation cannot decide the one that replaced it. */
    @Test
    fun anEarlierQuestionCannotAnswerForTheNextDictation() {
        val fixture = fixture(null)
        fixture.start()
        fixture.controller.cancel()
        fixture.start()
        val (earlier, current) = fixture.platform.speechModelQuestions

        earlier(OfflineSpeechModelReadiness.SetupNeeded)
        assertTrue(fixture.controller.state is ConversationDictationState.CheckingProvider)
        current(OfflineSpeechModelReadiness.Ready)

        val session = fixture.platform.sessions.single()
        assertTrue(session.started)
    }

    /** Builds a controller whose platform answers [readiness] at once, or keeps the question open when null. */
    private fun fixture(readiness: OfflineSpeechModelReadiness?): Fixture =
        fixture(draft = TextFieldValue("Draft"), platform = FakePlatform().apply { speechModel = readiness })

    /** Starts dictating into the fixture's one chat. */
    private fun Fixture.start() {
        controller.requestStart(ACCOUNT, GROUP, drafts.getValue(key()))
    }
}
