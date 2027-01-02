package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerTargetProbeTest : ConversationDictationControllerHarness() {
    /** A service that never promotes has a finite deadline and releases ownership once. */
    @Test
    fun missingPromotionTimesOutWithoutOpeningMicrophone() {
        lateinit var ready: () -> Unit
        var stops = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
                stopDurableSession = { stops++ },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.advanceBy(2_999L)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertTrue(fixture.platform.sessions.isEmpty())
        fixture.scheduler.advanceBy(1L)
        assertEquals(
            ConversationDictationFailure.TimedOut,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        ready()
        fixture.controller.cancel()
        assertEquals(1, stops)
        assertTrue(fixture.platform.sessions.isEmpty())
    }

    /** Cancel/Paste/Send during startup never briefly opens capture or writes an empty result. */
    @Test
    fun completionDuringPromotionDisarmsPendingCapture() {
        listOf<(ConversationDictationController) -> Unit>(
            ConversationDictationController::cancel,
            ConversationDictationController::paste,
            ConversationDictationController::send,
        ).forEach { complete ->
            lateinit var ready: () -> Unit
            var stops = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep"),
                    startDurableSession = { _, callback ->
                        ready = callback
                        true
                    },
                    stopDurableSession = { stops++ },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            complete(fixture.controller)
            ready()
            assertTrue(fixture.platform.sessions.isEmpty())
            assertFalse(fixture.controller.hasDurableSession)
            assertEquals(0, fixture.writes)
            assertEquals("Keep", fixture.drafts.getValue(key()).text)
            assertEquals(1, stops)
        }
    }

    /** Permissions, target ownership, and provider availability are fresh after the async wait. */
    @Test
    fun promotionRechecksRevokedAccessTargetAndProvider() {
        listOf("permission", "target", "provider").forEach { revoked ->
            lateinit var ready: () -> Unit
            var availableTarget = true
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep"),
                    startDurableSession = { _, callback ->
                        ready = callback
                        true
                    },
                    targetAvailable = { availableTarget },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            when (revoked) {
                "permission" -> fixture.platform.hasPermission = false
                "target" -> availableTarget = false
                "provider" -> fixture.platform.available = false
            }
            ready()
            assertTrue(fixture.platform.sessions.isEmpty())
            assertFalse(fixture.controller.hasDurableSession)
            assertFalse(fixture.controller.ownsMicrophone)
        }
    }

    @Test
    fun duplicateStartForTheSameTargetAndModeIsRejectedWithoutRestarting() {
        val fixture = fixture(draft = TextFieldValue("Source", TextRange(6)))

        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        val session = fixture.platform.session
        assertFalse(
            fixture.controller.requestStart(
                ACCOUNT,
                GROUP,
                fixture.drafts.getValue(key()),
            ),
        )

        assertTrue(fixture.controller.isOwnedBy(ACCOUNT, GROUP))
        assertTrue(fixture.platform.session === session)
        assertEquals(0, session.destroyCalls)
    }

    @Test
    fun conversationIdentityIsCaseInsensitiveAcrossOwnershipAndRemoval() {
        val fixture = fixture(draft = TextFieldValue("Source", TextRange(6)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val session = fixture.platform.session

        assertTrue(fixture.controller.isOwnedBy(ACCOUNT.uppercase(), GROUP.uppercase()))
        assertFalse(
            fixture.controller.requestStart(
                ACCOUNT.uppercase(),
                GROUP.uppercase(),
                fixture.drafts.getValue(key()),
            ),
        )
        assertTrue(fixture.platform.session === session)

        fixture.controller.onTargetRemoved(ACCOUNT.uppercase(), GROUP.uppercase())

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(1, session.cancelCalls)
    }

    @Test
    fun differentTargetReplacesActiveGenerationAndRejectsItsLateCallbacks() {
        val fixture = fixture(draft = TextFieldValue("Source", TextRange(6)))
        fixture.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other", TextRange(5))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val firstListener = fixture.platform.listener
        val firstSession = fixture.platform.session

        assertTrue(
            fixture.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                fixture.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP),
            ),
        )
        fixture.scheduler.runDelay(500L)
        val secondListener = fixture.platform.listener
        firstListener.onResult("stale")
        fixture.controller.stop()
        secondListener.onResult("fresh")

        assertEquals("Source", fixture.drafts.getValue(key()).text)
        assertEquals("Other fresh", fixture.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
        assertTrue(firstSession.cancelled)
        assertTrue(firstSession.destroyed)
        assertEquals(1, firstSession.cancelCalls)
        assertEquals(1, firstSession.destroyCalls)
    }

    @Test
    fun differentTargetCannotReplaceActiveRecognizedTextAndCanStartAfterFallbackPaste() {
        val accumulated = fixture(draft = TextFieldValue("Source", TextRange(6)))
        accumulated.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other", TextRange(5))
        accumulated.controller.requestStart(ACCOUNT, GROUP, accumulated.drafts.getValue(key()))
        accumulated.platform.listener.onResult("recover me")

        assertFalse(
            accumulated.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                accumulated.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP),
            ),
        )
        assertTrue(accumulated.controller.isOwnedBy(ACCOUNT, GROUP))

        val fallback = fixture(draft = TextFieldValue("Source", TextRange(6)))
        fallback.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other", TextRange(5))
        fallback.controller.requestStart(ACCOUNT, GROUP, fallback.drafts.getValue(key()))
        fallback.edit(key(), TextFieldValue("Changed", TextRange(7)))
        fallback.controller.stop()
        fallback.platform.listener.onResult("recover me")

        assertTrue(
            fallback.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                fallback.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP),
            ),
        )
        assertEquals("Changed recover me", fallback.drafts.getValue(key()).text)
        assertTrue(fallback.controller.isOwnedBy(OTHER_ACCOUNT, OTHER_GROUP))
    }

    @Test
    fun targetRemovalProactivelyReleasesRecognitionAndIgnoresLateResult() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val listener = fixture.platform.listener
        listener.onReady()

        fixture.controller.onTargetRemoved(ACCOUNT, GROUP)
        listener.onResult("discard")

        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(1, fixture.platform.session.cancelCalls)
        assertEquals(1, fixture.platform.session.destroyCalls)
    }

    @Test
    fun targetRemovalRetainsAlreadyRecognizedTextForCopy() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("recover me")

        fixture.controller.onTargetRemoved(ACCOUNT, GROUP)

        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertEquals(0, fixture.writes)
        val failure = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("recover me", failure.retainedTranscript)
        assertEquals(1, fixture.platform.session.destroyCalls)
    }

    @Test
    fun targetRemovalDoesNotDiscardTextAlreadyPreservedInTheDraft() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.edit(key(), TextFieldValue("Changed", TextRange(7)))
        fixture.controller.stop()
        fixture.platform.listener.onResult("recover me")

        fixture.controller.onTargetRemoved(ACCOUNT, GROUP)

        assertEquals("Changed recover me", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun multilineTranscriptReplacesOnlyTheCapturedSelection() {
        val fixture = fixture(draft = TextFieldValue("Before placeholder after", TextRange(7, 18)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.controller.stop()
        fixture.platform.listener.onResult("first line\nsecond line")

        assertEquals("Before first line\nsecond line after", fixture.drafts.getValue(key()).text)
        assertEquals(TextRange(29), fixture.drafts.getValue(key()).selection)
    }

    @Test
    fun longPrefixEditRemapsAnEmptySelectionWithoutScanningTheWholeDraft() {
        val captured = TextFieldValue("left right", TextRange(4))
        val fixture = fixture(draft = captured)
        fixture.controller.requestStart(ACCOUNT, GROUP, captured)
        val prefix = "prefixed ".repeat(2_000)
        fixture.edit(key(), TextFieldValue(prefix + captured.text))

        fixture.controller.stop()
        fixture.platform.listener.onResult("dictated")

        assertEquals(prefix + "left dictated right", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun cancelIsNonDestructiveBeforePermissionAndDuringProcessing() {
        var disclosureAccepted = false
        val disclosure =
            ConversationDictationController(
                platform = FakePlatform(hasPermission = false),
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue("Keep"), 0) },
                writeDraft = { _, _, _, _ -> error("Cancellation must not write") },
                providerDisclosureAccepted = { disclosureAccepted },
                markProviderDisclosureAccepted = { disclosureAccepted = true },
            )
        disclosure.requestStart(ACCOUNT, GROUP, TextFieldValue("Keep"))
        disclosure.cancel()
        assertTrue(disclosure.state is ConversationDictationState.Idle)

        val permission = fixture(draft = TextFieldValue("Keep"), platform = FakePlatform(hasPermission = false))
        permission.controller.requestStart(ACCOUNT, GROUP, permission.drafts.getValue(key()))
        permission.controller.cancel()
        permission.controller.onPermissionResult(granted = true)
        assertTrue(permission.controller.state is ConversationDictationState.Idle)

        val processing = fixture(draft = TextFieldValue("Keep"))
        processing.controller.requestStart(ACCOUNT, GROUP, processing.drafts.getValue(key()))
        val listener = processing.platform.listener
        listener.onEndOfSpeech()
        processing.controller.cancel()
        listener.onResult("discard")
        assertEquals("Keep", processing.drafts.getValue(key()).text)
        assertTrue(processing.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun aProviderThatCanUseCallerAudioKeepsTheGestureOnTheInAppControls() {
        val platform = FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported)
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertEquals(0, platform.callerAudioProbes)
        assertEquals(
            ConversationDictationMode.InApp,
            fixture.controller.state.target
                ?.mode,
        )
        assertTrue(platform.session.started)
    }

    /** The production main-queue bridge cannot consume a failure from an expired generation. */
    @Test
    fun queuedCaptureFailureWaitsForTheCurrentGenerationToAcceptIt() {
        val fixture = fixture(draft = TextFieldValue("Draft"))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val old = fixture.platform.listener
        var consumed = false
        val acknowledge: (ConversationDictationCallerAudioFailure) -> Boolean = {
            if (consumed) false else true.also { consumed = true }
        }
        mainThreadDictationCallerAudioFailure(old, acknowledge)(ConversationDictationCallerAudioFailure.CaptureFailed)
        old.onResult("recognized prefix")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(consumed)
        fixture.scheduler.advanceBy(500L)
        val current = fixture.platform.listener
        val reportCurrent = mainThreadDictationCallerAudioFailure(current, acknowledge)
        reportCurrent(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(consumed)
        assertEquals("Draft recognized prefix", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val replacement = fixture.controller.state
        reportCurrent(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fixture.controller.state === replacement)
    }

    /** Explicit Retry clears the existing receipt before attaching a replay, without restarting capture. */
    @Test
    fun retainedAudioRetryAcceptsExistingReceiptBeforeReplayingItsFirstGeneration() {
        val platform = FakePlatform().apply { pendingCallerAudio = true }
        var terminalReceipt = true
        platform.onRetainedCallerAudioRetry = { terminalReceipt = false }
        val fixture = fixture(draft = TextFieldValue("Draft", TextRange(5)), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.canRetryRetainedAudio)
        val failedGeneration = platform.listener
        fixture.controller.retry()
        fixture.scheduler.advanceBy(500L)
        assertFalse(terminalReceipt)
        assertFalse(platform.listener === failedGeneration)
        assertEquals(1, platform.captureSessionsStarted)
        val replay = platform.listener
        val report = mainThreadDictationCallerAudioFailure(replay) { terminalReceipt }
        report(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        platform.pendingCallerAudio = false
        replay.onResult("recovered on first retry")
        assertEquals("Draft recovered on first retry", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** A direct replacement cannot carry the old closing recorder's service token into another chat. */
    @Test
    fun activeReplacementWaitsForNativeClosureBeforeChangingCaptureOwner() {
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply {
                tracksCallerAudioDisposal = true
                discardCaptureActive = true
                deferDiscardClosure = true
            }
        var stops = 0
        val fixture = fixture(draft = TextFieldValue("Draft"), platform = platform, stopDurableSession = { stops++ })
        fixture.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        val oldToken = requireNotNull(fixture.controller.notificationSessionToken)
        assertFalse(fixture.controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, TextFieldValue("Other")))
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(oldToken, fixture.controller.notificationSessionToken)
        assertEquals(1, platform.captureSessionsStarted)
        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(0, stops)
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        platform.discardCaptureActive = false
        nativeClosed()
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals(1, stops)
        assertTrue(fixture.controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, TextFieldValue("Other")))
        assertEquals(2, platform.captureSessionsStarted)
        assertFalse(oldToken == fixture.controller.notificationSessionToken)
        nativeClosed()
        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(1, stops)
        fixture.controller.cancel()
    }

    /** Repeated cancellation and duplicate native closure release the service and microphone exactly once. */
    @Test
    fun cancelledCaptureReleasesServiceAndMicrophoneOnceAfterNativeClosure() {
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply {
                tracksCallerAudioDisposal = true
                discardCaptureActive = true
                deferDiscardClosure = true
            }
        var stops = 0
        var microphoneReleases = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Draft"),
                platform = platform,
                stopDurableSession = { stops++ },
                releaseMicrophone = { microphoneReleases++ },
            )
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        assertTrue(fixture.controller.ownsMicrophone)

        fixture.controller.cancel()
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        fixture.controller.cancel()

        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.ownsMicrophone)
        assertEquals(
            ConversationDictationComposerPhase.ClosingMicrophone,
            fixture.controller.composerAccess(ACCOUNT, GROUP).phase,
        )
        assertEquals(0, stops)
        assertEquals(0, microphoneReleases)
        platform.discardCaptureActive = false
        nativeClosed()
        nativeClosed()

        assertFalse(fixture.controller.hasDurableSession)
        assertFalse(fixture.controller.ownsMicrophone)
        assertEquals(1, stops)
        assertEquals(1, microphoneReleases)
        assertEquals("Draft", fixture.drafts.getValue(key()).text)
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
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply {
                tracksCallerAudioDisposal = true
                discardCaptureActive = true
                deferDiscardClosure = true
            }
        var stops = 0
        val fixture = fixture(draft = TextFieldValue("Draft"), platform = platform, stopDurableSession = { stops++ })
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        val promotedToken = requireNotNull(fixture.controller.notificationSessionToken)
        val report = mainThreadDictationCallerAudioFailure(platform.listener) { true }
        report(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertNull(failed.retainedTranscript)
        assertFalse(platform.pendingCallerAudio)
        val nativeClosed = checkNotNull(platform.discardClosureCallback)
        // Provider teardown does not prove closure of the separate caller-owned recorder.
        platform.session.completeCapture()
        if (dismissFailure) fixture.controller.dismissFailure()
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        assertEquals(promotedToken, fixture.controller.notificationSessionToken)
        assertEquals(0, stops)
        assertFalse(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        platform.discardCaptureActive = false
        nativeClosed()
        assertFalse(fixture.controller.hasDurableSession)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertEquals(1, stops)
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        assertTrue(fixture.controller.hasDurableSession)
        nativeClosed()
        assertEquals(1, stops)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.controller.cancel()
    }

    /** After a recorder fault behind Send the rest is still recognized, and the text waits in the draft unsent. */
    @Test
    fun captureFailureDuringFinishNeverSendsPartialTextOrAcknowledgesEarlyClosure() {
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply { pendingCallerAudio = true }
        var sends = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                platform = platform,
                sendTranscriptIfOriginUnchanged = {
                    sends++
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.listener.onResult("recognized prefix")
        fixture.scheduler.advanceBy(500L)
        fixture.controller.send()
        var consumed = 0
        val report =
            mainThreadDictationCallerAudioFailure(platform.listener) {
                consumed++
                true
            }
        report(ConversationDictationCallerAudioFailure.CaptureFailed)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, consumed)
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertTrue(platform.pendingCallerAudio)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        platform.session.completeCapture()
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        platform.pendingCallerAudio = false
        platform.listener.onResult("tail")
        assertEquals("Draft recognized prefix tail", fixture.drafts.getValue(key()).text)
        assertEquals(0, sends)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Pipe failures while recording use the bounded recording retries and reject the dead provider's final. */
    @Test
    fun callerAudioPipeRetriesAreBoundedAndRetainUnrecognizedAudio() {
        val platform = FakePlatform().apply { pendingCallerAudio = true }
        val fixture = fixture(draft = TextFieldValue("Draft"), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L).forEach { delay ->
            val dead = platform.listener
            val session = platform.session
            val report = mainThreadDictationCallerAudioFailure(dead) { true }
            report(ConversationDictationCallerAudioFailure.PipeFailed)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(session.destroyed)
            dead.onResult("must not be delivered")
            assertEquals("Draft", fixture.drafts.getValue(key()).text)
            fixture.scheduler.advanceBy(delay)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        }
        val report = mainThreadDictationCallerAudioFailure(platform.listener) { true }
        report(ConversationDictationCallerAudioFailure.PipeFailed)
        shadowOf(Looper.getMainLooper()).idle()
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.ProviderDisconnected, failed.reason)
        assertTrue(fixture.controller.canRetryRetainedAudio)
        assertTrue(platform.pendingCallerAudio)
        assertEquals(0, fixture.writes)
        fixture.controller.cancel()
    }

    /** A provider recovered on the next generation may still commit its recognized text. */
    @Test
    fun callerAudioPipeRecoveryCanSucceedBeforeExhaustingItsBudget() {
        val fixture = fixture(draft = TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val report = mainThreadDictationCallerAudioFailure(fixture.platform.listener) { true }
        report(ConversationDictationCallerAudioFailure.PipeFailed)
        shadowOf(Looper.getMainLooper()).idle()
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onResult("recovered")
        fixture.controller.paste()
        assertEquals("Draft recovered", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** A provider idling out before any chunk was claimed recycles without spending retry or silence budgets. */
    @Test
    fun repeatedChunklessEmptyEndsWhileListeningNeitherFailNorConsumeRetries() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                unclaimedCallerAudio = true
            }
        val fixture = fixture(draft = TextFieldValue("Draft"), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        repeat(4) { attempt ->
            platform.listener.onReady()
            val idle = platform.session
            fixture.scheduler.sleepWithoutDispatch(10_000L)
            idle.providerError(ConversationDictationFailure.NoMatch)
            assertFalse("attempt=$attempt", fixture.controller.state is ConversationDictationState.Failed)
            assertEquals(0, idle.retriedCallerAudio)
            fixture.scheduler.runDelay(500L)
            assertEquals(attempt + 2, platform.sessions.size)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        }
        assertEquals("Draft", fixture.drafts.getValue(key()).text)
        assertEquals(0, fixture.writes)
        fixture.controller.cancel()
    }

    /** After Paste, a chunkless idle end drains straight into the next generation and delivers exactly once. */
    @Test
    fun chunklessEmptyEndAfterPasteDrainsAndDeliversOnce() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                unclaimedCallerAudio = true
            }
        val fixture = fixture(draft = TextFieldValue("Draft", TextRange(5)), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.listener.onReady()
        fixture.controller.paste()
        val idle = platform.session
        platform.unclaimedCallerAudio = false
        fixture.scheduler.sleepWithoutDispatch(10_000L)
        idle.providerError(ConversationDictationFailure.NoMatch)
        assertFalse(fixture.controller.state is ConversationDictationState.Failed)
        assertEquals(0, idle.retriedCallerAudio)
        // The drain generation waits for the existing teardown settle, not a retry backoff.
        fixture.scheduler.runDelay(500L)
        assertEquals(2, platform.sessions.size)
        assertEquals(1L, platform.session.callerAudioChunkId())

        platform.pendingCallerAudio = false
        platform.listener.onResult("hello")
        idle.providerError(ConversationDictationFailure.NoMatch)
        assertEquals("Draft hello", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(2, platform.sessions.size)
    }

    @Test
    fun punctuationBeforeAnyAudioWasFedCannotBecomeADraft() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                unclaimedCallerAudio = true
            }
        val f = fixture(draft = TextFieldValue("Draft", TextRange(5)), platform = platform)
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        platform.listener.onReady()
        f.controller.paste()
        val terminal = platform.session
        terminal.callerAudioFeedComplete = false
        terminal.callerAudioAcknowledgmentAvailable = false
        platform.unclaimedCallerAudio = false
        f.scheduler.sleepWithoutDispatch(10_000L)

        platform.listener.onResult("?")
        f.scheduler.runDelay(500L)
        assertEquals(2, platform.sessions.size)
        platform.pendingCallerAudio = false
        platform.listener.onResult("accepted")

        assertEquals("Draft accepted", f.drafts.getValue(key()).text)
        assertEquals(1, f.writes)
    }

    /** A claimed audible chunk ending empty after a long generation still exhausts at its bound and keeps its PCM. */
    @Test
    fun claimedChunkLongEmptyEndsStillExhaustAndRetainAudio() {
        val f = fixture(draft = TextFieldValue(""))
        val buffer = ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, requestBytes = 16, maxBufferedBytes = 24)
        assertTrue(buffer.append(ByteArray(8) { AUDIBLE_PCM }, 8, hasSpeech = true))
        buffer.finish()
        f.platform.audioBuffer = buffer
        f.platform.pendingCallerAudio = true
        f.platform.useRealAudioSettlements = true
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        repeat(2) {
            f.scheduler.sleepWithoutDispatch(10_000L)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertFalse(f.controller.state is ConversationDictationState.Failed)
            f.scheduler.runDelay(500L)
        }
        f.scheduler.sleepWithoutDispatch(10_000L)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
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
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.listener.onError(ConversationDictationFailure.AudioBufferFull)

        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.AudioBufferFull, failed.reason)
        assertTrue(platform.session.destroyed)
    }

    @Test
    fun aProviderThatCannotUseCallerAudioIsRoutedToItsOwnUiBeforeAnythingStarts() {
        val platform =
            FakePlatform(
                hasPermission = false,
                callerAudio = ConversationDictationCallerAudioRequirement.Unsupported,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertTrue(fixture.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(
            ConversationDictationMode.ProviderActivity,
            fixture.controller.state.target
                ?.mode,
        )
        assertTrue(platform.sessions.isEmpty())
        // The provider owns that microphone, so White Noise asks the user for nothing.
        assertEquals(0L, fixture.controller.permissionRequestId)
    }

    @Test
    fun anUnestablishedProviderIsProbedOnceAndThenUsesTheInAppControls() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Supported,
            )
        val phases = mutableListOf<ConversationDictationReadinessPhase>()
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                onReadinessEvent = { phases += it.phase },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        // A second tap on the same target must not start a second probe.
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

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
            fixture.controller.state.target
                ?.mode,
        )
    }

    @Test
    fun anInconclusiveProbeKeepsInAppCaptureSoTheRealFailureStaysVisible() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unknown,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertEquals(1, platform.callerAudioProbes)
        assertTrue(platform.session.started)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
    }

    @Test
    fun aProbeThePlatformCannotStartKeepsInAppCaptureAndReleasesItsTimeout() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
            )
        platform.callerAudioProbeFailure = IllegalStateException("no recognizer")
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        // The question was asked, failed, and established nothing, so the gesture stays in-app
        // rather than throwing out of requestStart or waiting on a probe that will never answer.
        assertEquals(1, platform.callerAudioProbes)
        assertTrue(platform.session.started)
        assertFalse(fixture.controller.state is ConversationDictationState.CheckingProvider)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
    }

    @Test
    fun aProbeThatEstablishesRefusalHandsOwnershipToTheProviderReadinessCheck() {
        val platform =
            FakePlatform(
                deferActivityReadiness = true,
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        // The synchronous answer released the finished probe and started the provider-Activity
        // readiness check, which is the pending work this session now owns.
        assertTrue(platform.callerAudioProbeCancelled)
        assertFalse(platform.readinessCancelled)
        assertTrue(fixture.controller.state is ConversationDictationState.CheckingProvider)

        fixture.controller.cancel()

        assertTrue(platform.readinessCancelled)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun aDivertedGestureShowsOnlyTheProviderActivityAfterItsReadinessCheck() {
        val platform =
            FakePlatform(
                deferActivityReadiness = true,
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.activityReadinessCallback(true)

        assertTrue(fixture.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, fixture.controller.providerActivityRequestId)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun cancellingDuringAProbeStopsItAndFencesItsLateAnswer() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
                deferCallerAudioProbe = true,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertTrue(fixture.controller.state is ConversationDictationState.CheckingProvider)
        fixture.controller.cancel()
        platform.callerAudioProbeCallback(ConversationDictationCallerAudioRequirement.Unsupported)

        assertTrue(platform.callerAudioProbeCancelled)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun aProbeThatNeverAnswersFallsBackToInAppCaptureAndIgnoresItsLateAnswer() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
                deferCallerAudioProbe = true,
            )
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.runDelay(6_000L)

        assertTrue(platform.callerAudioProbeCancelled)
        assertTrue(platform.session.started)

        platform.callerAudioProbeCallback(ConversationDictationCallerAudioRequirement.Unsupported)

        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertEquals(
            ConversationDictationMode.InApp,
            fixture.controller.state.target
                ?.mode,
        )
    }

    @Test
    fun noProbeRunsBeforeTheFirstUseDisclosureIsAccepted() {
        val platform =
            FakePlatform(
                callerAudio = ConversationDictationCallerAudioRequirement.Unknown,
                probeAnswer = ConversationDictationCallerAudioRequirement.Unsupported,
            )
        var disclosureAccepted = false
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue("Keep"), 0) },
                writeDraft = { _, _, _, _ -> error("Routing must not write") },
                providerDisclosureAccepted = { disclosureAccepted },
                markProviderDisclosureAccepted = { disclosureAccepted = true },
            )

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
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sends++
                        if (accept && request.beginDispatch()) {
                            payloads += request.payload
                            true
                        } else {
                            false
                        }
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("recognized")
            advanceUntilIdle()
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
            assertFalse(f.controller.hasDurableSession)
            accept = true
            f.controller.retry()
            advanceUntilIdle()
            f.controller.retry()
            assertEquals(1, sends)
            assertTrue(payloads.isEmpty())
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Unknown delivery preserves the full text but cannot automatically or manually retry transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticDraftRecoveryKeepsUnknownDeliveryNonRetryable() =
        runTest {
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sends++
                        assertTrue(request.beginDispatch())
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("recognized")
            advanceUntilIdle()
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
            assertTrue(failed.draftRecovered)
            repeat(2) { f.controller.onAppForegrounded() }
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            f.controller.retry()
            advanceUntilIdle()
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            assertEquals(1, sends)
            assertFalse(f.controller.hasDurableSession)
        }

    /** Audio Retry appends only its new suffix and never consumes a concurrently edited recovered draft. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun editedRecoveredDraftKeepsRetainedAudioRetryFromSending() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sent += it.payload
                        true
                    },
                )
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            assertEquals("", f.drafts.getValue(key()).text)
            f.edit(key(), TextFieldValue("Draft first edited"))
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("suffix")
            advanceUntilIdle()
            assertEquals(listOf("Draft first"), sent)
            assertEquals("Draft first edited suffix", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** A throwing local membership read cannot strand a completed dispatch in Processing. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedDispatchSurvivesUnavailableLocalMembershipRead() =
        runTest {
            var membershipReadFails = false
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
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
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("recognized")
            advanceUntilIdle()
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
            assertEquals("recognized", failed.retainedTranscript)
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
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sends += 1
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID)
            advanceUntilIdle()
            f.controller.send()
            replyAvailable = false
            f.platform.listener.onResult("recognized")
            advanceUntilIdle()
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            assertEquals(1, f.writes)
            assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
            f.controller.onAppForegrounded()
            f.controller.retry()
            advanceUntilIdle()
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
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
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetAvailable = { true },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.DefinitelyRemoved },
                    targetValidationScope = this,
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("recognized")
            advanceUntilIdle()
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals("recognized", failed.retainedTranscript)
            assertFalse(failed.draftRecovered)
            assertEquals("Draft", f.drafts.getValue(key()).text)
            f.controller.onAppForegrounded()
            advanceUntilIdle()
            assertEquals("Draft", f.drafts.getValue(key()).text)
        }

    /** A deleted reply still waits for the chat's membership check before recovering a refused Send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aDeletedReplyCannotRecoverIntoAnAuthoritativelyRemovedChat() =
        runTest {
            val membership = CompletableDeferred<ConversationDictationTargetValidation>()
            var replyDeleted = false
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetAvailable = { true },
                    targetReplyAvailable = { it == null || !replyDeleted },
                    targetReplyDeleted = { it != null && replyDeleted },
                    targetValidator = { _, _ -> membership.await() },
                    targetValidationScope = this,
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID)
            f.controller.send()
            replyDeleted = true
            f.platform.listener.onResult("recognized")
            assertEquals(0, f.writes)
            assertTrue(f.controller.state is ConversationDictationState.Processing)

            membership.complete(ConversationDictationTargetValidation.DefinitelyRemoved)
            advanceUntilIdle()

            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals("recognized", failed.retainedTranscript)
            assertFalse(failed.draftRecovered)
            assertEquals(0, f.writes)
            assertEquals("Draft", f.drafts.getValue(key()).text)
        }

    /** A detached Retry cannot resurrect a deleted reply if App Lock refused its recovery write. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retryAfterDetachedRecoveryRefusalKeepsTheDeletedReplyOutOfSend() =
        runTest {
            val membership = CompletableDeferred<ConversationDictationTargetValidation>()
            var mounted = true
            var replyDeleted = false
            var locked = false
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetReplyAvailable = { if (mounted) it == null || !replyDeleted else null },
                    targetReplyDeleted = { mounted && it != null && replyDeleted },
                    targetValidator = { _, _ -> membership.await() },
                    targetValidationScope = this,
                    appLocked = { locked },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID)
            f.controller.send()
            replyDeleted = true
            f.platform.listener.onResult("recognized")
            assertTrue(f.controller.state is ConversationDictationState.Processing)
            mounted = false
            locked = true
            membership.complete(ConversationDictationTargetValidation.Available)
            runCurrent()

            val failed = f.controller.state as ConversationDictationState.Failed
            assertNull(failed.target.replyToMessageIdHex)
            assertEquals("recognized", failed.retainedTranscript)
            assertEquals(0, f.writes)

            locked = false
            f.controller.retry()
            runCurrent()
            assertEquals("Draft recognized", f.drafts.getValue(key()).text)
            assertEquals(0, sends)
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
                        draft = TextFieldValue("Draft", TextRange(5)),
                        targetAvailable = { localAvailable },
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                if (validation == ConversationDictationTargetValidation.DefinitelyRemoved) {
                    localAvailable = false
                    f.controller.onTargetRemoved(ACCOUNT, GROUP)
                } else {
                    f.controller.send()
                    f.platform.listener.onResult("recognized")
                }
                advanceUntilIdle()
                val expected =
                    if (validation == ConversationDictationTargetValidation.DefinitelyRemoved) {
                        "Draft"
                    } else {
                        "Draft recognized"
                    }
                assertEquals(expected, f.drafts.getValue(key()).text)
            }
        }

    @Test
    fun failedRecoveryPublishesOnlyWhenTheOriginWriteIsAccepted() {
        var allowWrite = false
        val f = fixture(draft = TextFieldValue("Draft", TextRange(5)), allowDraftWrite = { allowWrite })
        val other = ACCOUNT to "another-group"
        f.edit(other, TextFieldValue("Other draft"))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.send()
        f.platform.listener.onResult("recognized")
        f.controller.onAppForegrounded()
        assertFalse((f.controller.state as ConversationDictationState.Failed).draftRecovered)
        assertEquals("recognized", (f.controller.state as ConversationDictationState.Failed).retainedTranscript)
        assertEquals(0, f.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals(0, f.writes)
        allowWrite = true
        f.controller.onAppForegrounded()
        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertEquals("Draft recognized", f.drafts.getValue(key()).text)
        assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals("Other draft", f.drafts.getValue(other).text)
        assertEquals(0, f.controller.completionRevision(ACCOUNT, other.second))
        f.controller.onAppBackgrounded()
        f.controller.onAppForegrounded()
        assertEquals(1, f.writes)
        f.controller.cancel()
        assertEquals("Draft recognized", f.drafts.getValue(key()).text)
    }
}
