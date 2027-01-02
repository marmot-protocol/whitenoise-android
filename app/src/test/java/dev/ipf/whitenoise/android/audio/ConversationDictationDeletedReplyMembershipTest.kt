package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.REPLY_MESSAGE_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Membership checks for unfinished split recovery after a reply is deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationDeletedReplyMembershipTest : ConversationDictationRecordedAudioHarness() {
    private enum class LaterRequestEnd {
        Silence,
        Words,
        Timeout,
        Network,
    }

    /** A later request can end after deletion while an earlier hearing still holds unresolved audio. */
    @Test
    fun deferredRecoveryWaitsForMembershipAfterALaterRequestEnds() {
        val outcomes =
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Available,
            )
        for (result in outcomes) {
            for (ending in listOf(LaterRequestEnd.Silence, LaterRequestEnd.Words, LaterRequestEnd.Timeout)) {
                checkDeferredRecoveryMembership(result, ending)
            }
        }
    }

    @Test
    fun deferredRecoveryWaitsForMembershipAfterRepeatedNetworkErrors() {
        checkDeferredRecoveryMembership(
            ConversationDictationTargetValidation.DefinitelyRemoved,
            LaterRequestEnd.Network,
        )
        checkDeferredRecoveryMembership(ConversationDictationTargetValidation.Available, LaterRequestEnd.Network)
    }

    @Test
    fun recoveryOfARunningSplitWaitsForMembershipAfterTimeoutOrRepeatedNetworkErrors() {
        for (ending in listOf(LaterRequestEnd.Timeout, LaterRequestEnd.Network)) {
            checkDeferredRecoveryMembership(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ending,
                duringSplit = true,
            )
            checkDeferredRecoveryMembership(
                ConversationDictationTargetValidation.Available,
                ending,
                duringSplit = true,
            )
        }
    }

    /** Timeout waits for membership before Retry can write into the chat draft. */
    @Test
    fun firstSplitTimeoutWaitsForMembershipBeforeOfferingRetryWithoutWords() {
        checkFirstSplitRecoveryMembership(FirstSplitFailure.Timeout)
    }

    /** Provisional words wait for the membership answer before reaching the draft. */
    @Test
    fun earlyFirstSplitWordsWaitForMembershipBeforeSaving() {
        checkFirstSplitRecoveryMembership(FirstSplitFailure.EarlyWords)
    }

    /** Leaving the chat preserves a reply deletion already confirmed by its composer. */
    @Test
    fun leavingTheChatAfterReplyDeletionKeepsTheMembershipCheck() {
        checkFirstSplitRecoveryMembership(FirstSplitFailure.TimeoutAfterDetach)
    }

    private enum class FirstSplitFailure {
        Timeout,
        EarlyWords,
        TimeoutAfterDetach,
    }

    /** Drives the original reply into the first split before any words are accepted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkFirstSplitRecoveryMembership(failure: FirstSplitFailure) {
        val outcomes =
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Available,
            )
        for (result in outcomes) {
            runTest {
                val membership = CompletableDeferred<ConversationDictationTargetValidation>()
                var deleted = false
                var mounted = true
                var sendAttempts = 0
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        targetReplyAvailable = { reply -> if (mounted) reply == null || !deleted else null },
                        targetReplyDeleted = { it != null && mounted && deleted },
                        targetValidator = { _, _ -> membership.await() },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            sendAttempts++
                            false
                        },
                    )
                startSplitReplyRequest(f, LaterRequestEnd.Timeout, opening = null, closing = null)
                f.platform.tracksCallerAudioDisposal = true
                val buffer = requireNotNull(f.platform.audioBuffer)
                deleted = true
                if (failure == FirstSplitFailure.TimeoutAfterDetach) {
                    f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, null, null)
                    mounted = false
                }
                val sessionsBefore = f.platform.sessions.size
                val earlyWords = "early spoken words"
                if (failure == FirstSplitFailure.EarlyWords) {
                    f.platform.session.callerAudioFeedComplete = false
                    f.platform.listener.onResult(earlyWords)
                } else {
                    f.scheduler.advanceBy(f.controller.currentAnswerLimitMillis())
                }

                assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Processing)
                assertFalse(f.controller.canRetryRetainedAudio)
                assertTrue(buffer.hasPending)
                assertEquals(0, f.writes)

                membership.complete(result)
                advanceUntilIdle()

                val available = result == ConversationDictationTargetValidation.Available
                assertEquals(available, buffer.hasPending)
                assertEquals(available, f.controller.canRetryRetainedAudio)
                assertFirstSplitRecoveryOutcome(f, available, failure, earlyWords, sessionsBefore)
                assertEquals(0, sendAttempts)
            }
        }
    }

    /** Checks whether the membership decision permits a draft or Retry. */
    private fun assertFirstSplitRecoveryOutcome(
        f: Fixture,
        available: Boolean,
        failure: FirstSplitFailure,
        earlyWords: String,
        sessionsBefore: Int,
    ) {
        if (!available) {
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(sessionsBefore, f.platform.sessions.size)
            assertEquals(0, f.writes)
        } else if (failure == FirstSplitFailure.EarlyWords) {
            assertEquals(earlyWords, f.drafts.getValue(key()).text)
            assertEquals(1, f.writes)
        } else {
            assertEquals(0, f.writes)
            f.controller.retry()
            // Retry hears the three retained pieces and then the 12-second tail.
            answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70), dictationWords(24, 105))
            assertDelivered(f, dictationWords(129))
            assertEquals(1, f.writes)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkDeferredRecoveryMembership(
        result: ConversationDictationTargetValidation,
        ending: LaterRequestEnd,
        duringSplit: Boolean = false,
    ) = runTest {
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        var deleted = false
        var sendAttempts = 0
        val f =
            fixture(
                draft = TextFieldValue(""),
                targetReplyAvailable = { it == null || !deleted },
                targetReplyDeleted = { it != null && deleted },
                targetValidator = { _, _ -> membership.await() },
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = {
                    sendAttempts++
                    false
                },
            )
        val opening = dictationWords(35)
        val closing = if (duringSplit) null else dictationWords(35, 70)
        startSplitReplyRequest(f, ending, opening, closing)

        deleted = true
        assertFalse(f.controller.recognition.hasDeferredRetry)
        val laterWords = dictationWords(24, 105).takeIf { ending == LaterRequestEnd.Words }
        when (ending) {
            LaterRequestEnd.Silence -> {
                f.platform.session.callerAudioHasSpeech = false
                f.platform.session.callerAudioFinalChunk = true
                f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            }
            LaterRequestEnd.Words -> f.platform.listener.onResult(requireNotNull(laterWords))
            LaterRequestEnd.Timeout -> f.scheduler.advanceBy(f.controller.currentAnswerLimitMillis())
            LaterRequestEnd.Network -> f.platform.listener.onError(ConversationDictationFailure.Network)
        }
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Processing)
        assertEquals(0, f.writes)

        membership.complete(result)
        advanceUntilIdle()

        val failed = f.controller.state as ConversationDictationState.Failed
        val kept = listOfNotNull(opening, closing, laterWords).joinToString(" ")
        assertEquals(kept, failed.retainedTranscript)
        assertNull(failed.target.replyToMessageIdHex)
        val available = result == ConversationDictationTargetValidation.Available
        assertEquals(available, failed.draftRecovered)
        assertEquals(0, sendAttempts)
        assertEquals(if (available) 1 else 0, f.writes)
        if (available) {
            assertEquals(kept, f.drafts.getValue(key()).text)
            val reason =
                when (ending) {
                    LaterRequestEnd.Timeout -> ConversationDictationFailure.TimedOut
                    LaterRequestEnd.Network -> ConversationDictationFailure.Network
                    LaterRequestEnd.Silence, LaterRequestEnd.Words -> ConversationDictationFailure.NoSpeech
                }
            assertEquals(reason, failed.reason)
            assertTrue(f.controller.canRetryRetainedAudio)
        }
    }

    /** Starts split recovery and lets it advance to the requested piece. */
    private fun startSplitReplyRequest(
        f: Fixture,
        ending: LaterRequestEnd,
        opening: String?,
        closing: String?,
    ) {
        val buffer = continuousBuffer()
        f.platform.audioBuffer = buffer
        f.platform.useRealAudioSettlements = true
        f.platform.pendingCallerAudio = true
        val speech = dictationSpeech(20, voice = 8_000, room = 1_600)
        capture(f, speech + dictationPcm(List(200) { 1_500 }) + speech)
        buffer.sealCurrentIfAtLeast(2)
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), REPLY_MESSAGE_ID))
        f.platform.listener.onReady()
        if (ending == LaterRequestEnd.Silence) {
            val silence = dictationPcm(List(120) { 0 })
            assertTrue(buffer.append(silence, silence.size, hasSpeech = false))
        } else {
            capture(f, dictationSpeech(12))
        }
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        if (opening != null) {
            if (closing == null) {
                answerPieces(f, opening)
            } else {
                answerPieces(f, opening, null, null, null, closing)
            }
        }
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertEquals(closing == null, f.controller.recognition.secondHearing.inProgress)
        assertEquals(0, f.writes)

        if (ending == LaterRequestEnd.Network) {
            repeat(2) {
                val attempts = f.platform.sessions.size
                f.platform.listener.onError(ConversationDictationFailure.Network)
                f.scheduler.advanceBy(RESTART_MILLIS)
                assertEquals(attempts + 1, f.platform.sessions.size)
            }
        }
    }
}
