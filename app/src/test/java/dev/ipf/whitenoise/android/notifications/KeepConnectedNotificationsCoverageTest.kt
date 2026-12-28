package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Looper
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBroadcastPendingResult
import java.util.concurrent.TimeUnit

private const val SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val EXTRA_START_TRIGGER = "dev.ipf.whitenoise.android.notifications.EXTRA_START_TRIGGER"

/**
 * Android never starts or keeps Keep connected on its own unless the person chose it and Android shows White Noise's
 * notifications (#6381): not after a reboot or an app update, not on a sticky restart, and not at the end of a push
 * wake or token sync. Without notifications the connection would run with its ongoing notification and every alert
 * hidden.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class KeepConnectedNotificationsCoverageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val heldMain = StandardTestDispatcher(TestCoroutineScheduler())
    private var lifecycle: ServiceController<NotificationStreamForegroundService>? = null

    /** Starts with no saved Keep connected choice, which reads as chosen, and a Main the test runs by hand. */
    @Before
    fun startWithoutAChoice() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        Dispatchers.setMain(heldMain)
    }

    /** Destroys the service a test created and puts the Main dispatcher back. */
    @After
    fun restoreMain() {
        lifecycle?.destroy()
        Dispatchers.resetMain()
    }

    /** A reboot or an app update starts the unset (chosen) connection only while notifications are allowed. */
    @Test
    fun bootAndUpdateStartKeepConnectedOnlyWhileNotificationsAreAllowed() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        deliver(BackgroundConnectionPolicy.ACTION_BOOT_COMPLETED)
        assertSystemWakeStart("an allowed boot starts the unset, so chosen, connection")

        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        deliver(BackgroundConnectionPolicy.ACTION_BOOT_COMPLETED)
        deliver(BackgroundConnectionPolicy.ACTION_MY_PACKAGE_REPLACED)
        assertNull("no start without the notification permission", shadowOf(context).nextStartedService)

        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notificationSwitch(on = false)
        deliver(BackgroundConnectionPolicy.ACTION_BOOT_COMPLETED)
        assertNull("no start while the app's notifications are off", shadowOf(context).nextStartedService)
    }

    /** Below Android 13 there is no permission to ask, so the app's notification switch alone decides. */
    @Config(sdk = [30])
    @Test
    fun belowAndroid13TheNotificationSwitchDecidesTheBootStart() {
        notificationSwitch(on = false)
        deliver(BackgroundConnectionPolicy.ACTION_BOOT_COMPLETED)
        assertNull("no start while the app's notifications are off", shadowOf(context).nextStartedService)

        notificationSwitch(on = true)
        deliver(BackgroundConnectionPolicy.ACTION_BOOT_COMPLETED)
        assertSystemWakeStart("switching notifications back on lets the next boot start it")
    }

    /** Android's restart of a killed service ends at once while notifications are not allowed. */
    @Test
    fun stickyRestartWithoutNotificationsReleasesTheConnection() {
        BackgroundConnectionPreferences.setEnabledDurably(context, true)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        lifecycle = controller
        val service = controller.get()

        // A sticky restart is a start command without an intent.
        service.onStartCommand(null, 0, 1)
        assertTrue("the restart promotes the connection first", service.foreground.connectionServiceType != 0)

        awaitCondition("a sticky restart without notifications must release the connection") {
            heldMain.scheduler.runCurrent()
            service.foreground.connectionServiceType == 0
        }
        assertTrue(shadowOf(service as Service).isForegroundStopped)
    }

    /**
     * The service answers its bootstrap loop with the same check, so a push wake or token sync ends instead of
     * staying as a kept connection, and a failed round stops instead of retrying for it.
     */
    @Test
    fun theBootstrapLoopAsksTheSameCheck() {
        val host = appModuleSource(SERVICE_PATH).functionBody("bootstrapHost")
        assertTrue(
            "bootstrapHost must answer Keep connected with canKeepConnected",
            "keepConnectedMayRun() = canKeepConnected(appState.backgroundConnectionEnabled)" in host,
        )
    }

    /** Sends [action] as Android would and waits until the receiver's background work has finished. */
    private fun deliver(action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
        val receiver =
            shadowOf(context)
                .registeredReceivers
                .map { it.broadcastReceiver }
                .single { it is BackgroundConnectionBootReceiver }
        val pending = shadowOf(receiver).originalPendingResult
        Shadow.extract<ShadowBroadcastPendingResult>(pending).future.get(10, TimeUnit.SECONDS)
    }

    /** Turns White Noise's notifications on or off as the app's switch in system settings does. */
    private fun notificationSwitch(on: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(on)
    }

    /** Asserts that the receiver queued exactly one Keep connected start for a system wake. */
    private fun assertSystemWakeStart(message: String) {
        val start = shadowOf(context).nextStartedService
        assertEquals(message, NotificationStreamForegroundService::class.java.name, start?.component?.className)
        assertEquals("system_wake", start?.getStringExtra(EXTRA_START_TRIGGER))
        assertNull("one start per wake", shadowOf(context).nextStartedService)
    }
}
