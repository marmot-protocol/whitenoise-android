package dev.ipf.whitenoise.android.notifications

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.MicrophoneCaptureCoordinator
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteForegroundService
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.VoiceNoteSessionOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingResult
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Direct reply, quick reactions and Mark read never run from a locked device:
 * Reply and picture chips require authentication. The receiver
 * refuses all three actions while the device is locked without queueing work.
 * Once admitted while unlocked with App Lock off, background reply and reaction
 * workers still execute even if the device locks before delivery runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationActionLockCoverageTest {
    private lateinit var application: WhiteNoiseApplication

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
        seedNotificationReplyCipherForTests()
        // App lock stays released so only the device lock decides each outcome.
        application.appState.setAppLockScreenVisibleForTest(false)
        ShadowToast.reset()
    }

    @Test
    fun markReadUsesBackgroundBroadcastWithoutSystemUnlock() {
        val action = testNotificationAction(NotificationActionKind.MARK_READ)

        val built =
            NotificationInteractionFactory(application, NotificationTapTokens.create(application))
                .markReadNotificationAction(
                    NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
                )

        assertTrue(shadowOf(built.actionIntent).isBroadcast)
        assertFalse(built.showsUserInterface)
        assertFalse(built.isAuthenticationRequired)
    }

    /** Direct reply must ask Android to unlock a locked device before running. */
    @Test
    fun replyActionRequiresAuthenticationOnLockedDevices() {
        val action = testNotificationAction(NotificationActionKind.REPLY)

        val built =
            NotificationInteractionFactory(application, NotificationTapTokens.create(application))
                .replyNotificationAction(
                    NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
                    reactionChoices = listOf("👍"),
                )

        assertTrue(built.isAuthenticationRequired)
    }

    @Test
    fun deviceLockStateFollowsTheKeyguard() {
        val keyguard = shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)

        keyguard.setIsDeviceLocked(false)
        assertFalse(isNotificationDeviceLocked(application))
        keyguard.setIsDeviceLocked(true)
        assertTrue(isNotificationDeviceLocked(application))
    }

    /** A locked device refuses Mark read and identifies the device as the lock to clear. */
    @Test
    fun lockedDeviceRefusesMarkReadWithoutQueueingWork() {
        run(NotificationActionKind.MARK_READ, deviceLocked = true)

        assertEquals(0, receiverWorkCount())
        assertEquals(
            application.getString(R.string.notification_action_device_unlock_required),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    /** Either lock leaves its instruction on the live conversation card instead of a passing toast. */
    @Test
    fun blockedMarkReadPutsTheUnlockInstructionOnTheLiveCard() {
        val manager = application.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("reply-lock-test", "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        // Each lock gets its own chat, because the publisher remembers the payload it last wrote for one.
        val chats =
            mapOf(
                NotificationMarkReadNotice.DEVICE_LOCK to "a1".repeat(32),
                NotificationMarkReadNotice.APP_LOCK to "a2".repeat(32),
            )
        try {
            chats.forEach { (notice, group) ->
                val base = testNotificationAction(NotificationActionKind.MARK_READ, groupIdHex = group)
                val key = LocalNotificationFormatter.conversationDismissalKey(base.target.accountRef, group)
                val action = base.copy(notificationTag = key.tag, notificationId = key.id)
                application.appState.setAppLockScreenVisibleForTest(notice == NotificationMarkReadNotice.APP_LOCK)
                manager.notify(key.tag, key.id, repliableCard(action))

                run(action, deviceLocked = notice == NotificationMarkReadNotice.DEVICE_LOCK)

                val card = manager.activeNotifications.single { it.tag == key.tag && it.id == key.id }
                assertEquals(notice, NotificationMarkReadNotice.read(card.notification))
                assertNull(ShadowToast.getLatestToast())
                assertEquals(0, receiverWorkCount())
            }
        } finally {
            manager.cancelAll()
        }
    }

    /** A quick reaction on a locked device queues no work and shows the device lock message. */
    @Test
    fun lockedDeviceRefusesQuickReactionWithoutQueueingWork() {
        run(NotificationActionKind.REACT, deviceLocked = true, reaction = "👍")

        assertEquals(0, receiverWorkCount())
        assertEquals(
            application.getString(R.string.notification_action_device_unlock_required),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    /** Direct reply from a locked device enqueues nothing and clears the shade spinner with the unlock notice. */
    @Test
    fun lockedDeviceRefusesDirectReplyWithoutQueueingWorkAndClearsSpinner() {
        val action = testNotificationAction(NotificationActionKind.REPLY)
        val manager = application.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("reply-lock-test", "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.notify(action.notificationTag, action.notificationId, repliableCard(action))
        try {
            run(NotificationActionKind.REPLY, deviceLocked = true, replyText = "secret from lockscreen")

            assertEquals(0, receiverWorkCount())
            val notice = application.getString(R.string.notification_action_device_unlock_required)
            assertEquals(notice, ShadowToast.getTextOfLatestToast())
            val updated =
                manager.activeNotifications
                    .single { it.tag == action.notificationTag && it.id == action.notificationId }
                    .notification
            val history =
                updated.extras
                    .getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
                    ?.map(CharSequence::toString)
            assertEquals(listOf(notice), history)
        } finally {
            manager.cancelAll()
        }
    }

    @Test
    fun unlockedDeviceQueuesDirectReply() {
        run(NotificationActionKind.REPLY, deviceLocked = false, replyText = "hello unlocked")

        assertEquals(1, replyWorkCount())
    }

    @Test
    fun unlockedDeviceQueuesMarkRead() {
        val action = run(NotificationActionKind.MARK_READ, deviceLocked = false)

        assertEquals(1, unfinishedUniqueWork(NotificationMarkReadWorker.notificationMarkReadWorkName(action)))
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun unlockedDeviceQueuesQuickReaction() {
        val action = run(NotificationActionKind.REACT, deviceLocked = false, reaction = "👍")

        assertEquals(1, unfinishedUniqueWork(NotificationReactionWorker.notificationReactionWorkName(action)))
    }

    /** Already-admitted reply and reaction workers still deliver while the device is locked when App Lock is off. */
    @Test
    fun admittedReplyAndReactionWorkersStillDeliverWhileDeviceLockedWhenAppLockIsOff() =
        runTest {
            val cipher = seedNotificationReplyCipherForTests()
            val keyguard = shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
            NotificationReplyDismissTiming.retryDelayMillis = 1L
            NotificationReplyDismissTiming.settleMillis = 1L
            val fixture = workerDeliveryFixture()
            val workerContext = NotificationWorkerTestApplication(application, fixture.appState)
            try {
                fixture.bootstrap()
                assertFalse(fixture.appState.appLock.required)
                keyguard.setIsDeviceLocked(false)

                val replyAction = run(NotificationActionKind.REPLY, deviceLocked = false, replyText = "queued reply")
                val reactAction = run(NotificationActionKind.REACT, deviceLocked = false, reaction = "👍")
                assertEquals(1, replyWorkCount())
                val reactWorkName = NotificationReactionWorker.notificationReactionWorkName(reactAction)
                assertEquals(1, unfinishedUniqueWork(reactWorkName))

                keyguard.setIsDeviceLocked(true)
                assertTrue(isNotificationDeviceLocked(application))
                assertTrue(fixture.appState.appLock.notificationActionsAllowed)

                val replyWorker = buildReplyWorker(workerContext, cipher, replyAction, "queued reply")
                val reactWorker = buildReactionWorker(workerContext, cipher, reactAction, "👍")
                assertEquals(ListenableWorker.Result.success(), pumpingMainLooper { replyWorker.doWork() })
                assertEquals(ListenableWorker.Result.success(), pumpingMainLooper { reactWorker.doWork() })
                assertEquals(1, fixture.sendTextCalls.get())
                assertEquals(1, fixture.reactToMessageCalls.get())
            } finally {
                keyguard.setIsDeviceLocked(false)
                NotificationReplyDismissTiming.retryDelayMillis = REPLY_DISMISS_RETRY_DELAY_MS
                NotificationReplyDismissTiming.settleMillis = REPLY_DISMISS_SETTLE_MS
                fixture.close()
            }
        }

    /** Voice-note Discard requires unlock, rejects locked/App-Locked delivery, and task removal preserves drafts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun voiceNoteDiscardRequiresUnlockAndTaskRemovalInterruptsForegroundCapture() =
        runTest {
            val defaultOwner = VoiceNoteForegroundService.ownerResolver
            val defaultAppLock = VoiceNoteForegroundService.appLockAllowsActionsResolver
            val keyguard = shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
            val draftRoot = File(application.cacheDir, "voice-lock-test-${UUID.randomUUID()}").apply { mkdirs() }
            val tokens = mutableListOf<String>()
            val owner = createVoiceLockOwner(draftRoot, tokens)
            val chat = VoiceNoteKey("account-a", "ab".repeat(16))
            val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
            val service = lifecycle.get()
            try {
                VoiceNoteForegroundService.ownerResolver = { owner }
                var appLockAllows = true
                VoiceNoteForegroundService.appLockAllowsActionsResolver = { appLockAllows }
                val recorder = owner.bind(chat) { true }
                runCurrent()
                assertTrue(recorder.start())
                runCurrent()
                val token = tokens.single()
                val startIntent = voiceServiceIntent(service, VoiceNoteForegroundService.ACTION_START, token)
                service.onStartCommand(startIntent, 0, 1)

                val manager = application.getSystemService(NotificationManager::class.java)
                val voiceCard =
                    manager.activeNotifications
                        .single { it.id == NotificationStreamForegroundService.VOICE_NOTIFICATION_ID }
                        .notification
                val discardAction = voiceCard.actions.single { it.title == application.getString(R.string.discard) }
                val stopAction =
                    voiceCard.actions.single { it.title == application.getString(R.string.voice_recording_stop) }
                assertTrue("ACTION_DISCARD must require unlock on API 31+", discardAction.isAuthenticationRequired)
                assertFalse("ACTION_STOP remains available without unlock", stopAction.isAuthenticationRequired)

                val discardIntent = voiceServiceIntent(service, VoiceNoteForegroundService.ACTION_DISCARD, token)
                keyguard.setIsDeviceLocked(true)
                service.onStartCommand(discardIntent, 0, 2)
                runCurrent()
                assertTrue("device lock must reject ACTION_DISCARD", recorder.isRecording)

                keyguard.setIsDeviceLocked(false)
                appLockAllows = false
                service.onStartCommand(discardIntent, 0, 3)
                runCurrent()
                assertTrue("active App Lock must reject ACTION_DISCARD", recorder.isRecording)

                owner.onTaskRemoved()
                advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
                runCurrent()
                assertFalse("task removal must stop active foreground voice capture", recorder.isRecording)
                assertTrue("task removal must preserve the interrupted voice draft", owner.draft(chat) != null)
            } finally {
                keyguard.setIsDeviceLocked(false)
                VoiceNoteForegroundService.ownerResolver = defaultOwner
                VoiceNoteForegroundService.appLockAllowsActionsResolver = defaultAppLock
                lifecycle.destroy()
                draftRoot.deleteRecursively()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun kotlinx.coroutines.test.TestScope.createVoiceLockOwner(
        draftRoot: File,
        tokens: MutableList<String>,
    ): VoiceNoteSessionOwner {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = MicrophoneCaptureCoordinator()
        return VoiceNoteSessionOwner(
            store = VoiceDraftStore(draftRoot),
            newController = { _, hooks ->
                VoiceRecordingController(
                    context = application,
                    outputDirectory = hooks.outputDirectory,
                    scope = this,
                    onPermissionRequest = hooks.onPermissionRequest,
                    onRecordingComplete = hooks.onRecordingComplete,
                    onError = hooks.onError,
                    microphoneCaptures = coordinator,
                    recorderFactory = { _, file, _ -> FakeVoiceSession(file) },
                    mainDispatcher = dispatcher,
                    recorderDispatcher = StandardTestDispatcher(testScheduler, name = "voice-lock-io"),
                    elapsedRealtime = { testScheduler.currentTime },
                    onAutomaticStop = hooks.onAutomaticStop,
                    onRecordingStarted = hooks.onRecordingStarted,
                )
            },
            presentError = {},
            presentElsewhere = {},
            startForeground = { token ->
                tokens += token
                true
            },
            scope = this,
            io = dispatcher,
        )
    }

    private fun voiceServiceIntent(
        service: NotificationStreamForegroundService,
        action: String,
        token: String,
    ): Intent =
        Intent(service, NotificationStreamForegroundService::class.java)
            .setAction(action)
            .putExtra(VoiceNoteForegroundService.EXTRA_TOKEN, token)

    private class FakeVoiceSession(
        private val file: File,
    ) : VoiceRecordingSession {
        private var stopped = false

        override fun start() = file.writeBytes(minimalCleanM4aBytes())

        override fun stop(): VoiceRecordingResult {
            stopped = true
            return VoiceRecordingResult(file, 2_000L)
        }

        override fun cancel() {
            if (!stopped) file.delete()
        }
    }

    private fun workerDeliveryFixture(): NotificationBootstrapTestFixture {
        val sent =
            SendSummaryFfi(
                published = 1u,
                messageIds = listOf("ab".repeat(32)),
                acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
            )
        return NotificationBootstrapTestFixture(
            context = application,
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = "account-a",
                        accountIdHex = "aa".repeat(32),
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            onSendText = { _, _, _ -> sent },
            onReactToMessage = { sent },
        )
    }

    private fun buildReplyWorker(
        workerContext: NotificationWorkerTestApplication,
        cipher: NotificationReplyCipher,
        action: NotificationAction,
        text: String,
    ): NotificationReplyWorker {
        val workId = UUID.randomUUID()
        return TestListenableWorkerBuilder
            .from<NotificationReplyWorker>(workerContext, NotificationReplyWorker::class.java)
            .setId(workId)
            .setInputData(
                NotificationReplyWorker.notificationReplyInputData(
                    action = action,
                    encryptedReply = cipher.encrypt(text, workId, action),
                ),
            ).build()
    }

    private fun buildReactionWorker(
        workerContext: NotificationWorkerTestApplication,
        cipher: NotificationReplyCipher,
        action: NotificationAction,
        reaction: String,
    ): NotificationReactionWorker {
        val workId = UUID.randomUUID()
        return TestListenableWorkerBuilder
            .from<NotificationReactionWorker>(workerContext, NotificationReactionWorker::class.java)
            .setId(workId)
            .setInputData(
                NotificationReactionWorker.reactionInputData(
                    action = action,
                    encryptedReaction = cipher.encrypt(reaction, workId, action),
                    actionStartedAtMs = System.currentTimeMillis(),
                ),
            ).build()
    }

    /** Dispatches the default fixture action of [kind] through the receiver. */
    private fun run(
        kind: NotificationActionKind,
        deviceLocked: Boolean,
        reaction: String? = null,
        replyText: String? = null,
    ): NotificationAction = run(testNotificationAction(kind), deviceLocked, reaction, replyText)

    /** Dispatches [action] through the receiver and waits until its broadcast finishes. */
    private fun run(
        action: NotificationAction,
        deviceLocked: Boolean,
        reaction: String? = null,
        replyText: String? = null,
    ): NotificationAction {
        val intent = Intent()
        NotificationActions.applyToIntent(
            intent,
            action.kind,
            NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
        )
        intent.setClass(application, NotificationActionReceiver::class.java)
        if (reaction != null) {
            val key = NotificationActions.KEY_REACTION_CHOICE
            RemoteInput.addResultsToIntent(
                arrayOf(RemoteInput.Builder(key).build()),
                intent,
                Bundle().apply { putCharSequence(key, reaction) },
            )
        }
        if (replyText != null) {
            val key = NotificationActions.KEY_TEXT_REPLY
            RemoteInput.addResultsToIntent(
                arrayOf(RemoteInput.Builder(key).build()),
                intent,
                Bundle().apply { putCharSequence(key, replyText) },
            )
        }
        val finishes = AtomicInteger(0)
        NotificationActionReceiver().launchActionOrchestration(
            appContext = application,
            action = action,
            intent = intent,
            finish = { finishes.incrementAndGet() },
            deviceLocked = { deviceLocked },
        )
        awaitCondition {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            finishes.get() != 0
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        check(finishes.get() == 1) { "action orchestration must finish" }
        return action
    }

    private fun repliableCard(action: NotificationAction): Notification {
        val style =
            NotificationCompat
                .MessagingStyle(Person.Builder().setName("Me").build())
                .addMessage("hello", 1_000L, Person.Builder().setName("Alice").build())
        val replyAction =
            NotificationCompat.Action
                .Builder(
                    android.R.drawable.ic_menu_send,
                    "Reply",
                    PendingIntent.getBroadcast(
                        application,
                        0,
                        Intent("test.reply"),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).addRemoteInput(RemoteInput.Builder(NotificationActions.KEY_TEXT_REPLY).build())
                .build()
        return NotificationCompat
            .Builder(application, "reply-lock-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(style)
            .addAction(replyAction)
            .addExtras(
                Bundle().apply {
                    putString(
                        LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX,
                        action.target.messageIdHex,
                    )
                },
            ).build()
    }

    private fun replyWorkCount(): Int =
        WorkManager
            .getInstance(application)
            .getWorkInfosByTag(NotificationReplyWorker::class.java.name)
            .get()
            .size

    private fun unfinishedUniqueWork(name: String): Int =
        WorkManager
            .getInstance(application)
            .getWorkInfosForUniqueWork(name)
            .get()
            .count { !it.state.isFinished }

    private fun receiverWorkCount(): Int =
        listOf(
            NotificationMarkReadWorker::class.java.name,
            NotificationReactionWorker::class.java.name,
            NotificationReplyWorker::class.java.name,
        ).sumOf { tag ->
            WorkManager
                .getInstance(application)
                .getWorkInfosByTag(tag)
                .get()
                .size
        }
}
