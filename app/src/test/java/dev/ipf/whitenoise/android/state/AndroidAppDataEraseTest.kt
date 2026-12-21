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
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.SensitiveClipboardTest.HidingClipboardShadow
import dev.ipf.whitenoise.android.ui.common.copySensitiveToClipboard
import dev.ipf.whitenoise.android.ui.common.pendingSensitiveClear
import dev.ipf.whitenoise.android.ui.common.useTestWorkManager
import kotlinx.coroutines.runBlocking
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
    fun platformSurfacesAreRedactedBeforeADeferredStorageClear() =
        runBlocking {
            useTestWorkManager(context)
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
    fun theAndroidClearLeavesUnmarkedClipboardUntouched() =
        runBlocking {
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

    /** A missing description cannot cancel an outstanding app-owned clipboard clear. */
    @Test
    @Config(shadows = [HidingClipboardShadow::class])
    fun unavailableClipboardDescriptionKeepsPendingCleanup() =
        runBlocking {
            useTestWorkManager(context)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            copySensitiveToClipboard(context, "Clipboard fixture", "Synthetic clipboard text")
            val pending = pendingSensitiveClear(context).id

            HidingClipboardShadow.hidden = true
            try {
                val deferred =
                    clearAndroidAppData(context, hasWindowFocus = { true }) {
                        error("storage clear must wait")
                    }
                assertEquals(DeviceEraseResult.AwaitingWindow, deferred)
                assertEquals(pending, pendingSensitiveClear(context).id)
            } finally {
                HidingClipboardShadow.hidden = false
            }

            val replacement = ClipData.newPlainText("Replacement fixture", "Replacement text")
            clipboard.setPrimaryClip(replacement)
            val accepted =
                clearAndroidAppData(context, hasWindowFocus = { true }) {
                    assertEquals("Replacement text", clipboard.primaryClip?.getItemAt(0)?.text)
                    true
                }
            assertEquals(DeviceEraseResult.Requested, accepted)
        }

    /** Cursor files are removed before platform admission; a refusal never claims the OS erased other data. */
    @Test
    fun cursorCleanupPrecedesRefusedPlatformClear() =
        runBlocking {
            useTestWorkManager(context)
            val owner = AttachmentRemovalOwner("account", "aabb")
            val cursors = AttachmentRemovalCursorStore(context.noBackupFilesDir)
            cursors.commit(owner, "checkpoint")
            var invoked = false
            val result =
                clearAndroidAppData(context, hasWindowFocus = { true }) {
                    invoked = true
                    assertEquals(null, cursors.read(owner))
                    false
                }
            assertTrue(invoked)
            assertEquals(DeviceEraseResult.Refused, result)
        }

    /** An undeletable cursor entry never turns a user-requested platform erase into Refused. */
    @Test
    fun undeletableCursorDoesNotAbortPlatformStorageClear() =
        runBlocking {
            useTestWorkManager(context)
            val cursorDir = java.io.File(context.noBackupFilesDir, "attachment-removal-cursors-v1").apply { mkdirs() }
            val obstructed = java.io.File(cursorDir, "stuck.cursor").apply { mkdirs() }
            val blocker = java.io.File(obstructed, "busy").apply { writeText("lock") }
            try {
                var storageCleared = false
                val result =
                    clearAndroidAppData(context, hasWindowFocus = { true }) {
                        storageCleared = true
                        true
                    }
                assertTrue(storageCleared)
                assertEquals(DeviceEraseResult.Requested, result)
            } finally {
                blocker.delete()
                obstructed.delete()
            }
        }

    /** An empty clipboard with no pending cleanup does not delay a focused erase. */
    @Test
    fun emptyClipboardAllowsStorageClear() =
        runBlocking {
            useTestWorkManager(context)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertFalse(clipboard.hasPrimaryClip())
            assertEquals(DeviceEraseResult.Requested, clearAndroidAppData(context, hasWindowFocus = { true }) { true })
        }
}
