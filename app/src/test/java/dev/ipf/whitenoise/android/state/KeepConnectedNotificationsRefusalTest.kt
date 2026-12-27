package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.NotificationManager
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Taking White Noise's notifications away while the app is open stops a running Keep connected, and the choice
 * stays for them to return (#6381). Below Android 13 the app's switch in system settings is the only refusal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class KeepConnectedNotificationsRefusalTest : NotificationDeliveryModeTestBase() {
    /** Losing the notification permission stops Keep connected once, starts nothing and keeps the person's choice. */
    @Test
    fun permissionLossStopsKeepConnectedAndKeepsTheChoice() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (platform.stops.get() == 0) yield()
                    }
                }
                assertFalse(fixture.appState.localNotificationPermissionGranted)
                assertEquals("permission loss stops the kept connection once", 1, platform.stops.get())
                assertTrue("the choice stays for notifications to return", fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(platform.starts.isEmpty())
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Below Android 13, switching the app's notifications off stops Keep connected until they are back on. */
    @Test
    @Config(sdk = [31])
    fun theAppsNotificationSwitchStopsKeepConnectedBelowAndroid13UntilItIsBackOn() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                switchNotifications(on = false)
                drainStartedServices()
                val beforeReturn = platform.connectionEvents.size
                fixture.appState.setAppInForeground(true)
                fixture.awaitLastConnectionEvent(platform, CONNECTION_STOP, "switching notifications off stops it")
                val firstReturn = platform.connectionEvents.drop(beforeReturn)
                assertFalse("the first return while off starts nothing: $firstReturn", CONNECTION_START in firstReturn)
                assertEquals("the first return while off starts no service", 0, drainStartedServices())
                assertTrue("the choice stays for notifications to return", fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))

                val whileOff = platform.connectionEvents.size
                fixture.appState.setAppInForeground(false)
                drainStartedServices()
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping { delay(SETTLE_MS) }
                val reopened = platform.connectionEvents.drop(whileOff)
                assertFalse("opening the app while off starts nothing: $reopened", CONNECTION_START in reopened)
                assertEquals("opening the app while off starts no service", 0, drainStartedServices())

                switchNotifications(on = true)
                fixture.appState.refreshLocalNotificationPermission()
                val app = shadowOf(RuntimeEnvironment.getApplication())
                fixture.runWithMainLooperPumping {
                    withTimeoutOrNull(2_000L) { while (app.peekNextStartedService() == null) yield() }
                }
                assertTrue("switching them back on resumes it", drainStartedServices() > 0)
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /**
     * A read of the app's switch while the app is open only stops or resumes the kept connection. It never takes over
     * the delivery choice, which a Push choice still waiting for its token relies on.
     */
    @Test
    @Config(sdk = [31])
    fun aSwitchReadNeverTakesOverTheDeliveryChoice() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping { delay(SETTLE_MS) }
                val deliveryIntent = fixture.appState.notificationDelivery.notificationDeliveryModeIntent
                val choice = deliveryIntent.capture()
                switchNotifications(on = false)
                fixture.appState.refreshLocalNotificationPermission()
                fixture.awaitLastConnectionEvent(platform, CONNECTION_STOP, "the switch read stops it")
                switchNotifications(on = true)
                fixture.appState.refreshLocalNotificationPermission()
                fixture.runWithMainLooperPumping { delay(SETTLE_MS) }
                assertTrue(
                    "a switch read never takes over the delivery choice",
                    deliveryIntent.isCurrent(choice),
                )
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /**
     * Below Android 13, Local cannot be chosen while the app's notifications are switched off, even before the app's
     * own read of the switch has finished.
     */
    @Test
    @Config(sdk = [31])
    fun localIsRefusedWhileTheAppsNotificationsAreOffBelowAndroid13() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                switchNotifications(on = false)
                val startsBefore = platform.starts.size
                val choiceBefore = BackgroundConnectionPreferences.isEnabled(context)
                val chosen =
                    fixture.runWithMainLooperPumping {
                        withTimeoutOrNull(2_000L) {
                            fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local)
                        }
                    }
                assertEquals("Local must be refused while the app's notifications are off", false, chosen)
                assertEquals(
                    "explicit Local refusal must still explain why",
                    AppText.Resource(R.string.toast_notification_permission_needed),
                    fixture.appState.toast?.title,
                )
                assertEquals("a refused Local starts nothing", startsBefore, platform.starts.size)
                assertEquals("the choice stays", choiceBefore, BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.close()
            }
        }

    /**
     * Below Android 13, automatic default setup with Push unavailable defers silently while the app's notifications
     * are switched off, stays eligible once they return, and preserves an intentionally disabled account setting.
     */
    @Test
    @Config(sdk = [31])
    fun defaultSetupDefersSilentlyWhileNotificationsAreOffBelowAndroid13() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    initialLocalEnabled = false,
                    fcmAvailable = false,
                )
            try {
                fixture.bootstrap()
                switchNotifications(on = false)
                val deferred =
                    fixture.runWithMainLooperPumping {
                        withTimeoutOrNull(2_000L) { fixture.appState.enableDefaultNotificationsIfReady() }
                    }
                assertEquals("automatic setup must defer while notifications are off", false, deferred)
                assertNull("automated refusal must stay silent", fixture.appState.toast)
                assertTrue("deferred setup starts nothing", platform.starts.isEmpty())
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))

                switchNotifications(on = true)
                assertDefaultSetupRunsOnceWithoutEnablingLocal(fixture, platform)
            } finally {
                fixture.close()
            }
        }

    /**
     * Below Android 13, if the app's notification switch turns off after the pre-check while automatic default setup
     * is queued on the delivery-mode lock, setup refuses silently without consuming the one-shot and remains eligible
     * once notifications return.
     */
    @Test
    @Config(sdk = [31])
    fun queuedDefaultSetupDefersWithoutConsumingOneShotWhenNotificationsTurnOff() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    initialLocalEnabled = false,
                    fcmAvailable = false,
                )
            try {
                fixture.bootstrap()
                switchNotifications(on = true)
                val modeMutex = fixture.appState.notificationDelivery.notificationDeliveryModeMutex
                modeMutex.lock()
                val queued =
                    try {
                        val job = async { fixture.appState.enableDefaultNotificationsIfReady() }
                        fixture.runWithMainLooperPumping {
                            withTimeout(2_000L) {
                                while (!fixture.appState.notificationDeliveryModeBusy) yield()
                            }
                        }
                        switchNotifications(on = false)
                        job
                    } finally {
                        modeMutex.unlock()
                    }
                val queuedResult =
                    fixture.runWithMainLooperPumping { withTimeoutOrNull(2_000L) { queued.await() } }
                assertEquals("queued setup must defer when notifications turn off", false, queuedResult)
                assertNull("queued automated refusal must stay silent", fixture.appState.toast)
                assertTrue("queued refused setup starts nothing", platform.starts.isEmpty())
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))

                switchNotifications(on = true)
                assertDefaultSetupRunsOnceWithoutEnablingLocal(fixture, platform)
            } finally {
                fixture.close()
            }
        }

    /** Runs automatic default setup once, confirms Local starts without turning local rendering back on. */
    private suspend fun assertDefaultSetupRunsOnceWithoutEnablingLocal(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
    ) {
        val setup =
            coroutineScope {
                val job = async { fixture.appState.enableDefaultNotificationsIfReady() }
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                job.await()
            }
        assertTrue("automatic setup stays eligible after notifications return", setup)
        assertNull("automatic setup shows no permission refusal", fixture.appState.toast)
        assertTrue(BackgroundConnectionPreferences.isEnabled(context))
        assertFalse(
            "automatic setup preserves an intentionally disabled account setting",
            fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled,
        )
        assertFalse(
            "the one-shot is consumed after automatic setup runs",
            fixture.appState.enableDefaultNotificationsIfReady(),
        )
    }

    /** Turns the app's notifications back on, since the shadow keeps the switch in a static field across tests. */
    @After
    fun restoreTheNotificationSwitch() = switchNotifications(on = true)

    /** Switches the app's notifications on or off in system settings, which below Android 13 is the only control. */
    private fun switchNotifications(on: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(on)
    }

    /** Empties the application's queue of started services and returns how many Keep connected starts it held. */
    private fun drainStartedServices(): Int {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        var starts = 0
        while (true) {
            val intent = app.nextStartedService ?: return starts
            if (intent.action?.endsWith("START_STREAM_FOREGROUND_SERVICE") == true) starts += 1
        }
    }

    /** Waits until [platform]'s latest start or stop is [expected], failing with [why] after two seconds. */
    private suspend fun NotificationBootstrapTestFixture.awaitLastConnectionEvent(
        platform: RecordingNativePushFallbackPlatform,
        expected: String,
        why: String,
    ) {
        val reached =
            runWithMainLooperPumping {
                withTimeoutOrNull(2_000L) {
                    while (platform.connectionEvents.lastOrNull() != expected) yield()
                    delay(SETTLE_MS)
                    platform.connectionEvents.lastOrNull() == expected
                }
            }
        assertEquals("$why: ${platform.connectionEvents}", true, reached)
    }

    private companion object {
        /** Time for overtaken reads and reconciliations to finish before the last event is trusted. */
        const val SETTLE_MS = 500L
    }
}
