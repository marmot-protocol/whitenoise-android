package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerTargetProbeTest : ConversationDictationControllerHarness() {
    /** A service that never promotes has a finite deadline and releases ownership once. */
    @Test
    fun missingPromotionTimesOutWithoutOpeningMicrophone() {
        var stops = 0
        val (f, ready) = deferredPromotionFixture(stopDurableSession = { stops++ })
        f.start()
        f.scheduler.advanceBy(2_999L)
        assertTrue(f.isStarting)
        assertTrue(f.platform.sessions.isEmpty())
        f.scheduler.advanceBy(1L)
        f.assertFailed(reason = ConversationDictationFailure.TimedOut)
        ready()
        f.controller.cancel()
        assertEquals(1, stops)
        assertTrue(f.platform.sessions.isEmpty())
    }

    /** Cancel/Paste/Send during startup never briefly opens capture or writes an empty result. */
    @Test
    fun completionDuringPromotionDisarmsPendingCapture() {
        listOf<(ConversationDictationController) -> Unit>(
            ConversationDictationController::cancel,
            ConversationDictationController::paste,
            ConversationDictationController::send,
        ).forEach { complete ->
            var stops = 0
            val (f, ready) = deferredPromotionFixture(stopDurableSession = { stops++ })
            f.start()
            complete(f.controller)
            ready()
            assertTrue(f.platform.sessions.isEmpty())
            assertFalse(f.controller.hasDurableSession)
            assertEquals(0, f.writes)
            assertEquals("Keep", f.text)
            assertEquals(1, stops)
        }
    }

    /** Permissions, target ownership, and provider availability are fresh after the async wait. */
    @Test
    fun promotionRechecksRevokedAccessTargetAndProvider() {
        listOf("permission", "target", "provider").forEach { revoked ->
            var availableTarget = true
            val (f, ready) = deferredPromotionFixture(targetAvailable = { availableTarget })
            f.start()
            when (revoked) {
                "permission" -> f.platform.hasPermission = false
                "target" -> availableTarget = false
                "provider" -> f.platform.available = false
            }
            ready()
            assertTrue(f.platform.sessions.isEmpty())
            assertFalse(f.controller.hasDurableSession)
            assertFalse(f.controller.ownsMicrophone)
        }
    }

    @Test
    fun duplicateStartForTheSameTargetAndModeIsRejectedWithoutRestarting() {
        val f = fixture(draft = draftOf("Source", atEnd = true))
        assertTrue(f.start())
        val session = f.platform.session
        assertFalse(f.start())
        assertTrue(f.controller.isOwnedBy(ACCOUNT, GROUP))
        assertTrue(f.platform.session === session)
        assertEquals(0, session.destroyCalls)
    }

    @Test
    fun conversationIdentityIsCaseInsensitiveAcrossOwnershipAndRemoval() {
        val f = fixture(draft = draftOf("Source", atEnd = true))
        f.start()
        val session = f.platform.session

        assertTrue(f.controller.isOwnedBy(ACCOUNT.uppercase(), GROUP.uppercase()))
        assertFalse(f.controller.requestStart(ACCOUNT.uppercase(), GROUP.uppercase(), f.drafts.getValue(key())))
        assertTrue(f.platform.session === session)

        f.controller.onTargetRemoved(ACCOUNT.uppercase(), GROUP.uppercase())
        assertTrue(f.isIdle)
        assertEquals(1, session.cancelCalls)
    }

    @Test
    fun differentTargetReplacesActiveGenerationAndRejectsItsLateCallbacks() {
        val f = fixture(draft = draftOf("Source", atEnd = true))
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = draftOf("Other", atEnd = true)
        f.start()
        val firstListener = f.platform.listener
        val firstSession = f.platform.session

        assertTrue(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        f.scheduler.runDelay(500L)
        val secondListener = f.platform.listener
        firstListener.onResult("stale")
        f.controller.stop()
        secondListener.onResult("fresh")

        assertEquals("Source", f.text)
        assertEquals("Other fresh", f.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
        assertTrue(firstSession.cancelled)
        assertTrue(firstSession.destroyed)
        assertEquals(1, firstSession.cancelCalls)
        assertEquals(1, firstSession.destroyCalls)
    }

    @Test
    fun differentTargetCannotReplaceActiveRecognizedTextAndCanStartAfterFallbackPaste() {
        val accumulated = fixture(draft = draftOf("Source", atEnd = true))
        accumulated.drafts[OTHER_ACCOUNT to OTHER_GROUP] = draftOf("Other", atEnd = true)
        accumulated.start()
        accumulated.onResult("recover me")

        assertFalse(accumulated.start(OTHER_ACCOUNT, OTHER_GROUP))
        assertTrue(accumulated.controller.isOwnedBy(ACCOUNT, GROUP))

        val fallback = fixture(draft = draftOf("Source", atEnd = true))
        fallback.drafts[OTHER_ACCOUNT to OTHER_GROUP] = draftOf("Other", atEnd = true)
        fallback.start()
        fallback.editDraft("Changed", atEnd = true)
        fallback.controller.stop()
        fallback.onResult("recover me")

        assertTrue(fallback.start(OTHER_ACCOUNT, OTHER_GROUP))
        assertEquals("Changed recover me", fallback.text)
        assertTrue(fallback.controller.isOwnedBy(OTHER_ACCOUNT, OTHER_GROUP))
    }

    @Test
    fun targetRemovalProactivelyReleasesRecognitionAndIgnoresLateResult() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        val listener = f.platform.listener
        listener.onReady()

        f.controller.onTargetRemoved(ACCOUNT, GROUP)
        listener.onResult("discard")

        f.assertIdle("Keep")
        assertEquals(1, f.platform.session.cancelCalls)
        assertEquals(1, f.platform.session.destroyCalls)
    }

    @Test
    fun targetRemovalRetainsAlreadyRecognizedTextForCopy() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        f.onResult("recover me")

        f.controller.onTargetRemoved(ACCOUNT, GROUP)

        assertEquals(0, f.writes)
        f.assertFailed(retained = "recover me", expectedText = "Keep")
        assertEquals(1, f.platform.session.destroyCalls)
    }

    @Test
    fun targetRemovalDoesNotDiscardTextAlreadyPreservedInTheDraft() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        f.editDraft("Changed", atEnd = true)
        f.controller.stop()
        f.onResult("recover me")

        f.controller.onTargetRemoved(ACCOUNT, GROUP)
        f.assertIdle("Changed recover me")
    }

    @Test
    fun multilineTranscriptReplacesOnlyTheCapturedSelection() {
        val f = fixture(draft = TextFieldValue("Before placeholder after", TextRange(7, 18)))
        f.stopAndResult("first line\nsecond line")
        assertEquals("Before first line\nsecond line after", f.text)
        assertEquals(TextRange(29), f.drafts.getValue(key()).selection)
    }

    @Test
    fun longPrefixEditRemapsAnEmptySelectionWithoutScanningTheWholeDraft() {
        val captured = TextFieldValue("left right", TextRange(4))
        val f = fixture(draft = captured)
        f.start(draft = captured)
        val prefix = "prefixed ".repeat(2_000)
        f.editDraft(prefix + captured.text)
        f.controller.stop()
        f.onResult("dictated")
        assertEquals(prefix + "left dictated right", f.text)
    }

    @Test
    fun cancelIsNonDestructiveBeforePermissionAndDuringProcessing() {
        val disclosure =
            disclosureController(
                platform = FakePlatform(hasPermission = false),
                draft = TextFieldValue("Keep"),
                writeError = "Cancellation must not write",
            )
        disclosure.requestStart(ACCOUNT, GROUP, TextFieldValue("Keep"))
        disclosure.cancel()
        assertTrue(disclosure.state is ConversationDictationState.Idle)

        val permission = fixture(draft = TextFieldValue("Keep"), platform = FakePlatform(hasPermission = false))
        permission.start()
        permission.controller.cancel()
        permission.controller.onPermissionResult(granted = true)
        assertTrue(permission.isIdle)

        val processing = fixture(draft = TextFieldValue("Keep"))
        processing.start()
        val listener = processing.platform.listener
        listener.onEndOfSpeech()
        processing.controller.cancel()
        listener.onResult("discard")
        processing.assertIdle("Keep")
    }

    @Test
    fun aProviderThatCanUseCallerAudioKeepsTheGestureOnTheInAppControls() {
        val platform = FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()

        assertEquals(0, platform.callerAudioProbes)
        assertEquals(
            ConversationDictationMode.InApp,
            f.controller.state.target
                ?.mode,
        )
        assertTrue(platform.session.started)
    }

    /** The production main-queue bridge cannot consume a failure from an expired generation. */
    @Test
    fun queuedCaptureFailureWaitsForTheCurrentGenerationToAcceptIt() {
        val f = fixture(draft = TextFieldValue("Draft"))
        f.start()
        val old = f.platform.listener
        var consumed = false
        val acknowledge: (ConversationDictationCallerAudioFailure) -> Boolean = {
            if (consumed) false else true.also { consumed = true }
        }
        mainThreadDictationCallerAudioFailure(old, acknowledge)(ConversationDictationCallerAudioFailure.CaptureFailed)
        old.onResult("recognized prefix")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(consumed)
        f.scheduler.advanceBy(500L)
        val reportCurrent = mainThreadDictationCallerAudioFailure(f.platform.listener, acknowledge)
        reportCurrent(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(consumed)
        f.assertIdle("Draft recognized prefix", expectedWrites = 1)
        f.start()
        val replacement = f.controller.state
        reportCurrent(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(f.controller.state === replacement)
    }

    /** Explicit Retry clears the existing receipt before attaching a replay, without restarting capture. */
    @Test
    fun retainedAudioRetryAcceptsExistingReceiptBeforeReplayingItsFirstGeneration() {
        val platform = callerAudioPlatform()
        var terminalReceipt = true
        var acknowledged = 0
        platform.onRetainedCallerAudioRetry = {
            terminalReceipt = false
            acknowledged++
        }
        val f = fixture(draft = draftOf("Draft", atEnd = true), platform = platform)
        f.start()
        f.controller.paste()
        platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(f.controller.canRetryRetainedAudio)
        val failedGeneration = platform.listener
        f.controller.retry()
        assertEquals(1, acknowledged)
        f.scheduler.advanceBy(500L)
        assertFalse(platform.listener === failedGeneration)
        assertEquals(1, platform.captureSessionsStarted)
        val replay = platform.listener
        reportCallerAudioFailure(replay, ConversationDictationCallerAudioFailure.CaptureFailed) { terminalReceipt }
        assertTrue(f.isStarting)
        f.finishPending("recovered on first retry")
        f.assertIdle("Draft recovered on first retry")
    }

    /** A direct replacement cannot carry the old closing recorder's service token into another chat. */
    @Test
    fun activeReplacementWaitsForNativeClosureBeforeChangingCaptureOwner() {
        val platform = deferredDiscardPlatform()
        var stops = 0
        val f = fixture(draft = TextFieldValue("Draft"), platform = platform, stopDurableSession = { stops++ })
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        assertTrue(f.start())
        val oldToken = requireNotNull(f.controller.notificationSessionToken)
        assertFalse(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        assertTrue(f.isIdle)
        assertEquals(oldToken, f.controller.notificationSessionToken)
        assertEquals(1, platform.captureSessionsStarted)
        assertTrue(f.controller.hasDurableSession)
        assertEquals(0, stops)
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        platform.discardCaptureActive = false
        nativeClosed()
        assertFalse(f.controller.hasDurableSession)
        assertEquals(1, stops)
        assertTrue(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        assertEquals(2, platform.captureSessionsStarted)
        assertFalse(oldToken == f.controller.notificationSessionToken)
        nativeClosed()
        assertTrue(f.controller.hasDurableSession)
        assertEquals(1, stops)
        f.controller.cancel()
    }

    /** Repeated cancellation and duplicate native closure release the service and microphone exactly once. */
    @Test
    fun cancelledCaptureReleasesServiceAndMicrophoneOnceAfterNativeClosure() {
        val platform = deferredDiscardPlatform()
        var stops = 0
        var microphoneReleases = 0
        val f =
            fixture(
                draft = TextFieldValue("Draft"),
                platform = platform,
                stopDurableSession = { stops++ },
                releaseMicrophone = { microphoneReleases++ },
            )
        assertTrue(f.start())
        assertTrue(f.controller.ownsMicrophone)

        f.controller.cancel()
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        f.controller.cancel()

        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.ownsMicrophone)
        assertEquals(
            ConversationDictationComposerPhase.ClosingMicrophone,
            f.controller.composerAccess(ACCOUNT, GROUP).phase,
        )
        assertEquals(0, stops)
        assertEquals(0, microphoneReleases)
        platform.discardCaptureActive = false
        nativeClosed()
        nativeClosed()

        assertFalse(f.controller.hasDurableSession)
        assertFalse(f.controller.ownsMicrophone)
        assertEquals(1, stops)
        assertEquals(1, microphoneReleases)
        assertEquals("Draft", f.text)
    }

    /** An empty recorder failure keeps foreground protection until caller capture actually closes. */
    @Test
    fun emptyCaptureFailureKeepsForegroundLeaseUntilNativeClosure() {
        assertEmptyCaptureFailureWaitsForNativeClosure(dismissFailure = false)
    }

    /** Dismissing the failure cannot release foreground protection while native cleanup is blocked. */
    @Test
    fun dismissedEmptyCaptureFailureKeepsForegroundLeaseUntilNativeClosure() {
        assertEmptyCaptureFailureWaitsForNativeClosure(dismissFailure = true)
    }

    private fun assertEmptyCaptureFailureWaitsForNativeClosure(dismissFailure: Boolean) {
        val platform = deferredDiscardPlatform()
        var stops = 0
        val f = fixture(draft = TextFieldValue("Draft"), platform = platform, stopDurableSession = { stops++ })
        assertTrue(f.start())
        val promotedToken = requireNotNull(f.controller.notificationSessionToken)
        reportCallerAudioFailure(platform.listener, ConversationDictationCallerAudioFailure.CaptureFailed)
        assertNull(f.failed.retainedTranscript)
        assertFalse(platform.pendingCallerAudio)
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        platform.session.completeCapture()
        if (dismissFailure) f.controller.dismissFailure()
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertEquals(promotedToken, f.controller.notificationSessionToken)
        assertEquals(0, stops)
        assertFalse(f.start())
        platform.discardCaptureActive = false
        nativeClosed()
        assertFalse(f.controller.hasDurableSession)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals(1, stops)
        assertTrue(f.start())
        assertTrue(f.controller.hasDurableSession)
        nativeClosed()
        assertEquals(1, stops)
        assertTrue(f.controller.hasDurableSession)
        f.controller.cancel()
    }

    /** A recorder fault after Send keeps PCM and text recoverable until actual microphone closure. */
    @Test
    fun captureFailureDuringFinishNeverSendsPartialTextOrAcknowledgesEarlyClosure() {
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply {
                pendingCallerAudio = true
                deferCallerAudioFinish = true
            }
        var sends = 0
        val f =
            fixture(
                draft = draftOf("Draft", atEnd = true),
                platform = platform,
                sendTranscriptIfOriginUnchanged = countSend { sends++ },
            )
        f.startSegment("recognized prefix")
        f.controller.send()
        var consumed = 0
        reportCallerAudioFailure(platform.listener, ConversationDictationCallerAudioFailure.CaptureFailed) {
            consumed++
            true
        }
        val failed =
            f.assertFailed(
                reason = ConversationDictationFailure.SendBlocked,
                cause = ConversationDictationFailure.Unknown,
                retained = "recognized prefix",
                expectedText = "Draft recognized prefix",
            )
        assertEquals(1, consumed)
        assertTrue(failed.recognitionIncomplete)
        assertTrue(f.controller.canRetryRetainedAudio)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertEquals(0, sends)
        checkNotNull(platform.callerAudioFinishCallback).invoke()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        f.controller.cancel()
    }

    /** Pipe failures use the existing logical-session retry budget and reject the dead provider's final. */
    @Test
    fun callerAudioPipeRetriesAreBoundedAndRetainUnrecognizedAudio() {
        val platform = callerAudioPlatform()
        val f = fixture(draft = TextFieldValue("Draft"), platform = platform)
        f.start()
        listOf(500L, 1_000L, 2_000L).forEach { delay ->
            val dead = platform.listener
            val session = platform.session
            reportCallerAudioFailure(dead, ConversationDictationCallerAudioFailure.PipeFailed)
            assertTrue(session.destroyed)
            dead.onResult("must not be delivered")
            assertEquals("Draft", f.text)
            f.scheduler.advanceBy(delay)
            assertTrue(f.isStarting)
        }
        reportCallerAudioFailure(platform.listener, ConversationDictationCallerAudioFailure.PipeFailed)
        f.assertFailed(reason = ConversationDictationFailure.ProviderDisconnected)
        assertTrue(f.controller.canRetryRetainedAudio)
        assertTrue(platform.pendingCallerAudio)
        assertEquals(0, f.writes)
        f.controller.cancel()
    }

    /** A provider recovered on the next generation may still commit its recognized text. */
    @Test
    fun callerAudioPipeRecoveryCanSucceedBeforeExhaustingItsBudget() {
        val f = fixture(draft = draftOf("Draft", atEnd = true))
        f.start()
        reportCallerAudioFailure(f.platform.listener, ConversationDictationCallerAudioFailure.PipeFailed)
        f.scheduler.advanceBy(500L)
        f.onResult("recovered")
        f.controller.paste()
        f.assertIdle("Draft recovered", expectedWrites = 1)
    }

    /** A provider idling out before any chunk was claimed recycles without spending retry or silence budgets. */
    @Test
    fun repeatedChunklessEmptyEndsWhileListeningNeitherFailNorConsumeRetries() {
        val platform = callerAudioPlatform().apply { unclaimedCallerAudio = true }
        val f = fixture(draft = TextFieldValue("Draft"), platform = platform)
        f.start()
        repeat(4) { attempt ->
            platform.listener.onReady()
            val idle = platform.session
            f.scheduler.sleepWithoutDispatch(10_000L)
            idle.providerError(ConversationDictationFailure.NoMatch)
            assertFalse("attempt=$attempt", f.isFailed)
            assertEquals(0, idle.retriedCallerAudio)
            f.scheduler.runDelay(500L)
            assertEquals(attempt + 2, platform.sessions.size)
            assertTrue(f.isStarting)
        }
        assertEquals("Draft", f.text)
        assertEquals(0, f.writes)
        f.controller.cancel()
    }

    /** After Paste, a chunkless idle end drains straight into the next generation and delivers exactly once. */
    @Test
    fun chunklessEmptyEndAfterPasteDrainsAndDeliversOnce() {
        val platform = callerAudioPlatform().apply { unclaimedCallerAudio = true }
        val f = fixture(draft = draftOf("Draft", atEnd = true), platform = platform)
        f.start()
        platform.listener.onReady()
        f.controller.paste()
        val idle = platform.session
        platform.unclaimedCallerAudio = false
        f.scheduler.sleepWithoutDispatch(10_000L)
        idle.providerError(ConversationDictationFailure.NoMatch)
        assertFalse(f.isFailed)
        assertEquals(0, idle.retriedCallerAudio)
        f.scheduler.runDelay(500L)
        assertEquals(2, platform.sessions.size)
        assertEquals(1L, platform.session.callerAudioChunkId())

        f.finishPending("hello")
        idle.providerError(ConversationDictationFailure.NoMatch)
        f.assertIdle("Draft hello", expectedWrites = 1)
        assertEquals(2, platform.sessions.size)
    }

    /** A claimed chunk ending empty after a long generation still exhausts at its bound and keeps its PCM. */
    @Test
    fun claimedChunkLongEmptyEndsStillExhaustAndRetainAudio() {
        val f = fixture()
        val buffer = f.attachRealBuffer(ByteArray(8) { 1 })
        assertTrue(f.start())
        repeat(2) {
            f.scheduler.sleepWithoutDispatch(10_000L)
            f.onError(ConversationDictationFailure.NoMatch)
            assertFalse(f.isFailed)
            f.scheduler.runDelay(500L)
        }
        f.scheduler.sleepWithoutDispatch(10_000L)
        f.onError(ConversationDictationFailure.NoMatch)
        assertTrue(f.isFailed)
        assertEquals(3, f.platform.sessions.size)
        assertTrue(f.platform.sessions.all { it.callerAudioChunkId() == 1L })
        assertEquals(8, buffer.bufferedBytes)
        assertTrue(buffer.hasPending)
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** A typed capture overflow must destroy the recognizer and surface its cause in the visible session. */
    @Test
    fun callerAudioBufferOverflowFailsTheVisibleSession() {
        val platform = FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        platform.listener.onError(ConversationDictationFailure.AudioBufferFull)

        f.assertFailed(reason = ConversationDictationFailure.AudioBufferFull)
        assertTrue(platform.session.destroyed)
    }

    @Test
    fun aProviderThatCannotUseCallerAudioIsRoutedToItsOwnUiBeforeAnythingStarts() {
        val platform =
            FakePlatform(hasPermission = false, callerAudio = ConversationDictationCallerAudioRequirement.Unsupported)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()

        assertTrue(f.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(
            ConversationDictationMode.ProviderActivity,
            f.controller.state.target
                ?.mode,
        )
        assertTrue(platform.sessions.isEmpty())
        assertEquals(0L, f.controller.permissionRequestId)
    }

    @Test
    fun anUnestablishedProviderIsProbedOnceAndThenUsesTheInAppControls() {
        val platform = probePlatform(probeAnswer = ConversationDictationCallerAudioRequirement.Supported)
        val phases = mutableListOf<ConversationDictationReadinessPhase>()
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform, onReadinessEvent = { phases += it.phase })
        f.start()
        f.start()

        assertEquals(1, platform.callerAudioProbes)
        assertEquals(
            listOf(
                ConversationDictationReadinessPhase.CheckingService,
                ConversationDictationReadinessPhase.ServiceReady,
            ),
            phases,
        )
        assertTrue(platform.session.started)
        assertEquals(
            ConversationDictationMode.InApp,
            f.controller.state.target
                ?.mode,
        )
    }

    @Test
    fun anInconclusiveProbeKeepsInAppCaptureSoTheRealFailureStaysVisible() {
        val platform = probePlatform(probeAnswer = ConversationDictationCallerAudioRequirement.Unknown)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()

        assertEquals(1, platform.callerAudioProbes)
        assertTrue(platform.session.started)
        assertEquals(0L, f.controller.providerActivityRequestId)
    }

    @Test
    fun aProbeThePlatformCannotStartKeepsInAppCaptureAndReleasesItsTimeout() {
        val platform = probePlatform().apply { callerAudioProbeFailure = IllegalStateException("no recognizer") }
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()

        assertEquals(1, platform.callerAudioProbes)
        assertTrue(platform.session.started)
        assertFalse(f.controller.state is ConversationDictationState.CheckingProvider)
        assertEquals(0L, f.controller.providerActivityRequestId)
    }

    @Test
    fun aProbeThatEstablishesRefusalHandsOwnershipToTheProviderReadinessCheck() {
        val platform = probePlatform(deferActivityReadiness = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()

        assertTrue(platform.callerAudioProbeCancelled)
        assertFalse(platform.readinessCancelled)
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)

        f.controller.cancel()
        assertTrue(platform.readinessCancelled)
        assertTrue(f.isIdle)
    }

    @Test
    fun aDivertedGestureShowsOnlyTheProviderActivityAfterItsReadinessCheck() {
        val platform = probePlatform(deferActivityReadiness = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        platform.activityReadinessCallback(true)

        assertTrue(f.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, f.controller.providerActivityRequestId)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun cancellingDuringAProbeStopsItAndFencesItsLateAnswer() {
        val platform = probePlatform(deferCallerAudioProbe = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        f.controller.cancel()
        platform.callerAudioProbeCallback(ConversationDictationCallerAudioRequirement.Unsupported)

        assertTrue(platform.callerAudioProbeCancelled)
        assertTrue(f.isIdle)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun aProbeThatNeverAnswersFallsBackToInAppCaptureAndIgnoresItsLateAnswer() {
        val platform = probePlatform(deferCallerAudioProbe = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        f.scheduler.runDelay(6_000L)

        assertTrue(platform.callerAudioProbeCancelled)
        assertTrue(platform.session.started)

        platform.callerAudioProbeCallback(ConversationDictationCallerAudioRequirement.Unsupported)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertEquals(
            ConversationDictationMode.InApp,
            f.controller.state.target
                ?.mode,
        )
    }

    @Test
    fun noProbeRunsBeforeTheFirstUseDisclosureIsAccepted() {
        val platform = probePlatform()
        val controller = disclosureController(platform, TextFieldValue("Keep"), writeError = "Routing must not write")
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue("Keep"))

        assertEquals(0, platform.callerAudioProbes)
        assertTrue(controller.state is ConversationDictationState.DisclosureRequired)

        controller.acceptDisclosure()
        assertEquals(1, platform.callerAudioProbes)
        assertTrue(controller.state is ConversationDictationState.ProviderActivityRequired)
    }

    /** A rejected Send stores recognized text without a Paste gesture and keeps a single retry payload. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticDraftRecoveryEndsRejectedSendAtTheComposer() =
        runTest {
            var accept = false
            var sends = 0
            val payloads = mutableListOf<String>()
            val f =
                sendFixture(this) { request ->
                    sends++
                    if (accept && request.beginDispatch()) {
                        payloads += request.payload
                        true
                    } else {
                        false
                    }
                }
            f.sendAndResult("recognized")
            advanceUntilIdle()
            f.assertIdle("Draft recognized")
            assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
            assertFalse(f.controller.hasDurableSession)
            accept = true
            f.controller.retry()
            advanceUntilIdle()
            f.controller.retry()
            assertEquals(1, sends)
            assertTrue(payloads.isEmpty())
            f.assertIdle("Draft recognized")
        }

    /** Unknown delivery preserves the full text but cannot automatically or manually retry transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticDraftRecoveryKeepsUnknownDeliveryNonRetryable() =
        runTest {
            var sends = 0
            val f = sendFixture(this, send = dispatchUnknownSend { sends++ })
            f.sendAndResult("recognized")
            advanceUntilIdle()
            val failed =
                f.assertFailed(
                    reason = ConversationDictationFailure.DeliveryUnknown,
                    expectedText = "Draft recognized",
                )
            assertTrue(failed.draftRecovered)
            repeat(2) { f.controller.onAppForegrounded() }
            assertEquals("Draft recognized", f.text)
            f.controller.retry()
            advanceUntilIdle()
            assertEquals("Draft recognized", f.text)
            assertEquals(1, sends)
            assertFalse(f.controller.hasDurableSession)
        }

    /** Audio Retry appends only its new suffix and never consumes a concurrently edited recovered draft. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun editedRecoveredDraftKeepsRetainedAudioRetryFromSending() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, send = recordPayloads(sent))
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            assertEquals("", f.text)
            f.editDraft("Draft first edited")
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.finishPending("suffix")
            advanceUntilIdle()
            assertEquals(listOf("Draft first"), sent)
            f.assertIdle("Draft first edited suffix")
        }

    /** A throwing local membership read cannot strand a completed dispatch in Processing. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedDispatchSurvivesUnavailableLocalMembershipRead() =
        runTest {
            var membershipReadFails = false
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetAvailable = {
                        if (membershipReadFails) error("local membership temporarily unavailable")
                        true
                    },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        membershipReadFails = true
                        false
                    },
                )
            f.sendAndResult("recognized")
            advanceUntilIdle()
            f.assertFailed(reason = ConversationDictationFailure.DeliveryUnknown, retained = "recognized")
        }

    /** Losing a reply blocks dispatch but cannot hide recognized text from the existing conversation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unavailableReplyRecoversTextWithoutAllowingSend() =
        runTest {
            var replyAvailable = true
            var sends = 0
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = countSend { sends += 1 },
                )
            f.startReply()
            advanceUntilIdle()
            f.controller.send()
            replyAvailable = false
            f.onResult("recognized")
            advanceUntilIdle()
            f.assertIdle("Draft recognized", expectedWrites = 1)
            assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
            f.controller.onAppForegrounded()
            f.controller.retry()
            advanceUntilIdle()
            assertEquals("Draft recognized", f.text)
            assertEquals(1, f.writes)
            assertEquals(0, sends)
            assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        }

    /** An authoritative removal rejects recovery even while the local origin still looks available. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun authoritativeRemovalPreventsRecoveryIntoLocallyAvailableOrigin() =
        runTest {
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetAvailable = { true },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.DefinitelyRemoved },
                    targetValidationScope = this,
                )
            f.sendAndResult("recognized")
            advanceUntilIdle()
            val failed = f.assertFailed(retained = "recognized", expectedText = "Draft")
            assertFalse(failed.draftRecovered)
            f.controller.onAppForegrounded()
            advanceUntilIdle()
            assertEquals("Draft", f.text)
        }

    /** Confirmed origin loss cannot create a draft while an indeterminate membership read can preserve it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticRecoveryRespectsRemovedAndIndeterminateOrigins() =
        runTest {
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Indeterminate,
            ).forEach { validation ->
                var localAvailable = true
                val f =
                    fixture(
                        draft = draftOf("Draft", atEnd = true),
                        targetAvailable = { localAvailable },
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                f.start()
                val removed = validation == ConversationDictationTargetValidation.DefinitelyRemoved
                if (removed) {
                    localAvailable = false
                    f.controller.onTargetRemoved(ACCOUNT, GROUP)
                } else {
                    f.controller.send()
                    f.onResult("recognized")
                }
                advanceUntilIdle()
                assertEquals(if (removed) "Draft" else "Draft recognized", f.text)
            }
        }

    @Test
    fun failedRecoveryPublishesOnlyWhenTheOriginWriteIsAccepted() {
        var allowWrite = false
        val f = fixture(draft = draftOf("Draft", atEnd = true), allowDraftWrite = { allowWrite })
        val other = ACCOUNT to "another-group"
        f.edit(other, TextFieldValue("Other draft"))
        f.sendAndResult("recognized")
        f.controller.onAppForegrounded()
        assertFalse(f.failed.draftRecovered)
        assertEquals("recognized", f.failed.retainedTranscript)
        assertEquals(0, f.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals(0, f.writes)
        allowWrite = true
        f.controller.onAppForegrounded()
        f.assertIdle("Draft recognized")
        assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals("Other draft", f.drafts.getValue(other).text)
        assertEquals(0, f.controller.completionRevision(ACCOUNT, other.second))
        f.controller.onAppBackgrounded()
        f.controller.onAppForegrounded()
        assertEquals(1, f.writes)
        f.controller.cancel()
        assertEquals("Draft recognized", f.text)
    }

    private fun deferredPromotionFixture(
        targetAvailable: () -> Boolean = { true },
        stopDurableSession: () -> Unit = {},
    ): Pair<Fixture, () -> Unit> {
        lateinit var ready: () -> Unit
        val f =
            fixture(
                draft = TextFieldValue("Keep"),
                targetAvailable = targetAvailable,
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
                stopDurableSession = stopDurableSession,
            )
        return f to { ready() }
    }

    private fun reportCallerAudioFailure(
        listener: ConversationDictationRecognitionListener,
        failure: ConversationDictationCallerAudioFailure,
        acknowledge: (ConversationDictationCallerAudioFailure) -> Boolean = { true },
    ) {
        mainThreadDictationCallerAudioFailure(listener, acknowledge)(failure)
        shadowOf(Looper.getMainLooper()).idle()
    }
}
