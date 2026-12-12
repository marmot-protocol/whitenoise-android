package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.service.notification.NotificationListenerService
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.runShellCommand
import dev.ipf.whitenoise.android.waitUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Provisions notification permission on emulators and manages debug notification-listener access for device tests. */
internal class NotificationTimingListenerProvisioner(
    private val instrumentation: Instrumentation,
) {
    private val context = instrumentation.targetContext
    private val listener = ComponentName(context, NotificationTimingListenerService::class.java)
    private var listenerProvisioned = false

    /** Provisions emulator notification access while preserving permission state on physical devices. */
    fun provisionWithEmulatorPermission(connectTimeoutMs: Long = DEFAULT_LISTENER_CONNECT_TIMEOUT_MS) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED &&
                instrumentation.runShellCommand("getprop ro.kernel.qemu").trim() == "1"
            ) {
                instrumentation.uiAutomation.grantRuntimePermission(
                    context.packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            }
            assertEquals(
                "Grant notification permission on the selected test device before running; the test preserves it",
                PackageManager.PERMISSION_GRANTED,
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS),
            )
        }
        bindListener(connectTimeoutMs)
    }

    /** Grants temporary listener access if absent and waits until the debug listener connects. */
    fun bindListener(connectTimeoutMs: Long = DEFAULT_LISTENER_CONNECT_TIMEOUT_MS) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        // A pre-granted listener may stay bound across methods. Its callbacks own this flag;
        // requestRebind does not guarantee a new onListenerConnected callback for an existing binding.
        if (!notificationManager.isNotificationListenerAccessGranted(listener)) {
            NotificationTimingDeviceEvents.listenerConnected = false
            listenerProvisioned = true
            instrumentation.runShellCommand("cmd notification allow_listener ${listener.flattenToString()}")
        }
        NotificationListenerService.requestRebind(listener)
        assertTrue(
            "Debug notification listener did not connect; verify notification-listener access on the device",
            waitUntil(connectTimeoutMs) { NotificationTimingDeviceEvents.listenerConnected },
        )
    }

    /** Drops synthetic events and revokes only listener access provisioned by this fixture. */
    fun release() {
        NotificationTimingDeviceEvents.clear()
        if (listenerProvisioned) {
            instrumentation.runShellCommand("cmd notification disallow_listener ${listener.flattenToString()}")
            listenerProvisioned = false
        }
    }

    private companion object {
        // Instrumentation can kill an already-bound process; allow Android's 10-second rebind delay.
        const val DEFAULT_LISTENER_CONNECT_TIMEOUT_MS = 15_000L
    }
}
