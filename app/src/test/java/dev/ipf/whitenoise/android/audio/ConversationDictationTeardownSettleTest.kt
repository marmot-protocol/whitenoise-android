package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Restart pacing after a recognizer teardown, and the content-free finish timing it reports. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationTeardownSettleTest : ConversationDictationControllerHarness() {
    /** A two-chunk paste drain waits only the provider-ended settle and reports it once, without content. */
    @Test
    fun twoChunkDrainUsesShortSettleAndReportsFinishTimingOnce() {
        val f = pendingFixture()
        ShadowLog.clear()
        f.controller.paste()
        f.scheduler.sleepWithoutDispatch(200L)
        f.onResult("first")
        f.assertRestartAt(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS, 1)
        f.finishPending("second")

        f.assertIdle("first second", expectedWrites = 1)
        val timing = finishTimingEvents().single()
        assertEquals("paste", timing["action"])
        assertEquals(250L, timing["tap_to_last_result_ms"])
        assertEquals(250L, timing["tap_to_transcript_ready_ms"])
        assertEquals(1L, timing["generations_after_tap"])
        assertEquals(0L, timing["retries_after_tap"])
        assertEquals(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS, timing["settle_wait_ms"])
        assertTrue(timing.keys.none { it == "text" || it == "transcript" })
    }

    /** A cancelled generation never had a provider terminal, so a fresh start waits the full settle. */
    @Test
    fun cancelTeardownStillWaitsFullSettleBeforeNextGeneration() {
        val f = pendingFixture()
        f.onResult("first")
        f.scheduler.runDelay(ConversationDictationController.SUCCESS_RESULT_RESTART_DELAY_MILLIS)
        assertEquals(2, f.platform.sessions.size)
        f.controller.cancel()
        f.start()
        f.assertRestartAt(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS, 2)
    }

    /** A processing timeout tears the recognizer down itself; its manual retry keeps the full settle. */
    @Test
    fun timeoutTeardownStillWaitsFullSettleBeforeRetry() {
        val f = pendingFixture()
        f.onResult("body")
        f.scheduler.runDelay(ConversationDictationController.SUCCESS_RESULT_RESTART_DELAY_MILLIS)
        f.controller.paste()
        f.scheduler.advanceBy(90_000L)
        assertTrue(f.isFailed)
        val sessions = f.platform.sessions.size
        f.controller.retry()
        f.assertRestartAt(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS, sessions)
    }

    /** Busy after the short restart keeps capacity backoff and retries the same chunk exactly once. */
    @Test
    fun busyAfterFastRestartRetriesSameChunkOnceAndDeliversOnce() {
        val f = pendingFixture()
        ShadowLog.clear()
        f.controller.paste()
        f.onResult("first")
        f.scheduler.runDelay(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS)
        val busy = f.platform.session
        f.onError(ConversationDictationFailure.RecognizerBusy)

        assertEquals(1, busy.retriedCallerAudio)
        assertEquals(0, busy.acknowledgedCallerAudio)
        assertEquals(0, f.scheduler.liveTaskCount(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS))
        f.scheduler.runDelay(ConversationDictationController.PROVIDER_DISCONNECT_RETRY_DELAYS_MILLIS.first())
        assertEquals(3, f.platform.sessions.size)
        f.finishPending("tail")

        f.assertIdle("first tail", expectedWrites = 1)
        assertEquals(3, f.platform.sessions.size)
        val timing = finishTimingEvents().single()
        assertEquals(2L, timing["generations_after_tap"])
        assertEquals(1L, timing["retries_after_tap"])
        assertEquals(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS, timing["settle_wait_ms"])
    }

    /** Confirmed silence while still listening keeps the full restart delay; only a finish drain is shortened. */
    @Test
    fun confirmedSilenceWhileListeningKeepsFullRestart() {
        val f = pendingFixture()
        val silent = f.platform.sessions.single()
        silent.callerAudioHasSpeech = false
        f.platform.pendingCallerAudio = false
        silent.providerError(ConversationDictationFailure.NoSpeech)

        assertEquals(1, silent.acknowledgedCallerAudio)
        assertEquals(0, f.scheduler.liveTaskCount(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS))
        f.platform.pendingCallerAudio = true
        f.assertRestartAt(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS, 1)
    }

    /** A silent chunk with more audio queued behind it while listening still waits the full settle. */
    @Test
    fun confirmedSilenceWithQueuedAudioWhileListeningKeepsFullRestart() {
        val f = pendingFixture()
        val silent = f.platform.sessions.single()
        silent.callerAudioHasSpeech = false
        silent.providerError(ConversationDictationFailure.NoSpeech)

        assertEquals(0, f.scheduler.liveTaskCount(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS))
        f.assertRestartAt(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS, 1)
    }

    /** Paste during the same take's pending listening restart drains at that take's short settle boundary. */
    @Test
    fun pasteDuringOwnPendingRestartUsesShortSettle() {
        val f = pendingFixture()
        f.onResult("first")
        f.controller.paste()
        f.assertRestartAt(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS, 1)
    }

    /** Paste on a new take before its first recognizer ignores the previous take's provider terminal. */
    @Test
    fun pasteOnNewTakeKeepsFullSettleAfterAnotherTakesProviderTerminal() {
        val f = pendingFixture()
        f.platform.pendingCallerAudio = false
        f.controller.paste()
        f.onResult("first")
        assertTrue(f.isIdle)
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("")
        f.platform.pendingCallerAudio = true
        assertTrue(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        f.controller.paste()
        f.assertRestartAt(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS, 1)
    }

    /** A local pipe failure after a short settle is charged normally instead of spending the disconnect fallback. */
    @Test
    fun pipeFailureAfterShortSettleKeepsItsRetryCost() {
        val f = pendingFixture()
        f.controller.paste()
        f.onResult("first")
        f.scheduler.runDelay(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS)
        assertEquals(2, f.platform.sessions.size)
        mainThreadDictationCallerAudioFailure(f.platform.listener) { true }(
            ConversationDictationCallerAudioFailure.PipeFailed,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, f.controller.recognition.failureAttempts)
    }

    /** A disconnect right after a short settle costs no retry attempt and restores the full settle afterwards. */
    @Test
    fun disconnectAfterShortSettleFallsBackToFullSettle() {
        val f = pendingFixture()
        f.controller.paste()
        f.onResult("first")
        f.scheduler.runDelay(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS)
        assertEquals(2, f.platform.sessions.size)
        f.onError(ConversationDictationFailure.ProviderDisconnected)

        assertEquals(0, f.controller.recognition.failureAttempts)
        assertEquals(0, f.scheduler.liveTaskCount(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS))
        f.scheduler.runDelay(ConversationDictationController.PROVIDER_DISCONNECT_RETRY_DELAYS_MILLIS.first())
        assertEquals(3, f.platform.sessions.size)
        f.onResult("second")
        assertEquals(0, f.scheduler.liveTaskCount(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS))
        f.scheduler.runDelay(ConversationDictationController.GENERATION_RESTART_DELAY_MILLIS)
        assertEquals(4, f.platform.sessions.size)
        f.finishPending("tail")
        f.assertIdle("first second tail", expectedWrites = 1)
    }

    private fun pendingFixture() = fixture().also { it.startPending() }

    private fun Fixture.assertRestartAt(
        delayMillis: Long,
        beforeSessions: Int,
    ) {
        scheduler.advanceBy(delayMillis - 1L)
        assertEquals(beforeSessions, platform.sessions.size)
        scheduler.advanceBy(1L)
        assertEquals(beforeSessions + 1, platform.sessions.size)
    }

    private fun finishTimingEvents(): List<Map<String, Any>> =
        ShadowLog
            .getLogsForTag("WNDictation")
            .mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
            .filter { it["event"] == "finish_timing" }
}
