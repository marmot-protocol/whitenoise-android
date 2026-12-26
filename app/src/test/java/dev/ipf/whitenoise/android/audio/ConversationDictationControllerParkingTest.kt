package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerParkingTest : ConversationDictationControllerHarness() {
    /** The controller must replace the whole acknowledged span before sending at the original target. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun contextualCorrectionSettlesRealBufferAndSendsOriginalTargetOnlyOnce() =
        runTest {
            val sent = mutableListOf<Triple<String, String, String>>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { accepted ->
                            if (accepted) {
                                sent += Triple(it.accountRef, it.groupIdHex, it.payload)
                                it.onPendingShown()
                            }
                        }
                    },
                )
            val buffer =
                ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, requestBytes = 16, maxBufferedBytes = 24)
            assertTrue(buffer.append(ByteArray(8) { 1 }, 8, hasSpeech = true))
            assertTrue(buffer.append(ByteArray(4) { 2 }, 4, hasSpeech = true))
            buffer.finish()
            f.platform.audioBuffer = buffer
            f.platform.pendingCallerAudio = true
            f.platform.useRealAudioSettlements = true
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.platform.listener.onResult("turn left.")
            f.scheduler.runDelay(500L)
            assertEquals(
                4L,
                f.platform.session
                    .callerAudioRequest()
                    ?.chunk
                    ?.pcm
                    ?.size
                    ?.toLong(),
            )
            f.controller.send()
            f.platform.listener.onResult(" ")
            assertEquals(12, buffer.bufferedBytes)
            f.scheduler.runDelay(50L)
            val replay = requireNotNull(f.platform.session.callerAudioRequest())
            assertEquals(1, replay.replayParts.size)
            assertEquals(
                8,
                replay.replayParts
                    .single()
                    .pcm.size,
            )
            val staleListener = f.platform.listener
            f.platform.listener.onResult("turn right.")
            assertEquals(12, buffer.bufferedBytes)
            advanceUntilIdle()
            assertEquals(listOf(Triple(ACCOUNT, GROUP, "turn right.")), sent)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            staleListener.onResult("duplicate")
            f.controller.send()
            advanceUntilIdle()
            assertEquals(listOf(Triple(ACCOUNT, GROUP, "turn right.")), sent)
        }

    /** Blank finals and provider no-match share one budget for the same audible, unresolved PCM in both modes. */
    @Test
    fun blankAndNoMatchExhaustSameRealBufferInputInLiveAndFinishModes() {
        listOf(false, true).forEach { finishBeforeFailure ->
            val f = fixture(draft = TextFieldValue(""))
            val buffer =
                ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, requestBytes = 16, maxBufferedBytes = 24)
            assertTrue(buffer.append(ByteArray(8) { AUDIBLE_PCM }, 8, hasSpeech = true))
            buffer.finish()
            f.platform.audioBuffer = buffer
            f.platform.pendingCallerAudio = true
            f.platform.useRealAudioSettlements = true
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            if (finishBeforeFailure) f.controller.send()
            f.platform.listener.onResult(" ")
            f.scheduler.runDelay(if (finishBeforeFailure) 50L else 500L)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            f.scheduler.runDelay(if (finishBeforeFailure) 50L else 500L)
            f.platform.listener.onResult(null)
            assertTrue("finish=$finishBeforeFailure", f.controller.state is ConversationDictationState.Failed)
            assertEquals(8, buffer.bufferedBytes)
            assertTrue(buffer.hasPending)
        }
    }

    /** A positive but partly supplied tail can inform draft recovery without settling PCM or sending a prefix. */
    @Test
    fun partialFeedPositiveRetainsPcmAndProvisionalWordsForDraftRecovery() {
        val sent = mutableListOf<String>()
        val f =
            fixture(
                draft = TextFieldValue(""),
                sendTranscriptIfOriginUnchanged = {
                    sent += it.payload
                    true
                },
            )
        val buffer = ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, requestBytes = 16, maxBufferedBytes = 24)
        assertTrue(buffer.append(ByteArray(8) { 1 }, 8, hasSpeech = true))
        assertTrue(buffer.append(ByteArray(4) { 2 }, 4, hasSpeech = true))
        buffer.finish()
        f.platform.audioBuffer = buffer
        f.platform.pendingCallerAudio = true
        f.platform.useRealAudioSettlements = true
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        f.platform.listener.onResult("hello")
        f.scheduler.runDelay(500L)
        f.controller.send()
        f.platform.session.callerAudioFeedComplete = false
        f.platform.listener.onResult("world")
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals("hello world", f.drafts.getValue(key()).text)
        assertEquals(12, buffer.bufferedBytes)
        assertTrue(buffer.hasPending)
        assertTrue(sent.isEmpty())
    }

    /** The reported whole seven-second empty decode can recover from exact closed PCM before warning. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun wholeFinalNoMatchReplaysExactPcmWithoutRecordingAgainAndSendsOnlyCompleteText() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { accepted ->
                            if (accepted) {
                                sent += it.payload
                                it.onPendingShown()
                            }
                        }
                    },
                )
            val pcm = ByteArray(224_636) { (it % 127 + 1).toByte() }
            val buffer = ConversationDictationAudioChunkBuffer(1L)
            assertTrue(buffer.append(pcm, pcm.size, hasSpeech = true))
            buffer.finish()
            f.platform.audioBuffer = buffer
            f.platform.pendingCallerAudio = true
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            val rejected = f.platform.claimedChunks.single()
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertTrue(f.controller.state is ConversationDictationState.Starting)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            assertEquals(pcm.size, buffer.bufferedBytes)
            assertTrue(sent.isEmpty())
            f.scheduler.runDelay(50L)
            val replayed = f.platform.claimedChunks.last()
            assertEquals(rejected.chunkId, replayed.chunkId)
            assertArrayEquals(pcm, replayed.pcm)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            f.platform.listener.onResult("complete spoken message")
            advanceUntilIdle()
            assertEquals(listOf("complete spoken message"), sent)
            assertEquals(0, buffer.bufferedBytes)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Fresh gestures in either chat set the failed recordings aside, and each chat keeps its own. */
    @Test
    fun freshComposerDictationKeepsEveryChatsRecordingWithoutAChoice() {
        val f = fixture(draft = TextFieldValue(""))
        f.platform.allowAudioParking = true
        failRecognizedTail(f, send = false)
        val other = ACCOUNT to "other-kept-chat"
        f.drafts[other] = TextFieldValue("")
        f.controller.requestFreshComposerStart(ACCOUNT, other.second, TextFieldValue(""), null)
        f.platform.pendingCallerAudio = true
        f.scheduler.runDelay(500L)
        f.controller.paste()
        exhaustFinalNoMatch(f)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        f.controller.requestFreshComposerStart(ACCOUNT, GROUP, f.drafts.getValue(key()), null)
        f.scheduler.advanceBy(500L)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, other.second))
        assertEquals(0, f.platform.parkedAudioDiscards)
        assertEquals("first", f.drafts.getValue(key()).text)
        assertEquals(
            GROUP,
            f.controller.state.target
                ?.groupIdHex,
        )
        f.controller.cancel()
    }

    /** A recording that cannot be set aside keeps the controller, and the other chat says where to look. */
    @Test
    fun freshGestureInAnotherChatCannotDiscardUnparkedFailedAudio() {
        val elsewhere = mutableListOf<String>()
        val f = fixture(draft = TextFieldValue(""), onRecoveryElsewhere = { elsewhere.add(it.groupIdHex) })
        failRecognizedTail(f, send = false)
        f.platform.tracksCallerAudioDisposal = true
        val failed = f.controller.state
        val discarded = f.platform.discardedCallerAudio
        val generations = f.platform.sessions.size
        val other = ACCOUNT to "another-chat"
        f.drafts[other] = TextFieldValue("Other draft")
        elsewhere.clear()
        val access = f.controller.requestFreshComposerStart(ACCOUNT, other.second, f.drafts.getValue(other), null)
        assertEquals(ConversationDictationComposerPhase.Protected, access.phase)
        assertEquals(listOf(GROUP), elsewhere)
        assertEquals(failed, f.controller.state)
        assertEquals(discarded, f.platform.discardedCallerAudio)
        assertEquals(generations, f.platform.sessions.size)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("first", f.drafts.getValue(key()).text)
        assertEquals("Other draft", f.drafts.getValue(other).text)
    }

    /** A rejected origin check cannot retire retained audio before a replacement can start. */
    @Test
    fun unavailableOriginFreshGesturePreservesItsKeptTake() {
        var available = true
        val f = fixture(draft = TextFieldValue(""), targetAvailable = { available })
        f.platform.allowAudioParking = true
        failRecognizedTail(f, send = false)
        available = false
        val generations = f.platform.sessions.size
        val access = f.controller.requestFreshComposerStart(ACCOUNT, GROUP, f.drafts.getValue(key()), null)
        assertEquals(ConversationDictationComposerPhase.TargetUnavailable, access.phase)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.parkedAudioDiscards)
        assertEquals(generations, f.platform.sessions.size)
        assertEquals("first", f.drafts.getValue(key()).text)
    }

    /** An unavailable draft save cannot be silently aborted; verified local text can settle safely. */
    @Test
    fun noDialogSettlementPreservesUnsavedWordsUntilTheirDraftWriteSucceeds() {
        var allowWrite = false
        val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { allowWrite })
        failRecognizedTail(f, send = true)
        // This switch models disposal of the failed take, not the placeholder before initial capture.
        f.platform.tracksCallerAudioDisposal = true
        val failed = f.controller.state as ConversationDictationState.Failed
        f.controller.finishFailedToDraft(failed.sessionId)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(f.platform.pendingCallerAudio)
        allowWrite = true
        f.controller.finishFailedToDraft(failed.sessionId)
        assertEquals("first", f.drafts.getValue(key()).text)
        assertTrue("the rest of the recording is still offered", f.platform.pendingCallerAudio)
        assertTrue(f.controller.recoveryHandedToComposer)
        assertFalse(f.controller.completionControlsRequired)
    }

    /** A save completed by the fresh gesture must not become a stale captured draft for the next take. */
    @Test
    fun freshGestureCapturesWordsSavedDuringNoDialogSettlement() {
        var allowWrite = false
        val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { allowWrite })
        failRecognizedTail(f, send = false)
        f.platform.allowAudioParking = true
        assertEquals("", f.drafts.getValue(key()).text)
        allowWrite = true
        f.controller.requestFreshComposerStart(ACCOUNT, GROUP, TextFieldValue(""), null)
        f.scheduler.runDelay(500L)
        assertEquals("first", f.drafts.getValue(key()).text)
        assertEquals(
            "first",
            f.controller.state.target
                ?.capturedDraft
                ?.text,
        )
        f.controller.cancel()
    }

    /** Removing recovery decisions does not make a closing recorder available for a second capture. */
    @Test
    fun noDialogFreshStartWaitsForRealNativeClosure() {
        val f = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        f.platform.deferCallerAudioFinish = true
        failRecognizedTail(f, send = false)
        val generations = f.platform.sessions.size
        f.controller.requestFreshComposerStart(ACCOUNT, GROUP, f.drafts.getValue(key()), null)
        assertEquals(generations, f.platform.sessions.size)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.discardedCallerAudio)
    }

    /** A rejected sealed tail never requires a manual Keep gesture to release other conversations. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun finalNoMatchStaysOfferedAndReleasesOtherChats() =
        runTest {
            for (send in listOf(false, true)) {
                var sends = 0
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            sends++
                            false
                        },
                    )
                f.platform.allowAudioParking = true
                f.platform.pendingCallerAudio = true
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                f.platform.listener.onResult("recognized prefix")
                f.scheduler.runDelay(500L)
                if (send) f.controller.send() else f.controller.paste()
                f.platform.session.callerAudioFinalChunk = true
                val oldListener = f.platform.listener
                exhaustFinalNoMatch(f)
                advanceUntilIdle()

                assertEquals(0, sends)
                assertEquals("recognized prefix", f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Failed)
                assertTrue(f.controller.hasDurableSession)
                assertFalse(f.controller.completionControlsRequired)
                assertFalse(f.controller.foregroundMicrophoneRequired)
                val retained = f.controller.composerAccess(ACCOUNT, GROUP)
                assertEquals(ConversationDictationComposerPhase.RemainingAudio, retained.phase)
                assertTrue(f.controller.canRetryComposerAudio(retained))
                val other = ACCOUNT to "another-chat"
                f.drafts[other] = TextFieldValue("Other draft")
                assertEquals(
                    ConversationDictationComposerPhase.Ready,
                    f.controller.composerAccess(ACCOUNT, other.second).phase,
                )
                f.controller.requestFreshComposerStart(ACCOUNT, other.second, f.drafts.getValue(other), null)
                f.scheduler.runDelay(500L)
                val replacement = f.controller.state
                assertEquals(other.second, replacement.target?.groupIdHex)
                assertTrue(f.controller.hasDurableSession)
                oldListener.onResult("late text")
                oldListener.onError(ConversationDictationFailure.NoMatch)
                assertEquals(replacement, f.controller.state)
                assertEquals("Other draft", f.drafts.getValue(other).text)
                f.controller.cancel()
                f.controller.retryComposerAudio(retained)
                f.scheduler.advanceBy(500L)
                f.platform.pendingCallerAudio = false
                f.platform.listener.onResult("recovered tail")
                advanceUntilIdle()
                assertEquals("recognized prefix recovered tail", f.drafts.getValue(key()).text)
                assertEquals("Other draft", f.drafts.getValue(other).text)
                assertEquals(0, sends)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
            }
        }

    /** Closure, not elapsed time or recognizer destruction, lets another chat take the controller. */
    @Test
    fun settingAsideWaitsForNativeClosureAndRejectsItsLateCallback() {
        val f = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        f.platform.allowAudioParking = true
        f.platform.deferCallerAudioFinish = true
        failRecognizedTail(f, send = false)
        val other = ACCOUNT to "other-chat"
        f.drafts[other] = TextFieldValue("")
        f.controller.requestFreshComposerStart(ACCOUNT, other.second, f.drafts.getValue(other), null)
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.foregroundMicrophoneRequired)
        val close = requireNotNull(f.platform.callerAudioFinishCallback)
        f.platform.deferCallerAudioFinish = false
        close()
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        f.controller.requestFreshComposerStart(ACCOUNT, other.second, f.drafts.getValue(other), null)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        f.scheduler.runDelay(500L)
        val replacement = f.controller.state
        assertTrue(f.controller.foregroundMicrophoneRequired)
        close()
        assertEquals(replacement, f.controller.state)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
    }

    /** Foreground refresh must not disarm the outstanding native closure or its recovery transfer. */
    @Test
    fun delayedClosureStillOffersAnEmptyFailureAfterForegroundRefresh() {
        val f = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        f.platform.allowAudioParking = true
        f.platform.pendingCallerAudio = true
        f.platform.deferCallerAudioFinish = true
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        val oldSnapshot = f.controller.state
        val close = requireNotNull(f.platform.callerAudioFinishCallback)
        f.controller.onAppForegrounded()
        assertEquals(oldSnapshot, f.controller.state)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.platform.deferCallerAudioFinish = false
        close()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.completionControlsRequired)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.canRetryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP)))
        assertEquals("", f.drafts.getValue(key()).text)
    }

    /** Unsaved words keep the capsule until an accepted later write lets the composer take the recording over. */
    @Test
    fun recordingStaysProtectedUntilARejectedDraftWriteRecovers() {
        var allowWrite = false
        val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { allowWrite })
        f.platform.allowAudioParking = true
        failRecognizedTail(f, send = false)
        assertTrue(f.controller.completionControlsRequired)
        assertFalse(f.controller.recoveryHandedToComposer)
        assertTrue(f.platform.pendingCallerAudio)
        allowWrite = true
        f.controller.onAppForegrounded()
        assertFalse(f.controller.completionControlsRequired)
        assertTrue(f.controller.recoveryHandedToComposer)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("first", f.drafts.getValue(key()).text)
        f.controller.onAppForegrounded()
        assertEquals(1, f.writes)
    }

    /** An unknown PCM read is not permission to park or cancel the original recording. */
    @Test
    fun unavailableAudioStateRefusesBothAutomaticAndExplicitParking() {
        val f = fixture(draft = TextFieldValue(""))
        failRecognizedTail(f, send = false)
        val failed = f.controller.state
        f.platform.allowAudioParking = true
        f.platform.callerAudioStateFailure = IllegalStateException("state unavailable")
        f.controller.onAppForegrounded()
        assertEquals(failed, f.controller.state)
        assertFalse(f.controller.keepComposerAudioForLater(f.controller.composerAccess(ACCOUNT, GROUP)))
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.platform.pendingCallerAudio)
    }

    /** A full bounded recovery store preserves every prior slot and the refused fifth owner. */
    @Test
    fun fullRecoveryCapacityNeverEvictsARecordingAndRefusesTheNextDictation() {
        val elsewhere = mutableListOf<String>()
        val f = fixture(draft = TextFieldValue(""), onRecoveryElsewhere = { elsewhere.add(it.groupIdHex) })
        f.platform.allowAudioParking = true
        repeat(4) { index ->
            val group = "kept-$index"
            f.drafts[ACCOUNT to group] = TextFieldValue("")
            f.platform.pendingCallerAudio = true
            assertTrue(f.controller.requestStart(ACCOUNT, group, TextFieldValue("")))
            if (index > 0) f.scheduler.runDelay(500L)
            f.controller.paste()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            assertTrue(f.controller.settleCurrentFailure())
            assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, group))
        }
        failRecognizedTail(f, send = false)
        elsewhere.clear()
        val refused = f.controller.requestFreshComposerStart(ACCOUNT, "kept-0", TextFieldValue(""), null)
        assertEquals(ConversationDictationComposerPhase.OtherConversation, refused.phase)
        assertEquals(listOf(GROUP), elsewhere)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(f.platform.pendingCallerAudio)
        repeat(4) { assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, "kept-$it")) }
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
    }

    /** A terminal diagnostic with no capture or recovery data cannot lock another chat's Dictate gesture. */
    @Test
    fun emptyClosedFailureDoesNotBlockAnotherComposer() {
        val f = fixture(draft = TextFieldValue(""))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onError(ConversationDictationFailure.Unknown)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        val other = ACCOUNT to "another-chat"
        f.drafts[other] = TextFieldValue("Other draft")
        assertEquals(
            ConversationDictationComposerPhase.Ready,
            f.controller.composerAccess(ACCOUNT, other.second).phase,
        )
        f.controller.requestComposerStart(ACCOUNT, other.second, f.drafts.getValue(other), null)
        f.scheduler.runDelay(500L)
        assertEquals(
            other.second,
            f.controller.state.target
                ?.groupIdHex,
        )
        assertEquals("Other draft", f.drafts.getValue(other).text)
    }

    /** Keeping failed PCM releases the active slot, while the origin still owns its recoverable tail. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun keepForLaterAllowsAnotherChatAndResumesOnlyTheOriginalRecording() =
        runTest {
            val f = fixture(draft = TextFieldValue(""), targetValidationScope = this)
            failRecognizedTail(f, send = true)
            f.platform.allowAudioParking = true
            val access = f.controller.composerAccess(ACCOUNT, "other-group")
            assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
            assertTrue(f.controller.keepComposerAudioForLater(access))
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertFalse(f.controller.hasDurableSession)
            assertEquals("first", f.drafts.getValue(key()).text)
            val other = ACCOUNT to "other-group"
            f.drafts[other] = TextFieldValue("")
            assertTrue(f.controller.requestStart(ACCOUNT, other.second, f.drafts.getValue(other)))
            f.scheduler.runDelay(500L)
            val active = f.controller.state.sessionId
            assertFalse(f.controller.keepComposerAudioForLater(access))
            f.controller.retryComposerAudio(access)
            assertEquals(active, f.controller.state.sessionId)
            f.controller.paste()
            f.platform.listener.onResult("new recording")
            advanceUntilIdle()
            assertEquals("new recording", f.drafts.getValue(other).text)
            val retained = f.controller.composerAccess(ACCOUNT, GROUP)
            assertEquals(ConversationDictationComposerPhase.RemainingAudio, retained.phase)
            assertTrue(f.controller.canRetryComposerAudio(retained))
            f.controller.retryComposerAudio(retained)
            f.scheduler.advanceBy(500L)
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("last half sentence")
            advanceUntilIdle()
            assertEquals("first last half sentence", f.drafts.getValue(key()).text)
            assertEquals("new recording", f.drafts.getValue(other).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Another chat's removal cannot mark a kept recording's still-available origin as removed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun keptAudioRetryDoesNotInheritAnotherChatsRemoval() =
        runTest {
            val f = fixture(draft = TextFieldValue(""), targetValidationScope = this)
            failRecognizedTail(f, send = false)
            f.platform.allowAudioParking = true
            val kept = f.controller.composerAccess(ACCOUNT, GROUP)
            assertTrue(f.controller.keepComposerAudioForLater(kept))
            val other = ACCOUNT to "removed-group"
            f.drafts[other] = TextFieldValue("")
            assertTrue(f.controller.requestStart(ACCOUNT, other.second, f.drafts.getValue(other)))
            f.scheduler.runDelay(500L)
            f.controller.onTargetRemoved(ACCOUNT, other.second)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertTrue(f.controller.canRetryComposerAudio(kept))
            f.controller.retryComposerAudio(kept)
            f.scheduler.advanceBy(500L)
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("recovered tail")
            advanceUntilIdle()
            assertEquals("first recovered tail", f.drafts.getValue(key()).text)
            assertEquals("", f.drafts.getValue(other).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** A panel from another chat may keep the recording, but cannot retry or discard its PCM. */
    @Test
    fun anotherChatCannotRetryOrDiscardTheOriginRecording() {
        val f = fixture(draft = TextFieldValue(""))
        failRecognizedTail(f, send = false)
        val failed = f.controller.state
        val access = f.controller.composerAccess(ACCOUNT, "other-group")
        assertEquals(ConversationDictationComposerPhase.Ready, access.phase)
        assertFalse(f.controller.canRetryComposerAudio(access))
        f.controller.retryComposerAudio(access)
        f.controller.discardComposerAudio(access)
        assertEquals(failed, f.controller.state)
        assertTrue(f.platform.pendingCallerAudio)
    }

    /** A set-aside recording keeps its own receipt, and a Retry that cannot trade places changes neither chat. */
    @Test
    fun parkedOriginNeverActsOnAnotherFailedRecording() {
        val f = fixture(draft = TextFieldValue(""))
        failRecognizedTail(f, send = false)
        f.platform.allowAudioParking = true
        val original = f.controller.composerAccess(ACCOUNT, GROUP)
        assertTrue(f.controller.keepComposerAudioForLater(original))
        val other = ACCOUNT to "other-group"
        f.drafts[other] = TextFieldValue("")
        f.platform.pendingCallerAudio = true
        assertTrue(f.controller.requestStart(ACCOUNT, other.second, f.drafts.getValue(other)))
        f.scheduler.runDelay(500L)
        f.controller.paste()
        f.platform.allowAudioParking = false
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        val failedOther = f.controller.state
        val parked = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(original.sessionId, parked.sessionId)
        f.controller.retryComposerAudio(parked)
        assertFalse(f.controller.keepComposerAudioForLater(parked))
        assertEquals(failedOther, f.controller.state)
        assertTrue(f.platform.pendingCallerAudio)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        f.controller.discardComposerAudio(parked)
        assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertEquals(1, f.platform.parkedAudioDiscards)
        assertEquals(failedOther, f.controller.state)
        assertTrue(f.platform.pendingCallerAudio)
    }

    /** Removing the origin or signing its account out retires its private PCM and frees the recovery slot. */
    @Test
    fun removedOriginsDiscardTheirParkedAudio() {
        for (removeAccount in listOf(false, true)) {
            val f = fixture(draft = TextFieldValue(""))
            failRecognizedTail(f, send = false)
            f.platform.allowAudioParking = true
            val access = f.controller.composerAccess(ACCOUNT, GROUP)
            assertTrue(f.controller.keepComposerAudioForLater(access))
            if (removeAccount) {
                f.controller.onAccountUnavailable(ACCOUNT)
            } else {
                f.controller.onTargetRemoved(ACCOUNT, GROUP)
            }
            assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
            assertEquals(1, f.platform.parkedAudioDiscards)
            assertFalse(f.controller.canRetryComposerAudio(access))
        }
    }

    /** Failed parking cannot clear ownership, erase PCM, or permit a replacement recording. */
    @Test
    fun keepForLaterRefusesAnUnavailableAudioTransfer() {
        val f = fixture(draft = TextFieldValue(""))
        failRecognizedTail(f, send = true)
        val failed = f.controller.state
        assertFalse(f.controller.keepComposerAudioForLater(f.controller.composerAccess(ACCOUNT, GROUP)))
        assertEquals(failed, f.controller.state)
        assertTrue(f.platform.pendingCallerAudio)
        assertFalse(f.controller.requestStart(ACCOUNT, "other", TextFieldValue("")))
    }
}
