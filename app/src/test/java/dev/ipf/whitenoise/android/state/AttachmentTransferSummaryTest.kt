package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Several live transfer cards collapse under one quiet count, which never outlives them or fails a transfer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentTransferSummaryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifier = AttachmentTransferSummaryNotifier(context)
    private val failing =
        AttachmentTransferSummaryNotifier(
            post = { throw SecurityException("fixture://private-notification-context") },
            cancel = { throw IllegalStateException("fixture://private-cancel-context") },
        )

    @Test
    fun twoLiveTransfersPostAQuietCountSummary() {
        notifier(2)
        val posted = summary()!!.notification
        assertEquals(ATTACHMENT_TRANSFER_GROUP, posted.group)
        assertEquals("2 attachments downloading", summaryText())
        assertTrue(posted.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(posted.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(posted.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, posted.groupAlertBehavior)
        assertEquals(Notification.CATEGORY_PROGRESS, posted.category)
    }

    @Test
    fun theCountFollowsTheLiveTransfers() {
        notifier(2)
        notifier(3)
        assertEquals("3 attachments downloading", summaryText())
        notifier(2)
        assertEquals("2 attachments downloading", summaryText())
    }

    @Test
    fun theSummaryGoesWhenFewerThanTwoRemain() {
        notifier(2)
        notifier(1)
        assertNull(summary())
        notifier(2)
        notifier(0)
        assertNull(summary())
    }

    @Test
    fun theSummaryCarriesNoIdentity() {
        notifier(2)
        val extras = summary()!!.notification.extras
        val visible =
            listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)
                .mapNotNull { extras.getCharSequence(it)?.toString() }
        assertEquals(listOf("Downloading", "2 attachments downloading"), visible)
    }

    @Test
    fun theSummaryExpiresOnItsOwn() {
        notifier(2)
        assertTrue(summary()!!.notification.timeoutAfter > 0L)
    }

    @Test
    fun startupClearsAStaleSummary() {
        notifier(5)
        assertNotNull(summary())
        notifier.clearStale()
        assertNull(summary())
    }

    @Test
    fun transferCardsJoinTheGroupWithoutAlerting() {
        val card = attachmentDownloadNotification(context)
        assertEquals(ATTACHMENT_TRANSFER_GROUP, card.group)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
        assertFalse(card.flags and Notification.FLAG_GROUP_SUMMARY != 0)
    }

    @Test
    fun theLedgerDrivesTheSummary() {
        val ledger = AttachmentTransferLedger(onLiveCountChanged = notifier)
        val first = ledger.begin(1, AttachmentTransferOwner.UserInitiatedJob)
        assertNull(summary())
        val second = ledger.begin(2, AttachmentTransferOwner.WorkManager, attempt = 0)
        assertEquals("2 attachments downloading", summaryText())
        ledger.end(first, AttachmentTransferOutcome.Completed)
        assertNull(summary())
        ledger.end(second, AttachmentTransferOutcome.Completed)
        assertNull(summary())
    }

    @Test
    fun aFailingNotificationServiceNeverEscapesTheNotifier() {
        failing(2)
        failing(0)
        failing.clearStale()
        assertEquals(3, failures().size)
    }

    @Test
    fun theFailureLogCarriesOnlyTheExceptionType() {
        failing(2)
        failing.clearStale()
        assertEquals(
            listOf(
                "attachment_transfer_summary_failed type=SecurityException",
                "attachment_transfer_summary_failed type=IllegalStateException",
            ),
            failures(),
        )
        failures().forEach { assertFalse(it.contains("fixture://")) }
    }

    @Test
    fun aFailingSummaryNeverBreaksTheLedger() {
        val ledger = AttachmentTransferLedger(onLiveCountChanged = failing)
        val first = ledger.begin(1, AttachmentTransferOwner.UserInitiatedJob)
        val second = ledger.begin(2, AttachmentTransferOwner.WorkManager, attempt = 0)
        assertEquals(2, ledger.liveCount())
        assertTrue(ledger.end(first, AttachmentTransferOutcome.Completed))
        assertTrue(ledger.end(second, AttachmentTransferOutcome.Failed))
        assertEquals(0, ledger.liveCount())
    }

    private fun StatusBarNotification.isSummary() = notification.flags and Notification.FLAG_GROUP_SUMMARY != 0

    private fun summary() = manager.activeNotifications.singleOrNull { it.isSummary() }

    private fun summaryText(): String =
        summary()!!
            .notification.extras
            .getCharSequence(Notification.EXTRA_TEXT)
            .toString()

    private fun failures(): List<String> {
        val logs = ShadowLog.getLogsForTag("DMAttachmentTransfers")
        return logs.map { it.msg }.filter { "summary_failed" in it }
    }
}
