package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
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
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerCompletionModeTest : ConversationDictationControllerHarness() {
    /** A composer edit made while speaking is part of the Send, never a reason to block it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendWithAChangedDraftSendsTheEditedComposer() =
        runTest {
            val sent = mutableListOf<String>()
            var notices = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    onSendBlocked = { notices++ },
                    sendTranscriptIfOriginUnchanged = recordPayloads(sent),
                )
            f.start()
            f.controller.send()
            f.editDraft("New draft")
            f.onResult("recognized words")
            advanceUntilIdle()
            assertEquals(0, notices)
            assertEquals(listOf("New draft recognized words"), sent)
            f.assertIdle("")
        }

    /** Explicit choices replace each other while the same recognition tail is pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun latestExplicitModeOwnsPendingRecognition() =
        runTest {
            for (sendLast in listOf(false, true)) {
                val sent = mutableListOf<String>()
                val f = sendFixture(this, send = recordPayloads(sent, claimDispatch = true))
                f.start()
                f.controller.send()
                assertTrue(f.controller.completionActionsEnabled)
                f.controller.paste()
                if (sendLast) f.controller.send()
                f.onResult("tail")
                advanceUntilIdle()
                assertEquals(if (sendLast) listOf("Draft tail") else emptyList<String>(), sent)
                assertEquals(if (sendLast) "" else "Draft tail", f.text)
            }
        }

    /** A replaced explicit Send's asynchronous answer cannot reject an accepted Paste. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteRetiresExplicitSendValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var sends = 0
            val f =
                sendFixture(this, targetValidator = { _, _ -> validation.await() }, send = countSend { sends++ })
            f.start()
            runCurrent()
            f.controller.send()
            f.onResult("tail")
            runCurrent()
            f.controller.paste()
            assertEquals("Draft tail", f.text)
            validation.complete(ConversationDictationTargetValidation.DefinitelyRemoved)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Draft tail", f.text)
        }

    /** Repeated taps on the selected Send spinner reuse its held membership probe. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun repeatedSendReusesPendingValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var checks = 0
            var sends = 0
            val f =
                sendFixture(
                    this,
                    targetValidator = { _, _ ->
                        checks++
                        validation.await()
                    },
                ) { request -> request.beginDispatch().also { if (it) sends++ } }
            f.start()
            runCurrent()
            f.controller.send()
            f.onResult("tail")
            runCurrent()
            repeat(20) { f.controller.send() }
            runCurrent()
            assertEquals(1, checks)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
        }

    /** Normal Paste waits for the exact host-deferred write and never chooses Send. */
    @Test
    fun pasteDuringLockCompletesExactlyOnceAfterUnlock() {
        var locked = false
        var sends = 0
        val f = lockedPasteFixture(locked = { locked }, onSend = { sends++ })
        f.startLockedPaste { locked = true }
        assertEquals(0, f.writes)
        f.assertFailed(reason = ConversationDictationFailure.DraftWriteDeferred)
        f.controller.onAppForegrounded()
        assertEquals(0, f.writes)
        locked = false
        f.controller.onAppForegrounded()
        f.assertIdle("Draft accepted", expectedWrites = 1)
        f.controller.onAppForegrounded()
        assertEquals(1, f.writes)
        assertEquals(0, sends)
    }

    /** A throwing deferred retry retains the transcript without a second write or Send. */
    @Test
    fun lockedPasteRetryThrowRetainsTextWithoutFallback() {
        var locked = false
        var attempts = 0
        var sends = 0
        val f =
            lockedPasteFixture(
                locked = { locked },
                allowDraftWrite = {
                    attempts++
                    error("write refused by host")
                },
                onSend = { sends++ },
            )
        f.startLockedPaste { locked = true }
        assertEquals(0, attempts)
        locked = false
        f.controller.onAppForegrounded()
        f.assertFailed(
            reason = ConversationDictationFailure.Unknown,
            cause = ConversationDictationFailure.DraftWriteRefused,
            retained = "accepted",
            expectedText = "Draft",
        )
        assertEquals(1, attempts)
        assertEquals(0, f.writes)
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals(1, attempts)
        assertEquals(0, sends)
    }

    /** Unlock cannot replace a newer editor revision with the captured deferred value. */
    @Test
    fun lockedPasteRetryPreservesInterveningEditorRevision() {
        var locked = false
        var attempts = 0
        var sends = 0
        val f =
            lockedPasteFixture(
                locked = { locked },
                allowDraftWrite = {
                    attempts++
                    true
                },
                onSend = { sends++ },
            )
        f.startLockedPaste { locked = true }
        f.editDraft("New editor text")
        locked = false
        f.controller.onAppForegrounded()
        val failed = f.assertFailed(cause = ConversationDictationFailure.DraftWriteRefused, retained = "accepted")
        assertEquals(true, failed.draftSuperseded)
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals("New editor text", f.text)
        assertEquals(0, attempts)
        assertEquals(0, f.writes)
        assertEquals(0, sends)
    }

    /** Authoritative removal is a retained failure, not a promise that unlocking will fix it. */
    @Test
    fun lockedPasteRetryRejectsRemovedOriginWithoutWriting() {
        var locked = false
        var available = true
        var attempts = 0
        var sends = 0
        val f =
            lockedPasteFixture(
                locked = { locked },
                targetAvailable = { available },
                allowDraftWrite = {
                    attempts++
                    true
                },
                onSend = { sends++ },
            )
        f.startLockedPaste { locked = true }
        available = false
        locked = false
        f.controller.onAppForegrounded()
        f.assertFailed(
            reason = ConversationDictationFailure.Unknown,
            cause = ConversationDictationFailure.DraftWriteRefused,
            retained = "accepted",
        )
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals("Draft", f.text)
        assertEquals(0, attempts)
        assertEquals(0, f.writes)
        assertEquals(0, sends)
    }

    /** An unlocked CAS refusal stays a real failure, rather than a claim that the host is locked. */
    @Test
    fun pasteRefusalDoesNotClaimHostDeferral() {
        val f = fixture(draft = TextFieldValue("Draft"), allowDraftWrite = { false })
        f.pasteAndResult("accepted")
        f.assertFailed(reason = ConversationDictationFailure.Unknown)
        assertEquals(0, f.writes)
    }

    /** The production app-lock write fence defers recovery and unlock writes it exactly once. */
    @Test
    fun focusInterruptionDefersDraftWriteUntilAppUnlock() {
        for (pendingAudio in listOf(false, true)) {
            var locked = false
            var evaluatingUnlock = false
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    appLocked = { locked },
                    appUnlockEvaluationPending = { evaluatingUnlock },
                )
            f.startSegment("accepted")
            f.platform.pendingCallerAudio = pendingAudio
            locked = true
            f.controller.interruptForAudioFocusLoss()
            assertEquals("Draft", f.text)
            assertEquals(0, f.writes)
            assertTrue(f.controller.hasUnrecoveredTranscript)
            if (pendingAudio) assertTrue(f.platform.pendingCallerAudio)
            f.controller.onAppForegrounded()
            assertEquals(0, f.writes)
            locked = false
            evaluatingUnlock = true
            f.controller.onAppForegrounded()
            assertEquals(0, f.writes)
            evaluatingUnlock = false
            f.controller.onAppForegrounded()
            assertEquals("Draft accepted", f.text)
            assertEquals(1, f.writes)
            f.controller.onAppForegrounded()
            assertEquals(1, f.writes)
            if (pendingAudio) assertTrue(f.platform.pendingCallerAudio)
        }
    }

    /** Lock defers restoration of an admitted but rejected send without replaying transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockDefersRejectedSendRestorationWithoutSendingAgain() =
        runTest {
            runLockedRejectedSend(editBeforeUnlock = null, expectedText = "Draft tail")
        }

    /** Deferring restoration never overwrites an editor revision created after the admitted clear. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockDeferredRejectedSendPreservesNewerEditorRevision() =
        runTest {
            runLockedRejectedSend(editBeforeUnlock = "New edit", expectedText = "New edit Draft tail")
        }

    /** Focus loss and surrender use the controller's preserving path, never its Cancel action. */
    @Test
    fun focusInterruptionPreservesAcceptedTextAndRejectsLateCallbacks() {
        for (surrender in listOf(false, true)) {
            var sends = 0
            var captureClosures = 0
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    onAfterAudioCapture = { captureClosures++ },
                    sendTranscriptIfOriginUnchanged = countSend { sends++ },
                )
            var onChange: (Int) -> Unit = {}
            var onSurrender: () -> Unit = {}
            val lease =
                ConversationDictationAudioFocusLease(
                    requestFocus = { change, surrenderCallback ->
                        onChange = change
                        onSurrender = surrenderCallback
                        true
                    },
                    abandonFocus = {},
                    postToMain = { it() },
                    endCapture = f.controller::interruptForAudioFocusLoss,
                )
            f.startSegment("accepted")
            val handoff =
                dev.ipf.whitenoise.android.state
                    .ConversationDictationMediaHandoff(idleDictationPlaybackHandoff(), lease)
            handoff.beforeRecognition(requireNotNull(f.controller.state.target).copy(pauseOtherAudio = true))
            val capture = f.platform.session
            val closuresBeforeInterruption = captureClosures
            if (surrender) onSurrender() else onChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(capture.destroyed)
            assertTrue(captureClosures > closuresBeforeInterruption)
            assertTrue(capture.cancelled)
            assertFalse(f.controller.ownsMicrophone)
            val notice =
                f.assertFailed(reason = ConversationDictationFailure.Interrupted, expectedText = "Draft accepted")
            assertTrue(notice.draftRecovered)
            assertTrue(notice.recognitionIncomplete)
            val writesAfterInterruption = f.writes
            assertEquals(0, sends)
            onChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
            assertEquals("notice must not append saved text twice", writesAfterInterruption, f.writes)
            assertEquals("Draft accepted", f.text)
            handoff.afterAudioCapture()
        }
    }

    /** Empty, microphone-free focus interruption still tells the user why dictation stopped. */
    @Test
    fun focusInterruptionWithoutTextOrPcmPublishesInterruptedNotice() {
        val f = fixture(draft = TextFieldValue("Draft"))
        f.start()
        assertFalse(f.platform.pendingCallerAudio)
        f.controller.interruptForAudioFocusLoss()
        val notice = f.assertFailed(reason = ConversationDictationFailure.Interrupted, expectedText = "Draft")
        assertTrue(notice.recognitionIncomplete)
        assertEquals(0, f.writes)
        assertFalse(f.controller.ownsMicrophone)
    }

    /** An unavailable original target cannot receive interruption text through another owner. */
    @Test
    fun focusInterruptionRespectsUnavailableOriginalTargetAndConcurrentDraft() {
        for (available in listOf(false, true)) {
            var targetAvailable = true
            var sends = 0
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetAvailable = { targetAvailable },
                    sendTranscriptIfOriginUnchanged = countSend { sends++ },
                )
            f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other draft")
            f.startSegment("accepted")
            f.editDraft("New draft", atEnd = true)
            targetAvailable = available
            f.controller.interruptForAudioFocusLoss()
            assertEquals(if (available) "New draft accepted" else "New draft", f.text)
            assertEquals("Other draft", f.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
            assertEquals(0, sends)
            if (!available) {
                val failed = f.assertFailed(retained = "accepted")
                assertEquals(ConversationDictationFailure.Interrupted, failed.cause ?: failed.reason)
                assertEquals(ACCOUNT, failed.target.accountRef)
                assertEquals(GROUP, failed.target.groupIdHex)
            }
        }
    }

    /** Unrecognized captured audio is recovery work even when accepted text is empty. */
    @Test
    fun focusInterruptionRetainsAudioWithoutAcceptedTranscript() {
        val f = fixture(draft = TextFieldValue("Draft"))
        f.start()
        f.platform.pendingCallerAudio = true
        f.controller.interruptForAudioFocusLoss()
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("Draft", f.text)
        assertTrue(f.isFailed || f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
    }

    /** A button press while the automatic endpoint drains its tail owns delivery, not the default. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendOverridesAutomaticPasteWhileTailIsProcessing() =
        runTest {
            val sent = mutableListOf<String>()
            val active =
                silenceOverrideFixture(
                    this,
                    ConversationDictationDeliveryMode.PasteIntoDraft,
                    recordPayloads(sent, claimDispatch = true),
                )
            assertTrue(active.controller.completionActionsEnabled)
            active.controller.send()
            active.finishPending("final tail")
            advanceUntilIdle()
            assertEquals(listOf("Draft final tail"), sent)
            assertEquals("", active.text)
        }

    /** A deliberate Paste must also override automatic Send before dispatch is claimed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteOverridesAutomaticSendWhileTailIsProcessing() =
        runTest {
            var sends = 0
            val active =
                silenceOverrideFixture(
                    this,
                    ConversationDictationDeliveryMode.SendOnFinish,
                    countSend { sends += 1 },
                )
            active.controller.paste()
            active.finishPending("final tail")
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Draft final tail", active.text)
        }

    /** Explicit Paste completes locally while the automatic Send's membership probe is pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteOverridesAutomaticSendDuringAuthoritativeValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var sends = 0
            var checks = 0
            val active =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidationScope = this,
                    targetValidator = { _, _ ->
                        checks++
                        validation.await()
                    },
                    sendTranscriptIfOriginUnchanged = countSend { sends++ },
                )
            active.start()
            runCurrent()
            active.onResult("dictated")
            active.scheduler.advanceBy(3_000L)
            runCurrent()
            assertEquals(1, checks)
            assertTrue(active.controller.completionActionsEnabled)
            active.controller.paste()
            assertEquals("Draft dictated", active.text)
            validation.complete(ConversationDictationTargetValidation.Indeterminate)
            advanceUntilIdle()
            assertEquals(0, sends)
            active.assertIdle("Draft dictated")
        }

    /** A destroyed service's old membership probe cannot dispatch a replacement logical session. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun staleValidationCannotDispatchReplacementAfterServiceDeath() =
        runTest {
            val original = CompletableDeferred<ConversationDictationTargetValidation>()
            val retried = CompletableDeferred<ConversationDictationTargetValidation>()
            var checks = 0
            var sends = 0
            val active =
                sendFixture(
                    this,
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> if (checks++ == 0) original.await() else retried.await() },
                ) {
                    sends++
                    it.beginDispatch()
                }
            active.sendAndResult("dictated")
            runCurrent()
            active.destroyService()
            assertTrue(active.isIdle)
            active.start()
            active.scheduler.runDelay(500L)
            active.controller.send()
            active.onResult("new text")
            runCurrent()
            assertEquals(2, checks)
            original.complete(ConversationDictationTargetValidation.Available)
            runCurrent()
            assertEquals(0, sends)
            assertTrue(active.isProcessing)
            retried.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
            assertTrue(active.isIdle)
        }

    @Test
    fun refusedReplyStartDoesNotPublishAnActiveSession() {
        ShadowLog.clear()
        DictationDiagnostics.activeSession = 0
        val active = fixture(targetReplyAvailable = { false })
        assertFalse(active.startReply())
        assertEquals(0L, DictationDiagnostics.activeSession)
        assertTrue(ShadowLog.getLogsForTag("WNDictation").none { it.msg.contains("event=session_started") })
    }

    @Test
    fun visibilityTraceEmitsOnlyOriginTransitions() {
        val active = fixture()
        active.start()
        ShadowLog.clear()
        val lifecycle = DictationDiagnosticLifecycle()
        lifecycle.originVisibility({ active.controller }) { true }
        lifecycle.originVisibility({ active.controller }) { true }
        lifecycle.originVisibility({ active.controller }) { false }
        val entries = ShadowLog.getLogsForTag("WNDictation").mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
        val changes = entries.filter { it["event"] == "origin_visibility" }
        assertEquals(listOf(true, false), changes.map { it["visible"] })
        assertTrue(changes.all { it["session"] == 1L })
    }

    @Test
    fun lateInternalCaptureClosureIsNotARejectedProviderCallback() {
        val active = fixture(platform = FakePlatform(deferCaptureCompletion = true))
        active.start()
        active.platform.listener.onReady()
        val session = active.platform.session
        active.controller.stop()
        active.onResult("captured")
        ShadowLog.clear()
        session.completeCapture()
        assertTrue(ShadowLog.getLogsForTag("WNDictation").none { it.msg.contains("event=callback_rejected") })
    }

    @Test
    fun idleVisibilityHooksDoNotInitializeTheController() {
        DictationDiagnostics.activeSession = 0
        val lifecycle = DictationDiagnosticLifecycle()
        lifecycle.originVisibility({ error("Idle controller must remain lazy") }) { true }
        lifecycle.foreground { error("Idle controller must remain lazy") }
    }

    @Test
    fun processingBackgroundAndServiceLossHaveCorrelatedCausalDiagnostics() {
        ShadowLog.clear()
        val active = fixture(draft = TextFieldValue("PRIVATE_DRAFT"))
        active.start()
        active.platform.listener.onReady()
        active.controller.stop()
        active.controller.onAppBackgrounded()
        assertTrue(active.isProcessing)
        active.destroyService()
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(
            logs.contains(
                "event=app_visibility foreground=false durable=true phase=Processing outcome=continued session=1",
            ),
        )
        assertTrue(logs.contains("event=session_abort reason=service_destroyed accepted=true"))
        assertTrue(logs.contains("event=state_changed session=1 from=Processing to=Idle"))
        val retained = ShadowLog.getLogsForTag("WNDictation").mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
        assertTrue(
            retained.any {
                it["event"] == "app_visibility" && it["phase"] == "Processing" && it["outcome"] == "continued"
            },
        )
        assertTrue(retained.any { it["event"] == "foreground_service_start" && it["requested"] == true })
        assertFalse(logs.contains("PRIVATE_DRAFT"))
        assertFalse(logs.contains(ACCOUNT))
        assertFalse(logs.contains(GROUP))
    }

    @Test
    fun processingTimeoutTraceNamesItsDeadlineAndRecoveryCause() {
        ShadowLog.clear()
        val active = fixture()
        active.start()
        active.platform.listener.onReady()
        active.controller.stop()
        active.scheduler.runDelay(20_000L)
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(logs.contains("event=watchdog_fired session=1 phase=processing accepted=true"))
        assertTrue(logs.contains("event=failure_recovery failure=TimedOut"))
        assertTrue(active.isFailed)
    }

    /** Distinguishes an audio-drain timeout from a rejected callback in diagnostic outcomes. */
    @Test
    fun callerAudioDrainAndStaleCallbackHaveDistinctDiagnosticOutcomes() {
        ShadowLog.clear()
        val active = fixture()
        active.startPending()
        val stale = active.platform.listener
        active.onResult("PRIVATE_SPEECH")
        active.scheduler.runDelay(500L)
        active.controller.paste()
        active.scheduler.advanceBy(90_000L)
        active.controller.retry()
        active.scheduler.runDelay(500L)
        active.platform.listener.onReady()
        active.scheduler.runDelay(90_000L)
        stale.onResult("PRIVATE_STALE")
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(logs.contains("event=watchdog_fired session=1 phase=caller_audio_drain"))
        assertTrue(logs.contains("event=callback_rejected callback_session=1"))
        assertFalse(logs.contains("PRIVATE_"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unacceptedSendRecoversTranscriptAndKeepsCapturedReply() =
        runTest {
            var dispatched: ConversationDictationSendRequest? = null
            val f =
                fixture(
                    draft = draftOf("typed", atEnd = true),
                    targetReplyAvailable = { true },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        dispatched = it
                        false
                    },
                )
            f.startReply()
            assertEquals(
                REPLY_MESSAGE_ID,
                f.controller.state.target
                    ?.replyToMessageIdHex,
            )
            f.controller.send()
            f.onResult("reply by voice")
            advanceUntilIdle()

            assertEquals(REPLY_MESSAGE_ID, dispatched?.replyToMessageIdHex)
            f.assertIdle("typed reply by voice")
        }

    @Test
    fun changedReplyIdentityRecoversTextWithoutChangingReplyOrigin() = verifyReplyPasteRecovery(afterStart = false)

    @Test
    fun detachedReplyPasteRecoversTextWithoutLosingReplyFailure() = verifyReplyPasteRecovery(afterStart = null)

    @Test
    fun nonReplyPasteRecoversTextWithoutRetargetingItsSend() {
        var replyMatches = true
        val f = fixture(draft = draftOf("Keep", atEnd = true), targetReplyAvailable = { replyMatches })
        f.start()
        replyMatches = false
        f.controller.paste()
        f.onResult("must remain standalone")

        assertEquals("Keep must remain standalone", f.text)
        assertEquals(1, f.writes)
        assertNull(
            f.controller.state.target
                ?.replyToMessageIdHex,
        )
    }

    private fun verifyReplyPasteRecovery(afterStart: Boolean?) {
        var replyAvailable: Boolean? = true
        val f = fixture(draft = draftOf("Keep", atEnd = true), targetReplyAvailable = { replyAvailable })
        f.startReply()
        replyAvailable = afterStart
        f.controller.paste()
        f.onResult("must remain a reply")
        f.assertIdle("Keep must remain a reply", expectedWrites = 1)
    }

    private fun lockedPasteFixture(
        locked: () -> Boolean,
        targetAvailable: () -> Boolean = { true },
        allowDraftWrite: () -> Boolean = { true },
        onSend: () -> Unit,
    ): Fixture =
        fixture(
            draft = draftOf("Draft", atEnd = true),
            appLocked = locked,
            targetAvailable = targetAvailable,
            allowDraftWrite = allowDraftWrite,
            sendTranscriptIfOriginUnchanged = countSend(onSend = onSend),
        )

    private fun Fixture.startLockedPaste(lock: () -> Unit) {
        start()
        controller.paste()
        lock()
        onResult("accepted")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.runLockedRejectedSend(
        editBeforeUnlock: String?,
        expectedText: String,
    ) {
        var locked = false
        var sends = 0
        val f =
            fixture(
                draft = draftOf("Draft", atEnd = true),
                appLocked = { locked },
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = { request ->
                    sends++
                    assertTrue(request.beginDispatch())
                    locked = true
                    request.onDispatchRejectedBeforeTransport()
                    request.onDispatchRejectedBeforeTransport()
                    false
                },
            )
        f.sendAndResult("tail")
        advanceUntilIdle()
        if (editBeforeUnlock == null) {
            assertEquals("", f.text)
            assertEquals(1, sends)
        } else {
            f.editDraft(editBeforeUnlock, atEnd = true)
        }
        locked = false
        f.controller.onAppForegrounded()
        assertEquals(expectedText, f.text)
        f.controller.onAppForegrounded()
        assertEquals(expectedText, f.text)
        assertEquals(1, sends)
    }

    private fun silenceOverrideFixture(
        scope: CoroutineScope,
        mode: ConversationDictationDeliveryMode,
        send: suspend (ConversationDictationSendRequest) -> Boolean,
    ): Fixture {
        val platform = callerAudioPlatform(silenceMillis = 0L)
        return fixture(
            draft = draftOf("Draft", atEnd = true),
            platform = platform,
            finishAfterSilenceMillis = { 3_000L },
            silenceDeliveryMode = { mode },
            targetValidationScope = scope,
            sendTranscriptIfOriginUnchanged = send,
        ).apply {
            start()
            platform.capturedSilenceMillis = 3_000L
            scheduler.advanceBy(3_000L)
        }
    }

    private fun idleDictationPlaybackHandoff() =
        dev.ipf.whitenoise.android.state.ConversationDictationPlaybackHandoff(
            ttsState = {
                dev.ipf.whitenoise.android.audio.tts.TtsState
                    .Idle()
            },
            ttsGeneration = { 0L },
            pauseTts = {},
            resumeTts = {},
            pauseVoice = { null },
            resumeVoice = { false },
        )
}
