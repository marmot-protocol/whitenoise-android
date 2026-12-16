package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** JobScheduler retains only the same validated native lookup identity as WorkManager. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentUserInitiatedDownloadServiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val request =
        AttachmentTransferRequest(
            accountRef = "private-account",
            groupIdHex = "ab".repeat(16),
            messageIdHex = "cd".repeat(32),
            attachmentIndex = 2,
            sourceMessageIdHex = "ef".repeat(32),
        )

    @Test
    fun jobExtrasRoundTripOnlyTheMinimalNativeIdentity() {
        val extras = attachmentJobExtras(request)
        assertEquals(request, decodeAttachmentJobExtras(extras))
        assertEquals(attachmentDownloadWorkName(request), extras.getString("identity"))
        assertFalse(extras.keySet().contains("url"))
        assertFalse(extras.keySet().contains("filename"))
        assertFalse(extras.keySet().contains("nonce"))
        assertFalse(extras.keySet().contains("media_reference"))
    }

    @Test
    fun malformedOrMismatchedJobIdentityCannotReachMdk() {
        val missingIdentity = PersistableBundle(attachmentJobExtras(request))
        missingIdentity.remove("identity")
        assertNull(decodeAttachmentJobExtras(missingIdentity))
        val invalidGroup = PersistableBundle(attachmentJobExtras(request))
        invalidGroup.putString("group_id_hex", "not-a-group")
        assertNull(decodeAttachmentJobExtras(invalidGroup))
    }

    @Test
    fun schedulerIdAndDedupIdentityStayStableAcrossSourceProjection() {
        val sourceLess = request.copy(sourceMessageIdHex = null)
        assertEquals(attachmentJobId(sourceLess), attachmentJobId(request))
        assertEquals(attachmentDownloadWorkName(sourceLess), attachmentDownloadWorkName(request))
        assertTrue(attachmentJobId(request) >= 0)
    }

    /** Builds the per-transfer notification the way both schedulers do. */
    private fun transferNotification(): Notification = attachmentDownloadNotification(context)

    /** A transfer card is an ongoing, locally shown progress item that never alerts a second time. */
    @Test
    fun transferNotificationIsOngoingProgressThatNeverRealerts() {
        val notification = transferNotification()
        assertEquals(Notification.CATEGORY_PROGRESS, notification.category)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    /** Known native byte progress renders a determinate 0..100 bar while keeping zero identity metadata. */
    @Test
    fun transferNotificationSupportsDeterminateProgressWithoutLeakingIdentity() {
        val notification = attachmentDownloadNotification(context, progressPercent = 42)
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(42, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals("Downloading", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("Media attachment", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        val clamped = attachmentDownloadNotification(context, progressPercent = 150)
        assertEquals(100, clamped.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    /** The transfer channel stays low importance, silent, vibration-free and badge-free. */
    @Test
    fun transferChannelIsSilentAndLowImportance() {
        transferNotification()
        val channel =
            context.getSystemService(NotificationManager::class.java).getNotificationChannel("attachment_download_v2")
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel!!.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.shouldShowLights())
        assertFalse(channel.canShowBadge())
    }

    /** The card names no account, conversation, message or file, only the generic title and text. */
    @Test
    fun transferNotificationCarriesNoIdentity() {
        val extras = transferNotification().extras
        val visibleText =
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_BIG_TEXT,
            ).mapNotNull { extras.getCharSequence(it)?.toString() }
        assertEquals(listOf("Downloading", "Media attachment"), visibleText)
        visibleText.forEach { text ->
            assertFalse(text.contains(request.accountRef))
            assertFalse(text.contains(request.groupIdHex))
            assertFalse(text.contains(request.messageIdHex))
        }
    }

    /** WorkManager's fallback posts the same quiet card, under the same id as the user-initiated job. */
    @Test
    fun workManagerFallbackSharesTheQuietCardAndTheJobId() {
        val info = attachmentWorkForegroundInfo(context, request)
        assertEquals(attachmentJobId(request), info.notificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, info.foregroundServiceType)
        assertTrue(info.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.CATEGORY_PROGRESS, info.notification.category)
    }

    /** One attachment keeps one card id however it is retried, while distinct attachments stay separate cards. */
    @Test
    fun oneAttachmentHasOneCardIdAndDistinctAttachmentsDoNot() {
        val sameAttachmentAgain = request.copy()
        val anotherAttachment = request.copy(attachmentIndex = request.attachmentIndex + 1)
        assertEquals(attachmentJobId(request), attachmentJobId(sameAttachmentAgain))
        assertNotEquals(attachmentJobId(request), attachmentJobId(anotherAttachment))
    }

    /** Creates the channel an earlier build left behind, with its badge on, as an upgraded install has it. */
    private fun installLegacyChannel(importance: Int) {
        context
            .getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("attachment_download_v1", "Downloading", importance))
    }

    /** An upgraded install moves to the badge-free channel and the earlier one is removed, not left in settings. */
    @Test
    fun upgradeReplacesTheEarlierChannelWithTheBadgeFreeOne() {
        installLegacyChannel(NotificationManager.IMPORTANCE_LOW)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = transferNotification()
        assertEquals("attachment_download_v2", notification.channelId)
        assertNull(manager.getNotificationChannel("attachment_download_v1"))
        assertFalse(manager.getNotificationChannel("attachment_download_v2")!!.canShowBadge())
    }

    /** A user who blocked the earlier channel keeps it blocked: the transfer card stays on that channel. */
    @Test
    fun aBlockedEarlierChannelStaysTheOneInUse() {
        installLegacyChannel(NotificationManager.IMPORTANCE_NONE)
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = transferNotification()
        assertEquals("attachment_download_v1", notification.channelId)
        assertNull(manager.getNotificationChannel("attachment_download_v2"))
    }

    /** A fresh install creates only the new channel. */
    @Test
    fun freshInstallCreatesOnlyTheNewChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = transferNotification()
        assertEquals("attachment_download_v2", notification.channelId)
        assertNull(manager.getNotificationChannel("attachment_download_v1"))
    }

    /** A failed user job logs MDK's terminal transfer state, even when wrapped, and no text from the failure. */
    @Test
    fun failedUserJobLogsTheNativeTerminalState() =
        runTest {
            val cases =
                listOf(
                    NativeAttachmentTerminalException(AttachmentTransferStateFfi.UNAVAILABLE) to
                        "type=NativeAttachmentTerminalException state=UNAVAILABLE",
                    IllegalStateException(
                        "fixture://private-wrap",
                        NativeAttachmentTerminalException(AttachmentTransferStateFfi.STORAGE_BLOCKED),
                    ) to "type=IllegalStateException state=STORAGE_BLOCKED",
                    IllegalStateException("fixture://private-plain") to "type=IllegalStateException",
                )
            for ((failure, expected) in cases) {
                ShadowLog.clear()
                runUserInitiatedAttachmentDownload { throw failure }
                val failed =
                    ShadowLog
                        .getLogsForTag("DMAttachmentJob")
                        .filter { it.msg.startsWith("attachment_user_job_failed") }
                assertEquals("attachment_user_job_failed $expected", failed.single().msg)
                assertFalse("failure diagnostics exposed private text", failed.single().msg.contains("fixture://"))
            }
        }

    /** A cancelled user-initiated job still rethrows its cancellation and logs no failure line. */
    @Test
    fun cancelledUserJobRethrowsWithoutAFailureLine() =
        runTest {
            ShadowLog.clear()
            val thrown =
                runCatching {
                    runUserInitiatedAttachmentDownload { throw CancellationException("fixture://private-cancel") }
                }.exceptionOrNull()
            assertTrue("$thrown", thrown is CancellationException)
            assertTrue(
                ShadowLog.getLogsForTag("DMAttachmentJob").none { it.msg.startsWith("attachment_user_job_failed") },
            )
        }
}
