package dev.ipf.whitenoise.android.notifications

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The receiver refuses Mark read while the device is locked. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class NotificationActionDeviceLockDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    /** Mark read stays in the shade without asking SystemUI to unlock the phone. */
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun markReadActionOnThePlatformNotificationUsesBackgroundBroadcast() {
        val action = markReadAction()
        val compatAction =
            NotificationInteractionFactory(context, NotificationTapTokens.create(context))
                .markReadNotificationAction(
                    NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
                )
        val notification =
            NotificationCompat
                .Builder(context, "device-lock-test")
                .setSmallIcon(R.drawable.ic_stat_whitenoise)
                .addAction(compatAction)
                .build()

        val posted = notification.actions.single()
        assertTrue(posted.actionIntent.isBroadcast)
        assertFalse(posted.isAuthenticationRequired)
        assertFalse(compatAction.showsUserInterface)
    }

    /** A real broadcast intent delivered while the device is locked queues no Mark read work. */
    @Test
    fun lockedDeviceRefusesMarkReadBroadcast() {
        val action = markReadAction()
        val workName = NotificationMarkReadWorker.notificationMarkReadWorkName(action)
        try {
            deliver(action, deviceLocked = true)

            assertEquals(0, queuedWorkCount(workName))
        } finally {
            cancelWork(workName)
        }
    }

    /** Control: the same broadcast on an unlocked device queues the work, so the locked case proves the gate. */
    @Test
    fun unlockedDeviceQueuesMarkReadBroadcast() {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        assertEquals(keyguard.isDeviceLocked, isNotificationDeviceLocked(context))
        val action = markReadAction()
        val workName = NotificationMarkReadWorker.notificationMarkReadWorkName(action)
        try {
            deliver(action, deviceLocked = false)

            assertEquals(1, queuedWorkCount(workName))
        } finally {
            cancelWork(workName)
        }
    }

    private fun markReadAction(): NotificationAction {
        val account = "test-${UUID.randomUUID()}"
        val group = "a".repeat(HEX_ID_LENGTH)
        val target =
            NotificationTarget(account, group, "b".repeat(HEX_ID_LENGTH), NotificationTargetKind.MESSAGE)
        return NotificationAction(NotificationActionKind.MARK_READ, target, "$account|$group", 1)
    }

    private fun deliver(
        action: NotificationAction,
        deviceLocked: Boolean,
    ) {
        val tokens = NotificationTapTokens.create(context)
        val target = NotificationActionTarget(action.target, action.notificationTag, action.notificationId)
        val signature = tokens.actionSignatureFor(action.kind, target)
        val intent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                NotificationActions.applyToIntent(
                    this,
                    action.kind,
                    target,
                    signature = signature,
                )
            }
        try {
            val finished = CountDownLatch(1)
            NotificationActionReceiver().launchActionOrchestration(
                appContext = context,
                action = NotificationActions.parse(intent, tokens::isValidAction) ?: error("action intent must parse"),
                intent = intent,
                finish = finished::countDown,
                deviceLocked = { deviceLocked },
            )
            assertTrue(finished.await(10, TimeUnit.SECONDS))
        } finally {
            tokens.removeAction(action.notificationTag)
        }
    }

    private fun queuedWorkCount(workName: String): Int =
        WorkManager
            .getInstance(context)
            .getWorkInfosForUniqueWork(workName)
            .get()
            .size

    private fun cancelWork(workName: String) {
        WorkManager
            .getInstance(context)
            .cancelUniqueWork(workName)
            .result
            .get(CANCEL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private companion object {
        const val HEX_ID_LENGTH = 64
        const val CANCEL_TIMEOUT_SECONDS = 10L
    }
}
