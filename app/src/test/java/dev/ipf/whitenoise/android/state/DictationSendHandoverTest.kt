package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.DictationForegroundTestPlatform
import dev.ipf.whitenoise.android.audio.completeAfterSilence
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowTrace
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Drives the real send path to every place it can wait, and takes the dictation back there (#5926). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DictationSendHandoverTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Stops trace recording, so no later test reads this one's sections. */
    @After
    fun stopTracing() = ShadowTrace.reset()

    /** Paste and Cancel win over a send that waits for its recipient, an earlier message or the group lock. */
    @Test
    fun aWaitingDetachedSendCanBePastedOrCancelledAndSendsNothing() =
        runBlocking {
            for (wait in SendWait.entries) {
                for (paste in listOf(true, false)) {
                    val fixture = fixture(attachConversationController = false)
                    val release = hold(fixture, wait)
                    val dictation = sendDictation(fixture)
                    awaitUntil("$wait holds the send") { release.reached() }

                    assertTrue("$wait", dictation.completionActionsEnabled)
                    assertFalse("$wait", dictation.deliveryInProgress)
                    if (paste) dictation.paste() else dictation.cancel()
                    release.open()
                    settle()

                    assertEquals("$wait", 0, fixture.calls.tokenSend.get())
                    val expected = if (paste) "Hello dictated friend" else "Hello friend"
                    assertEquals("$wait", expected, fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                    assertTrue("$wait", dictation.state is ConversationDictationState.Idle)
                }
            }
        }

    /** A plain dictation finishes a chosen Send or Paste after leaving the app with immediate App Lock. */
    @Test
    fun backgroundPlainDictationStillSendsOrPastesWithImmediateAppLock() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            val drafts =
                MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), Dispatchers.Unconfined)
            val fixture = fixture(attachConversationController = false, drafts = drafts)
            val app = fixture.appState
            val context = ApplicationProvider.getApplicationContext<Context>()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            app.setAppInForeground(true)
            app.appLock.updateDelay(AppLockDelay.Immediately)
            app.appLock.updateRequired(true)
            awaitUntil("App Lock asks for authentication") { app.appLock.screenVisible }

            for (paste in listOf(false, true)) {
                app.setAppInForeground(true)
                app.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                val platform = DictationForegroundTestPlatform()
                val dictation = beginDictation(fixture, platform)
                if (paste) dictation.paste() else dictation.send()
                app.setAppInForeground(false)
                assertFalse(app.appLock.screenVisible)
                assertFalse(app.appLock.dictationWorkAllowed)
                platform.listener.onResult("dictated")
                awaitUntil("plain dictation completes") { dictation.state is ConversationDictationState.Idle }
                if (!paste) awaitUntil("the plain Send reaches MDK") { fixture.calls.tokenSend.get() == 1 }
                withTimeout(WAIT_MS) { app.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID) }
                assertEquals(1, fixture.calls.tokenSend.get())
                if (paste) {
                    assertEquals("Hello dictated friend", app.draftFor(ACCOUNT_REF, GROUP_ID))
                    assertEquals("Hello dictated friend", gateway.current?.content)
                } else {
                    assertTrue(app.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
                    assertTrue(gateway.current?.content.isNullOrEmpty())
                }
            }
        }

    /** The first MDK send call ends the choice: taps during it change nothing and one message goes out. */
    @Test
    fun theFirstNativeSendCallTurnsPasteAndCancelOff() =
        runBlocking {
            for (wait in SendWait.entries) {
                val fixture = fixture(attachConversationController = false)
                val calling = CountDownLatch(1)
                val answer = CountDownLatch(1)
                fixture.calls.onTokenSendAttempt = {
                    calling.countDown()
                    assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
                }
                val release = hold(fixture, wait)
                val dictation = sendDictation(fixture)
                awaitUntil("$wait holds the send") { release.reached() }
                release.open()
                awaitUntil("$wait reaches MDK") { calling.count == 0L }

                assertTrue("$wait", dictation.deliveryInProgress)
                assertFalse("$wait", dictation.completionActionsEnabled)
                dictation.paste()
                dictation.cancel()
                answer.countDown()
                awaitUntil("$wait completes") { dictation.state is ConversationDictationState.Idle }

                assertEquals("$wait", 1, fixture.calls.send.get())
                assertTrue("$wait", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            }
        }

    /** MDK may already own a message whose first attempt failed, so its retry keeps Paste and Cancel off. */
    @Test
    fun aTemporaryNativeFailureKeepsPasteAndCancelOffDuringTheRetry() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            val dictation = sendDictation(fixture)
            awaitUntil("the first attempt fails") { fixture.calls.localSendStatusReads.get() == 1 }
            settle()

            assertEquals("the retry has not started", 1, fixture.calls.tokenSend.get())
            assertTrue(dictation.deliveryInProgress)
            assertFalse(dictation.completionActionsEnabled)
            dictation.paste()
            dictation.cancel()
            awaitUntil("the retry is accepted") { dictation.state is ConversationDictationState.Idle }

            assertEquals(1, fixture.calls.send.get())
            val tokens = fixture.calls.sendTokens.toSet()
            assertEquals("both attempts carry one token", 1, tokens.size)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    /** A retry that may no longer send says delivery is unknown, because MDK may own the first attempt. */
    @Test
    fun aRetryRefusedAfterTheHandoverLeavesDeliveryUnknown() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            fixture.calls.onTokenSendAttempt = {
                fixture.appState.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, PEER_ID)
            }
            val dictation = sendDictation(fixture)
            awaitUntil("the retry is refused") { dictation.state !is ConversationDictationState.Processing }

            val failed = dictation.state as? ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed?.reason)
            assertTrue("the composer's own Send stays blocked", dictation.completionControlsRequired)
            dictation.retry()
            dictation.send()
            settle()
            assertEquals("nothing sends the text again", 1, fixture.calls.tokenSend.get())
        }

    /** In the open chat the pending message is the handover, so dictation ends while MDK is still being asked. */
    @Test
    fun theOpenChatHandsOverWithItsPendingMessage() =
        runBlocking {
            val fixture = fixture()
            val calling = CountDownLatch(1)
            val answer = CountDownLatch(1)
            fixture.calls.onTokenSendAttempt = {
                calling.countDown()
                assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val dictation = sendDictation(fixture)
            awaitUntil("the send reaches MDK") { calling.count == 0L }

            assertEquals(1, fixture.conversationController.timeline.size)
            assertTrue(dictation.state is ConversationDictationState.Idle)
            dictation.paste()
            dictation.cancel()
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertEquals("MDK has not answered", 0, fixture.calls.send.get())
            answer.countDown()
            awaitUntil("the message is accepted") { fixture.calls.send.get() == 1 }
            settle()

            assertEquals(1, fixture.calls.tokenSend.get())
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    /** Definite rejection restores the original caret and height unless the user has started a fresh draft. */
    @Test
    fun rejectedMountedPlainDictationRestoresItsReservedDraftUnlessReplaced() =
        runBlocking {
            for (replaceDraft in listOf(false, true)) {
                val fixture = fixture(sendResult = { throw MarmotKitException.Publish("relay rejected event") })
                val app = fixture.appState
                val calling = CountDownLatch(1)
                val answer = CountDownLatch(1)
                fixture.calls.onTokenSendAttempt = {
                    calling.countDown()
                    assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
                }
                val original = TextFieldValue("Hello friend", TextRange(5))
                val replacement = TextFieldValue("new message", TextRange(3))
                val originalHeight = retainExpansion(app)

                try {
                    sendDictation(fixture)
                    awaitUntil("the send reaches MDK") { calling.count == 0L }
                    assertTrue(app.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
                    val pending = fixture.conversationController.timeline.single()
                    assertEquals(MessageStatus.Pending, pending.status)
                    if (replaceDraft) app.setDraft(ACCOUNT_REF, GROUP_ID, replacement)
                } finally {
                    answer.countDown()
                }

                awaitUntil("the definite rejection is shown") {
                    val message = fixture.conversationController.timeline.singleOrNull()
                    message?.status == MessageStatus.Failed
                }
                val failed = fixture.conversationController.timeline.single()
                assertEquals("Hello dictated friend", failed.record.plaintext)
                assertEquals(
                    if (replaceDraft) replacement else original,
                    app.draftStore.getDraft(ACCOUNT_REF, GROUP_ID)?.textFieldValue,
                )
                if (!replaceDraft) assertEquals(originalHeight, fixture.expansion(GROUP_ID))
            }
        }

    /** A second Send chosen before draft restoration keeps its words for review. */
    @Test
    fun aWaitingDictationDoesNotSendTextRestoredByAnEarlierRejection() {
        checkSecondDictationAfterRestore(SecondSend.AlreadyChosen)
    }

    /** Reserving an empty field for a second send still lets the first rejected send recover its draft. */
    @Test
    fun reservingAnEmptyDraftKeepsRecoveryForTheEarlierSend() =
        runBlocking {
            val fixture = fixture(sendResult = { throw MarmotKitException.Publish("relay rejected event") })
            val app = fixture.appState
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val releaseSecond = CountDownLatch(1)
            fixture.calls.onTokenSendAttempt = {
                val release = if (fixture.calls.tokenSend.get() == 0) releaseFirst else releaseSecond
                firstEntered.countDown()
                assertTrue(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val platform = DictationForegroundTestPlatform()
            try {
                val dictation = sendDictation(fixture, platform = platform)
                awaitUntil("the first send reaches MDK") { firstEntered.count == 0L }
                assertTrue(dictation.requestStart(ACCOUNT_REF, GROUP_ID, TextFieldValue("")))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(GENERATION_RESTART_DELAY_MILLIS))
                assertEquals(2, platform.sessionsCreated)
                dictation.send()
                platform.listener.onResult("next")
                awaitUntil("the second send waits behind the first") {
                    app.lockUsers("conversationTextSendOrderLocks") == 2
                }

                releaseFirst.countDown()
                awaitUntil("the first message fails") {
                    fixture.conversationController.timeline.any { it.status == MessageStatus.Failed }
                }
                assertEquals("Hello friend", app.draftFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                releaseFirst.countDown()
                releaseSecond.countDown()
            }
        }

    /** Silence must keep the original and new words together in the draft. */
    @Test
    fun silenceDoesNotSendRestoredDraftText() = checkSecondDictationAfterRestore(SecondSend.AfterSilence)

    /** A fresh Send can still send the restored draft and the new words. */
    @Test
    fun explicitSendCanSendRestoredDraftText() = checkSecondDictationAfterRestore(SecondSend.Confirmed)

    private enum class SecondSend { AlreadyChosen, AfterSilence, Confirmed }

    private fun checkSecondDictationAfterRestore(second: SecondSend) =
        runBlocking {
            val fixture = fixture(sendResult = { throw MarmotKitException.Publish("relay rejected event") })
            val app = fixture.appState
            val calling = CountDownLatch(1)
            val answer = CountDownLatch(1)
            fixture.calls.onTokenSendAttempt = {
                calling.countDown()
                assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val platform = DictationForegroundTestPlatform()
            try {
                val dictation = sendDictation(fixture, platform = platform, sendAfterSilence = true)
                awaitUntil("the first send reaches MDK") { calling.count == 0L }
                assertTrue(dictation.requestStart(ACCOUNT_REF, GROUP_ID, TextFieldValue("")))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(GENERATION_RESTART_DELAY_MILLIS))
                assertEquals("the second recording owns the listener", 2, platform.sessionsCreated)
                if (second == SecondSend.AlreadyChosen) {
                    dictation.send()
                    assertTrue(dictation.state is ConversationDictationState.Processing)
                }

                answer.countDown()
                awaitUntil("the first send restores its draft") {
                    app.draftFor(ACCOUNT_REF, GROUP_ID) == "Hello friend"
                }
                when (second) {
                    SecondSend.AlreadyChosen -> Unit
                    SecondSend.AfterSilence -> dictation.completeAfterSilence(requireNotNull(dictation.state.target))
                    SecondSend.Confirmed -> dictation.send()
                }
                platform.listener.onResult("next")
                if (second == SecondSend.Confirmed) {
                    // The slot can become idle before an admitted Send beside it reaches MDK.
                    awaitUntil("the confirmed Send reaches MDK") { fixture.calls.tokenSend.get() == 2 }
                    assertEquals(2, fixture.calls.tokenSend.get())
                } else {
                    awaitUntil("the next dictation settles") {
                        fixture.calls.tokenSend.get() > 1 || dictation.state is ConversationDictationState.Idle
                    }
                    assertEquals(1, fixture.calls.tokenSend.get())
                    assertEquals(ConversationDictationState.Idle, dictation.state)
                    assertEquals("Hello friend next", app.draftFor(ACCOUNT_REF, GROUP_ID))
                    val attempted = fixture.conversationController.timeline.single()
                    assertEquals("Hello dictated friend", attempted.record.plaintext)
                }
            } finally {
                answer.countDown()
            }
        }

    /**
     * An open chat sends a dictation as its own message, which is pending before MDK is asked. Without the chat it
     * is pending once MDK accepts it. Either way one MDK call runs inside the text-send timing.
     */
    @Test
    fun aDictatedSendIsOneTimedTextMessage() =
        runBlocking {
            ShadowTrace.setEnabled(true)
            val order =
                mapOf(
                    true to listOf("handover", "pending", MDK_CALL, "settled true"),
                    false to listOf("handover", MDK_CALL, "pending", "settled true"),
                )
            for ((mounted, expected) in order) {
                val fixture = fixture(attachConversationController = mounted)
                val events = CopyOnWriteArrayList<String>()
                fixture.calls.onTokenSendAttempt = {
                    val timing = ShadowTrace.getCurrentAsyncSections().map { it.sectionName }
                    events += if (MarmotTraceSection.TEXT_SEND in timing) MDK_CALL else "untimed MDK call"
                }
                val request =
                    dictationRequest(fixture.appState).copy(
                        beginDispatch = { events.add("handover") },
                        onPendingShown = { events += "pending" },
                        onTextSendSettled = { events += "settled $it" },
                    )

                assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))

                assertEquals("open chat: $mounted", expected, events)
                val shown = fixture.conversationController.timeline.map { it.record.plaintext }
                assertEquals(if (mounted) listOf("spoken") else emptyList(), shown)
            }
        }

    /** Editing another message while the send reads its recipient returns the text and changes no message. */
    @Test
    fun anEditOpenedDuringPreparationNeverTakesTheTranscript() =
        runBlocking {
            val fixture = fixture()
            val chat = fixture.conversationController
            addressPeer(fixture)
            chat.members = members()
            chat.membersLoaded = true
            chat.membersVerified = true
            val reading = CountDownLatch(1)
            val answer = CountDownLatch(1)
            fixture.calls.onParseMarkdown = {
                reading.countDown()
                assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val dictation = sendDictation(fixture, spoken = "salt & pepper")
            awaitUntil("the send reads its recipient") { reading.count == 0L }
            chat.beginMessageEdit(CONFIRMED_REPLY_MESSAGE_ID)
            answer.countDown()
            awaitUntil("the send is refused") { dictation.state is ConversationDictationState.Idle }

            assertEquals("the edit is still open", CONFIRMED_REPLY_MESSAGE_ID, chat.editingMessageId)
            assertTrue(chat.optimisticEdits.isEmpty())
            assertEquals(0, fixture.calls.tokenSend.get())
            assertEquals("Hello salt & pepper friend", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** Both text send paths keep the draft and timeline untouched while final admission waits. */
    @Test
    fun mountedAndDetachedTextWaitBeforeClaimingATranslatedSend() =
        runWithMainLoop {
            for (mounted in listOf(true, false)) {
                for (allowed in listOf(true, false)) {
                    val fixture = fixture(attachConversationController = mounted)
                    val app = fixture.appState
                    val chat = fixture.conversationController
                    app.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("original"))
                    val reached = CompletableDeferred<Unit>()
                    val admit = CompletableDeferred<Boolean>()
                    var handovers = 0
                    var pending = 0
                    val request =
                        dictationRequest(app, "original")
                            .translated("translated")
                            .copy(
                                awaitDispatchAdmission = {
                                    reached.complete(Unit)
                                    admit.await()
                                },
                                beginDispatch = {
                                    handovers++
                                    true
                                },
                                onPendingShown = { pending++ },
                            )
                    val send = async { app.sendDictationTranscriptIfOriginUnchanged(request) }
                    withTimeout(WAIT_MS) { reached.await() }
                    assertEquals(0, handovers)
                    assertEquals(0, pending)
                    assertEquals(0, fixture.calls.tokenSend.get())
                    assertTrue(chat.timeline.isEmpty())
                    assertEquals("original", app.draftFor(ACCOUNT_REF, GROUP_ID))

                    admit.complete(allowed)
                    assertEquals(allowed, withTimeout(WAIT_MS) { send.await() })
                    val count = if (allowed) 1 else 0
                    assertEquals(count, handovers)
                    assertEquals(count, pending)
                    assertEquals(count, fixture.calls.tokenSend.get())
                    if (!allowed) {
                        assertTrue(chat.timeline.isEmpty())
                        assertEquals("original", app.draftFor(ACCOUNT_REF, GROUP_ID))
                    }
                }
            }
        }

    /** A dictated message is never published as an edit, and an open edit refuses it before the handover. */
    @Test
    fun aDictatedMessageNeverBecomesAnEdit() =
        runBlocking {
            val fixture = fixture()
            val chat = fixture.conversationController
            chat.beginMessageEdit(CONFIRMED_REPLY_MESSAGE_ID)
            var handovers = 0
            val request =
                dictationRequest(fixture.appState, "").copy(
                    beginDispatch = {
                        handovers += 1
                        true
                    },
                )

            assertFalse(fixture.appState.sendMountedDictationText(chat, request))

            assertEquals(CONFIRMED_REPLY_MESSAGE_ID, chat.editingMessageId)
            assertTrue(chat.optimisticEdits.isEmpty())
            assertEquals(0, chat.timeline.size)
            assertEquals(0, handovers)
        }

    /** The composer's own send asks the draft's owner last, and a refusal leaves the chat untouched. */
    @Test
    fun aRefusedHandoverPublishesNoPendingMessage() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)

            assertFalse(
                fixture.appState.sendConversationText(
                    fixture.conversationController,
                    "typed spoken",
                    claimHandover = { false },
                ),
            )

            assertEquals(0, fixture.conversationController.timeline.size)
            assertEquals(0, fixture.calls.send.get())
            assertEquals(
                CONFIRMED_REPLY_MESSAGE_ID,
                fixture.conversationController.replyingTo?.messageIdHex,
            )
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    private enum class SendWait { RecipientLookup, EarlierMessage, GroupLock }

    /** Something the send waits for: whether the send is up to it, and how to let it through. */
    private class Held(
        val reached: () -> Boolean,
        val open: () -> Unit,
    )

    /** Makes the next send of this chat wait at [wait]. */
    private suspend fun CoroutineScope.hold(
        fixture: LifecycleFixture,
        wait: SendWait,
    ): Held {
        val app = fixture.appState
        return when (wait) {
            SendWait.RecipientLookup -> {
                val lookup = CountDownLatch(1)
                val open = CountDownLatch(1)
                addressPeer(fixture)
                fixture.calls.onChatListRow = {
                    lookup.countDown()
                    assertTrue(open.await(WAIT_MS, TimeUnit.MILLISECONDS))
                }
                Held({ lookup.count == 0L }, open::countDown)
            }
            SendWait.EarlierMessage ->
                holdLock({ app.lockUsers("conversationTextSendOrderLocks") }) { block ->
                    app.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) { block() }
                }
            SendWait.GroupLock ->
                holdLock({ app.lockUsers("groupCommitLocks") }) { block ->
                    app.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { block() }
                }
        }
    }

    /** Makes the peer the chat's saved recipient, so a send first checks who it is addressed to. */
    private fun addressPeer(fixture: LifecycleFixture) {
        val app = fixture.appState
        app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
        app.profiles.npubs.put(PEER_ID, "npub1peer")
        app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, PEER_ID)
    }

    /** Counts who holds or waits for this chat's lock in the app's private [pool]; nothing else reports a waiter. */
    private fun WhiteNoiseAppState.lockUsers(pool: String): Int {
        /** Reads one private field, failing the test when it was renamed. */
        fun Any.read(
            owner: Class<*>,
            field: String,
        ): Any? =
            owner
                .getDeclaredField(field)
                .apply { isAccessible = true }
                .get(this)
        val locks = checkNotNull(read(WhiteNoiseAppState::class.java, pool))
        val entry = (locks.read(KeyedMutexPool::class.java, "entries") as Map<*, *>)["$ACCOUNT_REF|$GROUP_ID"]
        return entry?.let { it.read(it.javaClass, "users") as Int } ?: 0
    }

    /** Occupies one of the send path's own locks until the test lets the send through; [users] counts its queue. */
    private suspend fun CoroutineScope.holdLock(
        users: () -> Int,
        locked: suspend (suspend () -> Unit) -> Unit,
    ): Held {
        val held = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        launch {
            locked {
                held.complete(Unit)
                open.await()
            }
        }
        held.await()
        assertEquals("only the test holds the lock", 1, users())
        return Held({ users() > 1 }) { open.complete(Unit) }
    }

    /** Dictates [spoken] into "Hello friend" through the production send path and taps Send. */
    private fun CoroutineScope.sendDictation(
        fixture: LifecycleFixture,
        spoken: String = "dictated",
        platform: DictationForegroundTestPlatform = DictationForegroundTestPlatform(),
        sendAfterSilence: Boolean = false,
    ): ConversationDictationController {
        val dictation = beginDictation(fixture, platform, sendAfterSilence)
        dictation.send()
        platform.listener.onResult(spoken)
        return dictation
    }

    /** Starts capture with the real app's draft and transport callbacks and a controlled recognizer. */
    private fun CoroutineScope.beginDictation(
        fixture: LifecycleFixture,
        platform: DictationForegroundTestPlatform,
        sendAfterSilence: Boolean = false,
    ): ConversationDictationController {
        val app = fixture.appState
        val draft = TextFieldValue("Hello friend", TextRange(5))
        app.setDraft(ACCOUNT_REF, GROUP_ID, draft)
        val dictation =
            ConversationDictationController(
                platform = platform,
                readDraft = { account, group ->
                    ConversationDictationDraftSnapshot(
                        app.draftStore.getDraft(account, group)?.textFieldValue ?: TextFieldValue(""),
                        app.composerDraftGeneration(account, group),
                    )
                },
                writeDraft = app.dictation::setConversationDictationDraftIfCurrent,
                completionWrite = app.dictation::writeCompletedDictationDraft,
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                silenceDeliveryMode = {
                    if (sendAfterSilence) {
                        ConversationDictationDeliveryMode.SendOnFinish
                    } else {
                        ConversationDictationDeliveryMode.PasteIntoDraft
                    }
                },
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = app::sendDictationTranscriptIfOriginUnchanged,
            )
        dictation.requestStart(ACCOUNT_REF, GROUP_ID, draft)
        return dictation
    }

    /** Lets everything the send can still do without outside help happen. */
    private suspend fun settle() {
        repeat(SETTLE_TURNS) {
            yield()
            delay(1L)
        }
    }

    /** Waits for work on other threads without a fixed sleep. */
    private suspend fun awaitUntil(
        what: String,
        condition: () -> Boolean,
    ) = withTimeout(WAIT_MS) {
        while (!condition()) delay(1L)
        assertTrue(what, condition())
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val MDK_CALL = "timed MDK call"
        const val SETTLE_TURNS = 25
    }
}
