package dev.ipf.whitenoise.android.notifications

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.atomic.AtomicInteger

/**
 * Quick reactions and Mark read never run from a locked device: the Mark read
 * action asks Android to unlock first, and the receiver refuses both actions
 * while the device is locked without queueing any work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication::class)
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
    fun markReadActionRequiresAuthenticationOnLockedDevices() {
        val action = testNotificationAction(NotificationActionKind.MARK_READ)

        val built =
            NotificationInteractionFactory(application, NotificationTapTokens.create(application))
                .markReadNotificationAction(
                    NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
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

    @Test
    fun lockedDeviceRefusesMarkReadWithoutQueueingWork() {
        run(NotificationActionKind.MARK_READ, deviceLocked = true)

        assertEquals(0, receiverWorkCount())
        assertEquals(
            application.getString(R.string.notification_action_unlock_required),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun lockedDeviceRefusesQuickReactionWithoutQueueingWork() {
        run(NotificationActionKind.REACT, deviceLocked = true, reaction = "👍")

        assertEquals(0, receiverWorkCount())
        assertEquals(
            application.getString(R.string.notification_action_unlock_required),
            ShadowToast.getTextOfLatestToast(),
        )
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

    private fun run(
        kind: NotificationActionKind,
        deviceLocked: Boolean,
        reaction: String? = null,
    ): NotificationAction {
        val action = testNotificationAction(kind)
        val intent = Intent()
        NotificationActions.applyToIntent(
            intent,
            kind,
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
        val finishes = AtomicInteger(0)
        NotificationActionReceiver().launchActionOrchestration(
            appContext = application,
            action = action,
            intent = intent,
            finish = { finishes.incrementAndGet() },
            deviceLocked = { deviceLocked },
        )
        val deadline = System.currentTimeMillis() + 10_000L
        while (finishes.get() == 0 && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        check(finishes.get() == 1) { "action orchestration must finish" }
        return action
    }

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
        ).sumOf { tag ->
            WorkManager
                .getInstance(application)
                .getWorkInfosByTag(tag)
                .get()
                .size
        }
}
