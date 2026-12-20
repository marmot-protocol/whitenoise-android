package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.copySensitiveToClipboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies Android-owned cleanup with a recording storage-clear request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAppDataEraseTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Focus-independent surfaces are cleared immediately. Clipboard cleanup and storage wait for focus. */
    @Test
    fun platformSurfacesAreRedactedBeforeADeferredStorageClear() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        copySensitiveToClipboard(context, "Clipboard fixture", "Synthetic clipboard text")
        assertTrue(clipboard.hasPrimaryClip())
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_DEFAULT),
        )
        notifications.notify(
            1,
            NotificationCompat
                .Builder(context, "messages")
                .setSmallIcon(R.drawable.ic_delete)
                .build(),
        )
        ShortcutManagerCompat.pushDynamicShortcut(
            context,
            ShortcutInfoCompat
                .Builder(context, "chat")
                .setShortLabel("Chat")
                .setIntent(Intent(Intent.ACTION_VIEW).setPackage(context.packageName))
                .build(),
        )
        val deferred = clearAndroidAppData(context, hasWindowFocus = { false }) { error("storage clear must wait") }
        assertEquals(DeviceEraseResult.AwaitingWindow, deferred)
        assertTrue(clipboard.hasPrimaryClip())
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
        assertTrue(notifications.notificationChannels.isEmpty())
        assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())

        var storageCleared = false
        val accepted =
            clearAndroidAppData(context, hasWindowFocus = { true }) {
                assertFalse(clipboard.hasPrimaryClip())
                storageCleared = true
                true
            }
        assertEquals(DeviceEraseResult.Requested, accepted)
        assertTrue(storageCleared)
    }

    /** Erase all app data clears owned sensitive copies and leaves an unmarked public or third-party clip alone. */
    @Test
    fun theAndroidClearLeavesUnmarkedClipboardUntouched() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Public key", "npub1publickeyexample"))
        var storageCleared = false
        val accepted =
            clearAndroidAppData(context, hasWindowFocus = { true }) {
                assertEquals(
                    "npub1publickeyexample",
                    clipboard.primaryClip
                        ?.getItemAt(0)
                        ?.text
                        ?.toString(),
                )
                storageCleared = true
                true
            }
        assertEquals(DeviceEraseResult.Requested, accepted)
        assertTrue(storageCleared)
    }
}
