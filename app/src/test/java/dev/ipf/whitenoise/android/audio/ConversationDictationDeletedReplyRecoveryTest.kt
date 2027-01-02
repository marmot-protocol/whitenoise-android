package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.REPLY_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MountedConversationControllers
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.lostReplyTarget
import dev.ipf.whitenoise.android.state.resolveConversationDictationReplyTarget
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationRecovery
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureRecovery
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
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

/** A missing reply can keep the chat draft and any remaining audio without sending it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationDeletedReplyRecoveryTest : ConversationDictationRecordedAudioHarness() {
    /** A failure before capture can start again while the old reply is still selected or after it is cleared. */
    @Test
    fun retryOfAnEmptyFailureRestartsAfterTheReplyIsDeleted() {
        for (replyCleared in listOf(false, true)) {
            val chat = mountedTarget(editing = false)
            val f = failedReplyDictation(chat)
            val sessionsBefore = f.platform.sessions.size
            if (replyCleared) {
                val capturesBefore = f.platform.captureSessionsStarted
                chat.replyingTo = timelineAppMessage("cd".repeat(32))
                f.controller.retry()
                assertTrue(f.controller.state is ConversationDictationState.Failed)
                assertEquals(capturesBefore, f.platform.captureSessionsStarted)
            }
            chat.replyingTo = if (replyCleared) null else timelineAppMessage(REPLY_MESSAGE_ID)

            f.controller.retry()

            val starting = f.controller.state
            assertTrue("replyCleared=$replyCleared, state=$starting", starting is ConversationDictationState.Starting)
            assertEquals(chat.replyingTo?.messageIdHex, starting.target?.replyToMessageIdHex)
            f.scheduler.advanceBy(RESTART_MILLIS - 1)
            assertEquals(sessionsBefore, f.platform.sessions.size)
            f.scheduler.advanceBy(1)
            assertEquals(sessionsBefore + 1, f.platform.sessions.size)
            pasteRecoveredWords(f)
            chat.onCleared()
        }
    }

    /** A new reply selected while plain Retry waits cannot open the voice provider for the stale target. */
    @Test
    fun selectingAnotherReplyWhilePlainRetryWaitsPreventsProviderLaunch() {
        val chat = mountedTarget(editing = false)
        val platform = FakePlatform(deferActivityReadiness = true)
        val f = failedReplyDictation(chat, platform = platform)
        chat.replyingTo = null
        platform.callerAudio = ConversationDictationCallerAudioRequirement.Unsupported

        f.controller.retry()
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        chat.replyingTo = timelineAppMessage("cd".repeat(32))
        platform.activityReadinessCallback(true)

        assertFalse(f.controller.beginProviderActivityLaunch(f.controller.providerActivityRequestId))
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.Unknown, failed.reason)
        chat.onCleared()
    }

    @Test
    fun detachingAnOlderComposerLetsTheCurrentReplyRetryStart() {
        val older = mountedTarget(editing = false)
        val current = mountedTarget(editing = false)
        val mounts = MountedConversationControllers()
        mounts.attach(older)
        mounts.attach(current)
        val f = failedReplyDictation(current, mounted = mounts.snapshot())
        current.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
        older.replyingTo = timelineAppMessage("cd".repeat(32))
        f.platform.speechModel = null
        val sessionsBefore = f.platform.sessions.size

        f.controller.retry()
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        mounts.detach(older) { detached ->
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, detached.replyingTo?.messageIdHex, null)
        }
        f.platform.speechModelQuestions.last()(OfflineSpeechModelReadiness.Ready)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(sessionsBefore + 1, f.platform.sessions.size)
        assertEquals(
            REPLY_MESSAGE_ID,
            f.controller.state.target
                ?.replyToMessageIdHex,
        )
        older.onCleared()
        current.onCleared()
    }

    /** Clearing the old reply during startup leaves Retry available in the plain composer. */
    @Test
    fun clearingADeletedReplyWhileRetryStartsKeepsTheFailure() {
        val chat = mountedTarget(editing = false)
        var microphoneStarts = 0
        val f = failedReplyDictation(chat, onBeforeRecognition = { microphoneStarts++ })
        chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
        val sessionsBefore = f.platform.sessions.size
        val capturesBefore = microphoneStarts

        f.controller.retry()
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        f.scheduler.advanceBy(RESTART_MILLIS - 1)
        assertEquals(sessionsBefore, f.platform.sessions.size)
        chat.replyingTo = null
        f.scheduler.advanceBy(1)

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.Unknown, failed.reason)
        assertEquals(sessionsBefore, f.platform.sessions.size)
        assertEquals(capturesBefore, microphoneStarts)
        f.controller.retry()
        assertEquals(sessionsBefore + 1, f.platform.sessions.size)
        assertNull(
            f.controller.state.target
                ?.replyToMessageIdHex,
        )
        pasteRecoveredWords(f)
        chat.onCleared()
    }

    /** A reply cleared before leaving the screen cannot come back after a delayed model answer. */
    @Test
    fun detachingAfterClearingTheReplyKeepsRetryWhenTheModelAnswers() {
        for (answer in listOf(OfflineSpeechModelReadiness.Ready, OfflineSpeechModelReadiness.SetupNeeded)) {
            val chat = mountedTarget(editing = false)
            val mounted = mutableListOf(chat)
            val f = failedReplyDictation(chat, mounted = mounted)
            chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            f.platform.speechModel = null
            val sessionsBefore = f.platform.sessions.size

            f.controller.retry()
            assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
            chat.replyingTo = null
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, null, null)
            mounted.clear()
            f.platform.speechModelQuestions.last()(answer)
            f.scheduler.advanceBy(RESTART_MILLIS)

            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.Unknown, failed.reason)
            assertEquals(sessionsBefore, f.platform.sessions.size)
            chat.onCleared()
        }
    }

    /** Clearing the reply during readiness or before the Android launch claim keeps the original Retry. */
    @Test
    fun clearingTheReplyPreventsProviderActivityLaunch() {
        for (clearBeforeReady in listOf(false, true)) {
            val chat = mountedTarget(editing = false)
            val platform = FakePlatform(deferActivityReadiness = true)
            val f = failedReplyDictation(chat, platform = platform)
            chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            platform.callerAudio = ConversationDictationCallerAudioRequirement.Unsupported

            f.controller.retry()
            assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
            if (clearBeforeReady) chat.replyingTo = null
            platform.activityReadinessCallback(true)
            if (!clearBeforeReady) {
                assertTrue(f.controller.state is ConversationDictationState.ProviderActivityRequired)
                chat.replyingTo = null
            }

            assertFalse(f.controller.beginProviderActivityLaunch(f.controller.providerActivityRequestId))
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.Unknown, failed.reason)
            chat.onCleared()
        }
    }

    /** Deferred provider discovery must not arm a microphone retry after the reply was cleared. */
    @Test
    fun clearingTheReplyWhileDiscoveringAMutedProviderKeepsRetry() {
        val chat = mountedTarget(editing = false)
        var deferPreparation = false
        var prepared: ((Boolean) -> Unit)? = null
        val platform =
            object : FakePlatform(nativeUnblockSupported = true) {
                override fun prepareProviderSelectionAsync(onPrepared: (Boolean) -> Unit) =
                    if (deferPreparation) {
                        prepared = onPrepared
                        ConversationDictationTimeoutHandle {}
                    } else {
                        super.prepareProviderSelectionAsync(onPrepared)
                    }
            }
        val f = failedReplyDictation(chat, platform = platform)
        chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
        deferPreparation = true
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted
        val sessionsBefore = platform.sessions.size

        f.controller.retry()
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        chat.replyingTo = null
        checkNotNull(prepared)(true)
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted
        platform.nativeChanged?.invoke()
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(0, platform.nativeRequests)
        assertEquals(sessionsBefore, platform.sessions.size)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.Unknown, failed.reason)
        chat.onCleared()
    }

    /** Unmuting after the originating reply was cleared leaves capture up to another Retry tap. */
    @Test
    fun unmutingAfterClearingTheReplyDoesNotStartCapture() {
        val chat = mountedTarget(editing = false)
        val platform = FakePlatform(nativeUnblockSupported = true)
        val f = failedReplyDictation(chat, platform = platform)
        chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted
        val sessionsBefore = platform.sessions.size

        f.controller.retry()
        assertEquals(1, platform.nativeRequests)
        chat.replyingTo = null
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted
        checkNotNull(platform.nativeChanged)()
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(sessionsBefore, platform.sessions.size)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        f.controller.retry()
        assertEquals(sessionsBefore + 1, platform.sessions.size)
        pasteRecoveredWords(f)
        chat.onCleared()
    }

    private fun failedReplyDictation(
        chat: ConversationController,
        platform: FakePlatform = FakePlatform(),
        mounted: List<ConversationController> = listOf(chat),
        onBeforeRecognition: (ConversationDictationTarget) -> Unit = {},
    ): Fixture {
        val draft = TextFieldValue("Draft", TextRange(5))
        val f =
            fixture(
                draft = draft,
                platform = platform,
                onBeforeRecognition = onBeforeRecognition,
                targetReplyAvailable = { reply ->
                    resolveConversationDictationReplyTarget(mounted, ACCOUNT, GROUP, reply).available
                },
                targetReplyDeleted = chat::lostReplyTarget,
            )
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, draft, REPLY_MESSAGE_ID))
        f.platform.listener.onError(ConversationDictationFailure.Unknown)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertNull(failed.retainedTranscript)
        assertEquals(ConversationDictationRecovery.Retry, dictationFailureRecovery(failed.reason))
        removeMountedMessage(chat)
        return f
    }

    private fun pasteRecoveredWords(f: Fixture) {
        f.platform.listener.onReady()
        f.controller.paste()
        f.platform.listener.onResult("hello")
        assertEquals("Draft hello", f.drafts.getValue(key()).text)
        assertEquals(1, f.writes)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
    }

    /** A reply cleared by the timeline leaves the same recording and its plain draft available. */
    @Test
    fun deletingTheMountedReplyKeepsTheRecordingAndPastesBothParts() {
        val chat = mountedTarget(editing = false)
        val f =
            recording(dictationSpeech(12), replyTo = REPLY_MESSAGE_ID, replyDeleted = chat::lostReplyTarget) { reply ->
                resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, reply).available
            }
        val session = f.controller.state.sessionId
        val captures = f.platform.captureSessionsStarted
        val providers = f.platform.sessions.size
        val first = dictationWords(30)
        val second = dictationWords(20, 30)
        capture(f, dictationSpeech(5))
        f.platform.audioBuffer!!.sealCurrentIfAtLeast(2)

        removeMountedMessage(chat)
        // Model the timeline clearing the mounted reply when it removes the message.
        chat.replyingTo = null
        f.platform.listener.onResult(first)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(session, f.controller.state.sessionId)
        assertEquals(captures, f.platform.captureSessionsStarted)
        assertEquals(providers + 1, f.platform.sessions.size)
        finish(f)
        f.platform.listener.onResult(second)
        assertDelivered(f, "$first $second")
        assertEquals(1, f.writes)
        chat.onCleared()
    }

    /** Deleting the reply while the last piece is still playing leaves the next chunk for Retry. */
    @Test
    fun deletingTheReplyDuringTheLastPieceLeavesLaterAudioForRetry() {
        val chat = mountedTarget(editing = false)
        val f =
            recording(
                dictationSpeech(60),
                replyTo = REPLY_MESSAGE_ID,
                replyDeleted = chat::lostReplyTarget,
            ) {
                val reply = resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, REPLY_MESSAGE_ID)
                reply.available == true
            }
        val laterAudio = dictationSpeech(15)
        capture(f, laterAudio)
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), dictationWords(35, 35))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val asked = f.platform.sessions.size

        removeMountedMessage(chat)
        f.platform.listener.onResult(dictationWords(35, 70))
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(dictationWords(105), assertKeptForRetry(f).retainedTranscript)
        assertEquals(asked, f.platform.sessions.size)
        assertEquals(laterAudio.size, f.platform.audioBuffer!!.bufferedBytes)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(25, 105))
        assertDelivered(f, dictationWords(130))
        chat.onCleared()
    }

    /** A deleted reply with audio left waits for membership before saving its recognized words. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun deletingTheReplyWithAudioLeftDoesNotWriteToARemovedChat() =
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
            f.platform.audioBuffer = continuousBuffer()
            f.platform.pendingCallerAudio = true
            f.platform.useRealAudioSettlements = true
            capture(f, dictationSpeech(60))
            f.platform.audioBuffer!!.sealCurrentIfAtLeast(2)
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), REPLY_MESSAGE_ID))
            f.platform.listener.onReady()
            capture(f, dictationSpeech(15))
            finish(f, ConversationDictationDeliveryMode.SendOnFinish)
            f.platform.listener.onResult("w100000 w100001")
            answerPieces(f, dictationWords(35), dictationWords(35, 35))
            f.scheduler.advanceBy(RESTART_MILLIS)

            deleted = true
            f.platform.listener.onResult(dictationWords(35, 70))
            f.controller.paste()
            assertTrue(f.controller.state is ConversationDictationState.Processing)
            assertEquals(0, f.writes)

            membership.complete(ConversationDictationTargetValidation.DefinitelyRemoved)
            advanceUntilIdle()

            val failed = f.controller.state as ConversationDictationState.Failed
            assertNull(failed.target.replyToMessageIdHex)
            assertEquals(dictationWords(105), failed.retainedTranscript)
            assertFalse(failed.draftRecovered)
            assertEquals(0, f.writes)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requeuingAnOpeningGapAfterReplyDeletionWaitsForMembershipBeforeWriting() {
        val outcomes =
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Available,
            )
        for (result in outcomes) {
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
                f.platform.audioBuffer = continuousBuffer()
                f.platform.pendingCallerAudio = true
                f.platform.useRealAudioSettlements = true
                capture(f, dictationSpeech(60))
                f.platform.audioBuffer!!.sealCurrentIfAtLeast(2)
                assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), REPLY_MESSAGE_ID))
                f.platform.listener.onReady()
                val shared = "start the morning meeting right now"
                val first = "$shared before lunch"
                val second = "$shared with the revised agenda"
                val last = "bring the printed copies for the whole team"
                finish(f, ConversationDictationDeliveryMode.SendOnFinish)
                f.platform.listener.onResult(first)
                answerPieces(f, null, null, null, second)
                f.scheduler.advanceBy(RESTART_MILLIS)

                deleted = true
                f.platform.listener.onResult(last)
                assertTrue(f.controller.state is ConversationDictationState.Processing)
                assertEquals(0, f.writes)
                assertTrue(f.platform.audioBuffer!!.hasPending)

                membership.complete(result)
                advanceUntilIdle()

                val failed = f.controller.state as ConversationDictationState.Failed
                val kept = checkNotNull(failed.retainedTranscript)
                assertTrue(conversationDictationKeepsWords(kept, first))
                assertTrue(conversationDictationKeepsWords(kept, "$second $last"))
                assertNull(failed.target.replyToMessageIdHex)
                val available = result == ConversationDictationTargetValidation.Available
                assertEquals(available, failed.draftRecovered)
                assertEquals(if (available) 1 else 0, f.writes)
                if (available) {
                    assertEquals(kept, f.drafts.getValue(key()).text)
                    assertTrue(f.platform.audioBuffer!!.hasPending)
                    assertTrue(f.controller.canRetryRetainedAudio)
                }
            }
        }
    }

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

    private fun startSplitReplyRequest(
        f: Fixture,
        ending: LaterRequestEnd,
        opening: String,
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
        if (closing == null) {
            answerPieces(f, opening)
        } else {
            answerPieces(f, opening, null, null, null, closing)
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

    /** A deleted reply is refused before transport, and the transcript is written and announced once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendToADeletedReplySavesTheTranscriptOnceAndShowsTheNotice() =
        runTest {
            for (clearReply in listOf(false, true)) {
                val draft = if (clearReply) "Draft" else ""
                val chat = mountedTarget(editing = false)
                var sendAttempts = 0
                var notices = 0
                val f =
                    fixture(
                        draft = TextFieldValue(draft, TextRange(draft.length)),
                        targetReplyAvailable = { reply ->
                            resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, reply).available
                        },
                        targetReplyDeleted = chat::lostReplyTarget,
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            sendAttempts++
                            true
                        },
                        onSendBlocked = { notices++ },
                    )
                assertTrue(f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID))
                f.platform.listener.onReady()
                f.controller.send()
                if (clearReply) {
                    removeMountedMessage(chat)
                    chat.replyingTo = null
                } else {
                    chat.deletedMessageIds += REPLY_MESSAGE_ID
                }
                f.platform.listener.onResult("hello")
                advanceUntilIdle()

                assertEquals(0, sendAttempts)
                assertEquals(1, notices)
                val expected = listOf(draft, "hello").filter(String::isNotEmpty).joinToString(" ")
                assertEquals(expected, f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
                chat.onCleared()
            }
        }

    /** When timeline deletion closes an edit, its words and the remaining audio move to the chat draft. */
    @Test
    fun closingADeletedMountedEditKeepsTheDraftAndUnheardAudio() {
        val chat = mountedTarget(editing = true)
        val f = recording(dictationSpeech(12), mountedEdit = chat.unsavedEdits)
        capture(f, dictationSpeech(12))
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        val recognized = dictationWords(24)
        f.platform.listener.onResult(recognized)

        removeMountedMessage(chat)
        chat.unsavedEdits.messageId = null
        f.controller.endMessageEditDictation(
            ACCOUNT,
            GROUP,
            REPLY_MESSAGE_ID,
            endedByUser = false,
            messageDeleted = true,
        )

        val failed = assertKeptForRetry(f)
        assertNull(failed.target.editingMessageId)
        assertEquals(recognized, f.drafts.getValue(key()).text)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(24, 24))
        assertDelivered(f, dictationWords(48))
        chat.onCleared()
    }

    /** The saved prefix belongs to the same draft when Retry drops a reply that disappeared during recovery. */
    @Test
    fun retryAfterAReplyIsDeletedKeepsTheAlreadySavedWordsOnce() {
        val chat = mountedTarget(editing = false)
        val f = recording(dictationSpeech(60), replyTo = REPLY_MESSAGE_ID, replyDeleted = chat::lostReplyTarget)
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), null, null, null)
        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        assertEquals(dictationWords(35), f.drafts.getValue(key()).text)

        removeMountedMessage(chat)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
        chat.onCleared()
    }
}

internal fun mountedTarget(editing: Boolean): ConversationController {
    val chat =
        ConversationController(
            appState = conversationAppState(ACCOUNT),
            initialGroup = conversationTimelineTestGroup().copy(groupIdHex = GROUP),
            accountRefOverride = ACCOUNT,
        )
    val message = timelineRecord(messageId = REPLY_MESSAGE_ID, timelineAt = 1uL)
    val upsert = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, message)
    chat.testApplyLiveTimelineChanges(listOf(upsert))
    if (editing) {
        chat.beginMessageEdit(REPLY_MESSAGE_ID)
        ComposerTextState(TextFieldValue(""), unsavedEdits = chat.unsavedEdits).beginEdit(REPLY_MESSAGE_ID, "hello")
    } else {
        chat.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
    }
    return chat
}

internal fun removeMountedMessage(chat: ConversationController) {
    val removal = TimelineMessageChangeFfi.Remove(REPLY_MESSAGE_ID, TimelineRemoveReasonFfi.PRUNED)
    chat.testApplyLiveTimelineChanges(listOf(removal))
}
