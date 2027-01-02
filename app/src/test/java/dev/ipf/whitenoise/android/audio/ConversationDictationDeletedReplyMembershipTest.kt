package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.REPLY_MESSAGE_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

    /** An unsettled later result becomes copyable only when the reply's chat has been removed. */
    @Test
    fun earlyLaterSplitWordsAreCopyableAfterRemovalAndStayRetryableWhileAvailable() {
        checkEarlyLaterSplitWords(ConversationDictationTargetValidation.DefinitelyRemoved)
        checkEarlyLaterSplitWords(ConversationDictationTargetValidation.Available)
    }

    /** Drives a later split result through failed PCM settlement with and without a reachable chat. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkEarlyLaterSplitWords(decision: ConversationDictationTargetValidation) =
        runTest {
            val membership = CompletableDeferred<ConversationDictationTargetValidation>()
            var deleted = false
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetReplyAvailable = { it == null || !deleted },
                    targetReplyDeleted = { it != null && deleted },
                    targetValidator = { _, _ -> membership.await() },
                    targetValidationScope = this,
                )
            val opening = dictationWords(35)
            val earlyWords = "early spoken words"
            startSplitReplyRequest(f, LaterRequestEnd.Words, opening, closing = null, appendTail = false)
            f.platform.tracksCallerAudioDisposal = true
            val buffer = requireNotNull(f.platform.audioBuffer)
            assertEquals(opening, f.controller.recognition.transcript)
            deleted = true
            f.platform.session.callerAudioFeedComplete = false
            f.platform.listener.onResult(earlyWords)
            assertTrue(f.controller.state is ConversationDictationState.Processing)
            assertEquals(0, f.writes)
            assertTrue(buffer.hasPending)

            membership.complete(decision)
            advanceUntilIdle()

            val available = decision == ConversationDictationTargetValidation.Available
            assertEquals(available, buffer.hasPending)
            assertEquals(available, f.controller.canRetryRetainedAudio)
            if (available) {
                assertEquals(opening, f.drafts.getValue(key()).text)
                assertEquals(1, f.writes)
            } else {
                assertReadOnlyRecovery(f, "$opening $earlyWords")
                assertEquals(0, f.writes)
            }
        }

    @Test
    fun chatRemovalWhileMembershipIsPendingKeepsEarlyWordsForCopying() {
        checkFirstSplitRecoveryMembership(FirstSplitFailure.EarlyWordsWhileRemoving)
    }

    /** Leaving the chat preserves a reply deletion already confirmed by its composer. */
    @Test
    fun leavingTheChatAfterReplyDeletionKeepsTheMembershipCheck() {
        checkFirstSplitRecoveryMembership(FirstSplitFailure.TimeoutAfterDetach)
    }

    @Test
    fun completedFinalPieceWaitsForMembershipAfterLeavingTheChat() {
        checkCompletedFinalPieceMembership(ConversationDictationTargetValidation.DefinitelyRemoved)
        checkCompletedFinalPieceMembership(ConversationDictationTargetValidation.Available)
    }

    /** A recording for a second chat cannot take ownership of the first chat's unsaved words. */
    @Test
    fun recordingInAnotherChatKeepsTheCompletedPieceUntilMembershipAnswers() {
        for (decision in ConversationDictationTargetValidation.entries) {
            checkCompletedFinalPieceMembership(decision, PendingMembershipEvent.OtherChatRecording)
        }
    }

    /** Service destruction cannot save a draft while the chat's membership is unknown. */
    @Test
    fun serviceDestructionKeepsTheCompletedPieceUntilMembershipAnswers() {
        for (decision in ConversationDictationTargetValidation.entries) {
            checkCompletedFinalPieceMembership(decision, PendingMembershipEvent.ServiceDestroyed)
        }
    }

    private enum class PendingMembershipEvent {
        None,
        OtherChatRecording,
        ServiceDestroyed,
    }

    private enum class FirstSplitFailure {
        Timeout,
        EarlyWords,
        EarlyWordsWhileRemoving,
        TimeoutAfterDetach,
    }

    /** Drives the original reply into the first split before any words are accepted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkFirstSplitRecoveryMembership(failure: FirstSplitFailure) {
        val removesWhileWaiting = failure == FirstSplitFailure.EarlyWordsWhileRemoving
        val outcomes =
            ConversationDictationTargetValidation.entries.filter {
                !removesWhileWaiting || it == ConversationDictationTargetValidation.Available
            }
        val earlyWords = "early spoken words".takeIf { failure == FirstSplitFailure.EarlyWords || removesWhileWaiting }
        for (decision in outcomes) {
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
                if (earlyWords != null) {
                    f.platform.session.callerAudioFeedComplete = false
                    f.platform.listener.onResult(earlyWords)
                } else {
                    f.scheduler.advanceBy(f.controller.currentAnswerLimitMillis())
                }

                assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Processing)
                assertFalse(f.controller.canRetryRetainedAudio)
                assertTrue(buffer.hasPending)
                assertEquals(0, f.writes)

                if (removesWhileWaiting) {
                    runCurrent()
                    f.controller.onTargetRemoved(ACCOUNT, GROUP)
                }
                membership.complete(decision)
                advanceUntilIdle()

                val available =
                    !removesWhileWaiting && decision != ConversationDictationTargetValidation.DefinitelyRemoved
                assertEquals(available, buffer.hasPending)
                assertEquals(available, f.controller.canRetryRetainedAudio)
                assertFirstSplitRecoveryOutcome(f, available, earlyWords, sessionsBefore)
                assertEquals(0, sendAttempts)
            }
        }
    }

    /** Checks whether the membership decision permits a draft or Retry. */
    private fun assertFirstSplitRecoveryOutcome(
        f: Fixture,
        available: Boolean,
        earlyWords: String?,
        sessionsBefore: Int,
    ) {
        if (!available) {
            if (earlyWords != null) assertReadOnlyRecovery(f, earlyWords)
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(sessionsBefore, f.platform.sessions.size)
            assertEquals(0, f.writes)
        } else if (earlyWords != null) {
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

    /** Finishes every audio piece before driving the membership answer and checking where its words end up. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkCompletedFinalPieceMembership(
        decision: ConversationDictationTargetValidation,
        event: PendingMembershipEvent = PendingMembershipEvent.None,
    ) = runTest {
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        var mounted = true
        var deleted = false
        var sendAttempts = 0
        val f =
            fixture(
                draft = TextFieldValue(""),
                targetReplyAvailable = { reply -> if (mounted) reply == null || !deleted else null },
                targetReplyDeleted = { it != null && mounted && deleted },
                platform = platformWithFollowUpCapture(),
                targetValidator = { _, _ -> membership.await() },
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = {
                    sendAttempts++
                    false
                },
            )
        startSplitReplyRequest(f, LaterRequestEnd.Words, opening = null, closing = null, appendTail = false)
        f.platform.tracksCallerAudioDisposal = true
        answerPieces(f, dictationWords(35), dictationWords(35, 35))
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertTrue(f.controller.recognition.secondHearing.inProgress)
        assertTrue(f.platform.session.callerAudioFullyFed())
        deleted = true
        f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, null, null)
        mounted = false

        f.platform.listener.onResult(dictationWords(35, 70))

        assertFalse(requireNotNull(f.platform.audioBuffer).hasPending)
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Processing)
        assertEquals(0, f.writes)
        applyPendingMembershipEvent(f, event)
        assertEquals(
            GROUP,
            f.controller.state.target
                ?.groupIdHex,
        )
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Processing)
        assertEquals(0, f.writes)
        membership.complete(decision)
        advanceUntilIdle()

        val words = dictationWords(105)
        if (decision == ConversationDictationTargetValidation.DefinitelyRemoved) {
            assertReadOnlyRecovery(f, words)
        } else {
            assertEquals(words, f.drafts.getValue(key()).text)
            assertEquals(1, f.writes)
            if (event == PendingMembershipEvent.OtherChatRecording) {
                assertEquals(
                    "other-chat",
                    f.controller.state.target
                        ?.groupIdHex,
                )
            } else {
                assertDelivered(f, words)
            }
        }
        assertEquals(0, sendAttempts)
        assertFalse(f.controller.canRetryRetainedAudio)
    }

    /** Keeps the real split-audio harness while providing the existing follow-up recorder double. */
    private fun platformWithFollowUpCapture(): FakePlatform =
        object : FakePlatform() {
            private val followUps = FollowUpRecordingPlatform()

            override fun followUpCaptureSupported() = true

            override fun followUpCaptures() = followUps.followUpCaptures()
        }

    /** Injects a competing action before the original chat's membership is known. */
    private fun applyPendingMembershipEvent(
        f: Fixture,
        event: PendingMembershipEvent,
    ) {
        when (event) {
            PendingMembershipEvent.None -> Unit
            PendingMembershipEvent.OtherChatRecording -> {
                f.drafts[ACCOUNT to "other-chat"] = TextFieldValue()
                assertTrue(f.controller.queueDictation(ACCOUNT, "other-chat", null))
                assertTrue(
                    f.controller.asideDeliveries.all
                        .isEmpty(),
                )
            }
            PendingMembershipEvent.ServiceDestroyed -> {
                assertTrue(f.controller.foregroundLease.active)
                f.controller.onDurableServiceDestroyed(requireNotNull(f.controller.notificationSessionToken))
                assertFalse(f.controller.foregroundLease.active)
            }
        }
    }

    private fun assertReadOnlyRecovery(
        f: Fixture,
        words: String,
    ) {
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Failed)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(words, failed.retainedTranscript)
        assertFalse(failed.draftRecovered)
        assertNull(failed.target.replyToMessageIdHex)
        assertEquals(0, f.writes)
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
        appendTail: Boolean = true,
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
        } else if (appendTail) {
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
