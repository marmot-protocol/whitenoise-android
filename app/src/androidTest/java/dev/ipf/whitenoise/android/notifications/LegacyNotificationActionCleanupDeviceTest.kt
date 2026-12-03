package dev.ipf.whitenoise.android.notifications

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Exercises the platform WorkManager database with synthetic requests that stay queued during the test. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class LegacyNotificationActionCleanupDeviceTest {
    /** A departing account's untagged actions are cancelled even when a similarly named account also has work. */
    @Test
    fun cancelsOnlyTheDepartingAccountsLegacyActions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = WorkManager.getInstance(context)
        val account = "test-${UUID.randomUUID()}"
        val departing = legacyActions(account)
        val staying = legacyActions("$account-other")
        val requests = departing + staying

        try {
            manager.enqueue(requests).result.get(10, TimeUnit.SECONDS)
            // Before the compatibility lookup, the wipe only cancelled work by the new account tag.
            manager.cancelAllWorkByTag(notificationActionAccountTag(account)).result.get(10, TimeUnit.SECONDS)
            requests.forEach { assertEquals(WorkInfo.State.ENQUEUED, manager.state(it)) }

            cancelAccountNotificationActions(context, account)

            departing.forEach { assertEquals(WorkInfo.State.CANCELLED, manager.state(it)) }
            staying.forEach { assertEquals(WorkInfo.State.ENQUEUED, manager.state(it)) }
        } finally {
            requests.forEach { manager.cancelWorkById(it.id).result.get(10, TimeUnit.SECONDS) }
        }
    }

    private fun legacyActions(account: String): List<OneTimeWorkRequest> =
        listOf(
            NotificationActionKind.REPLY to NotificationReplyWorker::class.java,
            NotificationActionKind.REACT to NotificationReactionWorker::class.java,
            NotificationActionKind.MARK_READ to NotificationMarkReadWorker::class.java,
        ).map { (kind, workerClass) ->
            val target = NotificationTarget(account, "a".repeat(64), "b".repeat(64), NotificationTargetKind.MESSAGE)
            val action = NotificationAction(kind, target, "test-notification", 1)
            OneTimeWorkRequest
                .Builder(workerClass)
                .setInputData(NotificationActionWorkData.encode(action))
                .setInitialDelay(1, TimeUnit.HOURS)
                .build()
        }

    private fun WorkManager.state(request: OneTimeWorkRequest): WorkInfo.State? =
        getWorkInfoById(request.id)
            .get(10, TimeUnit.SECONDS)
            ?.state
}
