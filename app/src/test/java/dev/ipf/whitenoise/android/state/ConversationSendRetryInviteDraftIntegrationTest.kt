package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftWrite
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Invite acceptance contention retries and composer draft ownership across durable acceptance (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryInviteDraftIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun acceptInviteRetriesAClosedRuntimeWorkerWithoutRollingBackOrReportingAnError() =
        runTest {
            assertInviteRetriesTransientFailure(MarmotKitException.TransportClosed())
        }

    @Test
    fun acceptInviteRetriesAConnectGapWithoutRollingBackOrReportingAnError() =
        runTest {
            assertInviteRetriesTransientFailure(MarmotKitException.Publish("connect relay failed"))
        }

    /** Keeps one logical acceptance pending across typed transient runtime contention. */
    @Test
    fun acceptInviteRetriesTypedContentionWithoutRollingBackOrReportingAnError() =
        runTest {
            val transientFailures =
                listOf(
                    MarmotKitException.AccountWorkerBusy(),
                    MarmotKitException.RuntimeBusy(),
                    MarmotKitException.AccountSessionBusy(),
                    MarmotKitException.StorageBusy("database is locked"),
                )
            transientFailures.forEach { assertInviteRetriesTransientFailure(it) }
        }

    /** Exhaustion restores the authoritative invite once and reports one actionable failure. */
    @Test
    fun acceptInviteRollsBackOnceAfterPersistentContentionExhaustsTheRetryBudget() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    throw MarmotKitException.StorageBusy("database is locked")
                }
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(IDEMPOTENT_CONTENTION_RETRY_ATTEMPTS, attempts)
            assertTrue(controller.group.pendingConfirmation)
            assertTrue(appState.toast?.diagnosticReport?.contains("operation=GROUP_INVITE_ACCEPT") == true)
            assertTrue(appState.toast?.diagnosticReport?.contains("error=RESOURCE_BUSY") == true)
        }

    /** Cancellation restores truthful invite state without presenting an error. */
    @Test
    fun cancellingInviteAcceptanceDuringContentionBackoffRollsBackSilently() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    throw MarmotKitException.AccountWorkerBusy()
                }
            val acceptance = async { controller.acceptInvite(notify = false) }
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(5, attempts)
            assertFalse(controller.group.pendingConfirmation)
            acceptance.cancelAndJoin()
            assertTrue(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    /** A catch-up longer than the original retry budget retains one optimistic acceptance. */
    @Test
    fun acceptsInviteAfterTenSecondsOfWorkerContention() =
        runTest {
            val appState = appState()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    assertFalse(controller.group.pendingConfirmation)
                    assertEquals(null, appState.toast)
                    if (testScheduler.currentTime < 10_000L) throw MarmotKitException.AccountWorkerBusy()
                    group(pendingConfirmation = false)
                }
            val acceptance = async { controller.acceptInvite(notify = false) }
            advanceTimeBy(10_000L)
            assertFalse(acceptance.isCompleted)
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(5, attempts)
            assertTrue(acceptance.await())
            assertEquals(6, attempts)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    /** A repeated tap cannot start another logical accept while the first one is pending. */
    @Test
    fun repeatedInviteTapIsDroppedWhileContentionRetryIsInFlight() =
        runTest {
            val appState = appState()
            val firstAttemptGate = SendGate()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    if (attempts == 1) {
                        firstAttemptGate.pause()
                        throw MarmotKitException.AccountWorkerBusy()
                    }
                    group(pendingConfirmation = false)
                }
            val firstAcceptance = async { controller.acceptInvite(notify = false) }
            firstAttemptGate.entered.await()
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(1, attempts)
            assertEquals(null, appState.toast)
            firstAttemptGate.open()
            assertTrue(firstAcceptance.await())
            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
        }

    @Test
    fun durableAcceptanceClearsTheCapturedComposerDraft() {
        val appState = appState()
        appState.setDraft(GROUP_ID, TextFieldValue("hello"))
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))
        appState.clearDraftAfterSuccessfulSend(pendingClear)
        assertEquals(null, appState.draftFor(GROUP_ID))
    }

    @Test
    fun durableAcceptanceDoesNotClearANewerComposerDraft() {
        val appState = appState()
        appState.setDraft(GROUP_ID, TextFieldValue("first message"))
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))
        appState.setDraft(GROUP_ID, TextFieldValue("next message"))
        appState.clearDraftAfterSuccessfulSend(pendingClear)
        assertEquals("next message", appState.draftFor(GROUP_ID))
    }

    /** A definite post-acceptance failure restores the geometry captured with its draft. */
    @Test
    fun terminalFailureRestoresTheCapturedComposerExpansion() =
        runTest {
            val appState = appState()
            appState.setDraftWithManualExpansion("restore height", 240f)
            val controller =
                textController(appState) { _, _, _, _ ->
                    assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                    throw MarmotKitException.Publish("relay rejected event")
                }
            appState.sendConversationText(controller, "restore height")
            assertEquals(
                manualExpansion(240f),
                appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
        }

    /** A translated pending send restores the original words only while it still owns the reserved draft. */
    @Test
    fun rejectedMountedDictationRecoversOriginalWordsUnlessTheDraftChanged() =
        runTest {
            for (typedWhilePending in listOf(false, true)) {
                val appState = appState()
                val gate = SendGate()
                val controller =
                    textController(appState) { _, _, _, _ ->
                        gate.pause()
                        throw MarmotKitException.Publish("relay rejected event")
                    }
                val generation = appState.composerDraftExpansionBridge.generation(ACCOUNT_REF, GROUP_ID)
                val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "original words")
                val translated = request.translated("translated words")
                val send = async { appState.sendMountedDictationText(controller, translated) }
                gate.entered.await()
                val pending = controller.timeline.single()
                assertEquals("translated words", pending.record.plaintext)
                assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))
                if (typedWhilePending) appState.setDraft(GROUP_ID, TextFieldValue("next message"))

                gate.open()
                assertFalse(send.await())
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                assertEquals(
                    if (typedWhilePending) "next message" else "original words",
                    appState.draftFor(ACCOUNT_REF, GROUP_ID),
                )
            }
        }

    /** Empty cleanup from one Send must not fence another Send's original words. */
    @Test
    fun rejectedSecondDictationRecoversAfterAnEarlierSendSucceeds() {
        checkRejectedSecondDictationRecovers(firstTranslated = true)
    }

    /** An untranslated Send has the same empty reservation even without recovery text. */
    @Test
    fun rejectedSecondDictationRecoversAfterAnEarlierUntranslatedSendSucceeds() {
        checkRejectedSecondDictationRecovers(firstTranslated = false)
    }

    /** A typed send clears its queued save without retiring a later dictation's original words. */
    @Test
    fun rejectedDictationRecoversAfterAnEarlierTypedSendSucceeds() = checkRecoveryAfterTypedSend()

    /** A previously failed save of sent text cannot outlive the recovery or overwrite a newer draft. */
    @Test
    fun typedSendCleanupPreservesRecoveryAndNewerEditsAfterAFailedDraftSave() {
        checkRecoveryAfterTypedSend(failedSave = true)
        checkRecoveryAfterTypedSend(failedSave = true, newerDraft = true)
    }

    private fun checkRecoveryAfterTypedSend(
        failedSave: Boolean = false,
        newerDraft: Boolean = false,
    ) = runMainFixtureTest { cleanup ->
        val gateway = InMemoryMessageDraftGateway()
        val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
        val bridge = appState.composerDraftExpansionBridge
        appState.setDraft(GROUP_ID, TextFieldValue("typed words"))
        if (failedSave) {
            gateway.failSave = true
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            gateway.failSave = false
        }
        val first = SendGate()
        cleanup.releaseOnCleanup(first)
        val controller =
            cleanup.track(
                textController(appState) { _, _, _, text ->
                    if (text != "typed words") throw MarmotKitException.Publish("relay rejected event")
                    first.pause()
                    successfulSendSummary()
                },
            )
        val firstSend = async { appState.sendConversationText(controller, "typed words") }
        first.entered.await()
        assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))
        val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
        val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "next words")
        val nextSend = async { appState.sendMountedDictationText(controller, request.translated("next translation")) }
        runCurrent()
        assertFalse(nextSend.isCompleted)
        if (newerDraft) appState.setDraft(GROUP_ID, TextFieldValue("newer words"))

        first.open()
        assertTrue(firstSend.await())
        assertFalse(nextSend.await())
        bridge.flushText(ACCOUNT_REF, GROUP_ID)
        val expected = if (newerDraft) "newer words" else "next words"
        assertEquals(expected, appState.draftFor(ACCOUNT_REF, GROUP_ID))
        assertEquals(expected, gateway.current?.content)
    }

    private fun checkRejectedSecondDictationRecovers(firstTranslated: Boolean) =
        runMainFixtureTest { cleanup ->
            val gateway = InMemoryMessageDraftGateway()
            val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
            val first = SendGate()
            cleanup.releaseOnCleanup(first)
            val bridge = appState.composerDraftExpansionBridge
            val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
            val firstRequest = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "first words")
            val firstOutgoing = if (firstTranslated) firstRequest.translated("first translation") else firstRequest
            val controller =
                cleanup.track(
                    textController(appState) { _, _, _, text ->
                        if (text != firstOutgoing.payload) throw MarmotKitException.Publish("relay rejected event")
                        first.pause()
                        successfulSendSummary()
                    },
                )
            val nextRequest = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "next words")
            val firstSend = async { appState.sendMountedDictationText(controller, firstOutgoing) }
            first.entered.await()
            val nextSend =
                async { appState.sendMountedDictationText(controller, nextRequest.translated("next translation")) }
            runCurrent()
            assertFalse(nextSend.isCompleted)

            first.open()
            assertTrue(firstSend.await())
            assertFalse(nextSend.await())
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("next words", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("next words", gateway.current?.content)
        }

    /** The credential probe may grant background grace without showing or dismissing App Lock. */
    @Test
    fun rejectedDictationRecoversWhenBackgroundGraceIsGranted() =
        runMainFixtureTest { cleanup ->
            val credentialScheduler = TestCoroutineScheduler()
            // Drain the off-main probe and persistence tasks before fixture teardown joins their scopes.
            cleanup.onCleanup {
                repeat(2) {
                    runCurrent()
                    credentialScheduler.runCurrent()
                }
            }
            val gateway = InMemoryMessageDraftGateway()
            val appState =
                appStateWithNativeDrafts(
                    gateway,
                    StandardTestDispatcher(testScheduler),
                    StandardTestDispatcher(credentialScheduler),
                )
            val context = ApplicationProvider.getApplicationContext<Context>()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            appState.setAppInForeground(true)
            appState.appLock.updateDelay(AppLockDelay.OneMinute)
            appState.appLock.updateRequired(true)
            runCurrent()
            credentialScheduler.runCurrent()
            runCurrent()
            assertTrue(appState.appLock.screenVisible)
            appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            runCurrent()
            credentialScheduler.runCurrent()
            runCurrent()
            val bridge = appState.composerDraftExpansionBridge
            val gate = SendGate()
            cleanup.releaseOnCleanup(gate)
            val controller =
                cleanup.track(
                    textController(appState) { _, _, _, _ ->
                        gate.pause()
                        throw MarmotKitException.Publish("relay rejected event")
                    },
                )
            val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
            val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "original words")
            val send = async { appState.sendMountedDictationText(controller, request.translated("translated words")) }
            withContext(Dispatchers.Default) { withTimeout(5_000L) { gate.entered.await() } }
            appState.setAppInForeground(false)
            assertFalse(appState.appLock.dictationWorkAllowed)
            gate.open()
            assertFalse(withContext(Dispatchers.Default) { withTimeout(5_000L) { send.await() } })
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))

            credentialScheduler.runCurrent()
            runCurrent()
            assertTrue(appState.appLock.dictationWorkAllowed)
            assertFalse(appState.appLock.screenVisible)
            assertEquals("original words", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("original words", gateway.current?.content)
        }

    /** A terminal failure must keep recovery in memory until App Lock releases the draft. */
    @Test
    fun rejectedTranslatedDictationWritesItsDraftOnlyAfterUnlock() = checkRecoveryAfterUnlock()

    /** App Lock can deny background recovery before the lock screen has appeared. */
    @Test
    fun rejectedTranslatedDictationWaitsAfterBackgroundGraceExpires() = checkRecoveryAfterUnlock(expireGrace = true)

    /** An already visible App Lock still defers a Paste and refuses to reserve a Send. */
    @Test
    fun dictatedPasteAndSendWaitWhileLockScreenIsVisible() =
        runMainFixtureTest {
            val gateway = InMemoryMessageDraftGateway()
            val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
            val context = ApplicationProvider.getApplicationContext<Context>()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            appState.appLock.updateRequired(true)
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) { while (!appState.appLock.screenVisible) delay(10L) }
            }
            val bridge = appState.composerDraftExpansionBridge
            val revision = bridge.generation(ACCOUNT_REF, GROUP_ID)
            val original = TextFieldValue("original words")
            assertNull(
                appState.dictation.setConversationDictationDraftIfCurrent(ACCOUNT_REF, GROUP_ID, revision, original),
            )
            assertEquals(
                ConversationDictationDraftWrite.DeferredByHost,
                appState.dictation.writeCompletedDictationDraft(ACCOUNT_REF, GROUP_ID, revision, original),
            )
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertNull(gateway.current)

            appState.setAppInForeground(true)
            appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            val result = appState.dictation.writeCompletedDictationDraft(ACCOUNT_REF, GROUP_ID, revision, original)
            assertTrue(result is ConversationDictationDraftWrite.Written)
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals(original.text, gateway.current?.content)
        }

    private fun checkRecoveryAfterUnlock(expireGrace: Boolean = false) =
        runMainFixtureTest { cleanup ->
            val gateway = InMemoryMessageDraftGateway()
            val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
            val gate = SendGate()
            cleanup.releaseOnCleanup(gate)
            var rejecting = true
            val controller =
                cleanup.track(
                    textController(appState) { _, _, _, _ ->
                        if (rejecting) {
                            gate.pause()
                            throw MarmotKitException.Publish("relay rejected event")
                        }
                        successfulSendSummary()
                    },
                )
            val bridge = appState.composerDraftExpansionBridge
            val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
            val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "original words")
            val send = async { appState.sendMountedDictationText(controller, request.translated("translated words")) }
            gate.entered.await()
            val context = ApplicationProvider.getApplicationContext<Context>()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            appState.appLock.updateRequired(true)
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) { while (!appState.appLock.screenVisible) delay(10L) }
            }
            if (expireGrace) expireBackgroundAppLockGrace(appState)
            assertFalse(appState.appLock.notificationActionsAllowed)
            try {
                gate.open()
                assertFalse(send.await())
                bridge.flushText(ACCOUNT_REF, GROUP_ID)
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertNull(gateway.current)
            } finally {
                appState.setAppInForeground(true)
                appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                Snapshot.sendApplyNotifications()
                runCurrent()
            }
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("original words", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("original words", gateway.current?.content)

            rejecting = false
            controller.retryFailedSend(controller.timeline.single())
            runCurrent()
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertNull(gateway.current)
        }

    /** Advances the real App Lock clock once verified credentials have granted background grace. */
    private suspend fun expireBackgroundAppLockGrace(appState: WhiteNoiseAppState) {
        appState.appLock.updateDelay(AppLockDelay.OneMinute)
        appState.setAppInForeground(true)
        appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        appState.setAppInForeground(false)
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { while (!appState.appLock.notificationActionsAllowed) delay(10L) }
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(AppLockDelay.OneMinute.delayMillis))
        assertFalse(appState.appLock.screenVisible)
    }

    /** Adding a file advances its own revision while the pending send still owns the draft's text. */
    @Test
    fun rejectedTranslatedDictationRecoversTextAlongsideANewAttachment() =
        runMainFixtureTest { cleanup ->
            val gateway = InMemoryMessageDraftGateway()
            val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
            val gate = SendGate()
            cleanup.releaseOnCleanup(gate)
            var rejecting = true
            val controller =
                cleanup.track(
                    textController(appState) { _, _, _, _ ->
                        if (rejecting) {
                            gate.pause()
                            throw MarmotKitException.Publish("relay rejected event")
                        }
                        successfulSendSummary()
                    },
                )
            val bridge = appState.composerDraftExpansionBridge
            val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
            val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "original words")
            val send = async { appState.sendMountedDictationText(controller, request.translated("translated words")) }
            gate.entered.await()
            val file =
                MessageDraftAttachmentFfi(
                    "new-file",
                    "notes.txt",
                    "text/plain",
                    byteArrayOf(1),
                    null,
                    null,
                    null,
                    emptyList(),
                )
            val staged = appState.messageDraftRepository.addAttachment(ACCOUNT_REF, GROUP_ID, file)
            assertTrue(staged is MessageDraftMutationResult.Success)

            gate.open()
            assertFalse(send.await())
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("original words", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("original words", gateway.current?.content)
            assertEquals(listOf(file.id), gateway.current?.mediaAttachments?.map { it.id })

            rejecting = false
            controller.retryFailedSend(controller.timeline.single())
            runCurrent()
            bridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertNull(appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("", gateway.current?.content)
            assertEquals(listOf(file.id), gateway.current?.mediaAttachments?.map { it.id })
        }

    /** A successful Retry consumes the restored draft, while edits made during Retry keep their own draft. */
    @Test
    fun acceptedDictationRetryClearsOnlyTheRestoredDraft() =
        runMainFixtureTest { cleanup ->
            for (typedWhileRetrying in listOf(false, true)) {
                val gateway = InMemoryMessageDraftGateway()
                val appState = appStateWithNativeDrafts(gateway, StandardTestDispatcher(testScheduler))
                val gate = SendGate()
                cleanup.releaseOnCleanup(gate)
                var attempts = 0
                val controller =
                    cleanup.track(
                        textController(appState) { _, _, _, _ ->
                            attempts += 1
                            if (attempts == 1) throw MarmotKitException.Publish("relay rejected event")
                            gate.pause()
                            successfulSendSummary()
                        },
                    )
                val bridge = appState.composerDraftExpansionBridge
                val generation = bridge.generation(ACCOUNT_REF, GROUP_ID)
                val request = ConversationDictationSendRequest(ACCOUNT_REF, GROUP_ID, generation, "", "original words")
                assertFalse(appState.sendMountedDictationText(controller, request.translated("translated words")))
                bridge.flushText(ACCOUNT_REF, GROUP_ID)
                assertEquals("original words", gateway.current?.content)

                val retry = async { controller.retryFailedSend(controller.timeline.single()) }
                gate.entered.await()
                val expected = if (typedWhileRetrying) "next message" else null
                if (expected != null) appState.setDraft(GROUP_ID, TextFieldValue(expected))
                gate.open()
                retry.await()
                bridge.flushText(ACCOUNT_REF, GROUP_ID)
                runCurrent()
                assertEquals(MessageStatus.Sent, controller.timeline.single().status)
                assertEquals(expected, appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(expected, gateway.current?.content)
            }
        }

    private fun appStateWithNativeDrafts(
        gateway: InMemoryMessageDraftGateway,
        dispatcher: CoroutineDispatcher,
        appLockDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(StateBNoDrafts),
        accountIdHexResolver = { ACCOUNT_ID },
        accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
        activeAccountRef = ACCOUNT_REF,
        messageDraftRepository = MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher),
        appLockPersistenceDispatcher = appLockDispatcher,
    )

    /** A stale durable callback cannot remove geometry selected for a newer draft generation. */
    @Test
    fun lateDurableAcceptanceCannotDeleteANewerDraftsComposerExpansion() =
        runTest {
            val appState = appState()
            appState.setDraftWithManualExpansion("first", 240f)
            val publishGate = SendGate()
            val controller =
                textController(appState) { _, _, _, _ ->
                    publishGate.pause()
                    successfulSendSummary()
                }
            val send = async { appState.sendConversationText(controller, "first") }
            publishGate.entered.await()
            assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
            appState.setDraftWithManualExpansion("next", 300f)
            publishGate.open()
            send.await()
            assertEquals(
                manualExpansion(300f),
                appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
        }

    @Test
    fun preAcceptanceFailureKeepsTheComposerDraftForRehydration() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("survives restart"))
            val controller =
                textController(appState) { _, _, _, _ ->
                    throw MarmotKitException.Publish("relay rejected event")
                }
            appState.sendConversationText(controller, "survives restart")
            assertEquals("survives restart", appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    private fun pendingInviteController(
        appState: WhiteNoiseAppState,
        acceptor: InviteAcceptor,
    ) = ConversationController(
        appState = appState,
        initialGroup = group(pendingConfirmation = true),
        initialMemberSnapshot = memberSnapshot(),
        inviteAcceptor = acceptor,
    )

    private suspend fun assertInviteRetriesTransientFailure(failure: Throwable) {
        val appState = appState()
        var attempts = 0
        lateinit var controller: ConversationController
        controller =
            pendingInviteController(appState) { account, groupIdHex ->
                attempts += 1
                assertEquals(ACCOUNT_REF, account)
                assertEquals(GROUP_ID, groupIdHex)
                assertFalse(controller.group.pendingConfirmation)
                if (attempts == 1) throw failure
                group(pendingConfirmation = false)
            }
        assertTrue(controller.acceptInvite(notify = false))
        assertEquals(2, attempts)
        assertFalse(controller.group.pendingConfirmation)
        assertEquals(null, appState.toast)
    }

    private fun WhiteNoiseAppState.setDraftWithManualExpansion(
        text: String,
        heightDp: Float,
    ) {
        setDraft(GROUP_ID, TextFieldValue(text))
        composerExpansionStateRetention.update(
            ACCOUNT_REF,
            GROUP_ID,
            manualExpansion(heightDp),
            composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        )
    }
}
