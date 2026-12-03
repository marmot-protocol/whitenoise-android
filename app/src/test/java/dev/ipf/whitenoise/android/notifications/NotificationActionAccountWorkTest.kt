package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Sign-out stops only the departing account's queued notification actions and forgets their bookkeeping. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationActionAccountWorkTest {
    private lateinit var context: Context
    private lateinit var manager: WorkManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        manager = WorkManager.getInstance(context)
    }

    @Test
    fun everyNotificationActionRequestCarriesItsHashedAccountTag() {
        val tag = notificationActionAccountTag(LEAVING)
        val requests =
            listOf(
                NotificationReplyWorker.notificationReplyRequest(
                    action(NotificationActionKind.REPLY),
                    UUID.randomUUID(),
                    sealed(),
                ),
                NotificationReactionWorker.notificationReactionRequest(
                    action(NotificationActionKind.REACT),
                    UUID.randomUUID(),
                    sealed(),
                    actionStartedAtMs = 1L,
                ),
                NotificationMarkReadWorker.notificationMarkReadRequest(action(NotificationActionKind.MARK_READ)),
            )

        requests.forEach { request ->
            assertTrue(tag in request.tags)
            assertFalse(request.tags.any { LEAVING in it })
        }
        assertFalse(tag == notificationActionAccountTag(STAYING))
    }

    @Test
    fun cancellingOneAccountKeepsAnotherAccountsActionsAndRecords() {
        val leaving =
            NotificationReplyWorker.notificationReplyRequest(
                action(NotificationActionKind.REPLY),
                UUID.randomUUID(),
                sealed(),
            )
        val staying =
            NotificationReplyWorker.notificationReplyRequest(
                action(NotificationActionKind.REPLY, STAYING),
                UUID.randomUUID(),
                sealed(),
            )
        manager.enqueue(listOf(leaving, staying)).result.get()
        val retries = NotificationActionRetryStore.create(context)
        val replies = NotificationReplyCompletionStore.create(context)
        listOf(leaving, staying).forEach { request ->
            retries.recordOperationFailureAttempt(request.id.toString())
            replies.markCompleted(NotificationReplyWorker.notificationReplyCompletionKey(request.id))
        }

        cancelAccountNotificationActions(context, LEAVING)

        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(leaving.id).get()?.state)
        assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(staying.id).get()?.state)
        assertEquals(0, retries.operationFailureCount(leaving.id.toString()))
        assertEquals(1, retries.operationFailureCount(staying.id.toString()))
        assertFalse(replies.isCompleted(NotificationReplyWorker.notificationReplyCompletionKey(leaving.id)))
        assertTrue(replies.isCompleted(NotificationReplyWorker.notificationReplyCompletionKey(staying.id)))
    }

    private fun action(
        kind: NotificationActionKind,
        accountRef: String = LEAVING,
    ) = testNotificationAction(kind, accountRef = accountRef)

    private fun sealed() = EncryptedNotificationReply(ByteArray(12), ByteArray(32))

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
    }
}
