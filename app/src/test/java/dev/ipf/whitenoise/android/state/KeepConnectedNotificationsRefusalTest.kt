package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.NotificationManager
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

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

    /**
     * On Android 13+, granting POST_NOTIFICATIONS from an in-app prompt while the activity stays in the foreground
     * resumes a previously selected Keep connected service once default setup has settled, and does not start it before
     * default setup settles.
     */
    @Test
    fun inAppPermissionGrantResumesKeepConnectedInForegroundOnlyAfterSetupSettled() =
        runBlocking {
            val app = shadowOf(RuntimeEnvironment.getApplication())
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            app.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val unsettledFixture =
                fixture(platform = RecordingNativePushFallbackPlatform(context), nativeEnabled = false)
            try {
                unsettledFixture.bootstrap()
                unsettledFixture.appState.setAppInForeground(true)
                drainStartedServices()
                app.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                unsettledFixture.appState.refreshLocalNotificationPermission()
                unsettledFixture.runWithMainLooperPumping { delay(SETTLE_MS) }
                assertEquals("unsettled default setup must not start Keep connected", 0, drainStartedServices())
            } finally {
                unsettledFixture.appState.setAppInForeground(false)
                unsettledFixture.close()
            }

            val platform = RecordingNativePushFallbackPlatform(context)
            val settledFixture = fixture(platform = platform, nativeEnabled = false)
            try {
                settledFixture.bootstrap()
                settledFixture.appState.markDefaultNotificationsEnableAttempted()
                app.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                settledFixture.appState.setAppInForeground(true)
                settledFixture.runWithMainLooperPumping {
                    withTimeout(2_000L) { while (platform.stops.get() == 0) yield() }
                }
                drainStartedServices()
                app.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                settledFixture.appState.refreshLocalNotificationPermission()
                settledFixture.runWithMainLooperPumping {
                    withTimeoutOrNull(2_000L) { while (app.peekNextStartedService() == null) yield() }
                }
                assertTrue("in-app permission grant must resume Keep connected", drainStartedServices() > 0)
                assertTrue(settledFixture.appState.backgroundConnectionEnabled)
            } finally {
                settledFixture.appState.setAppInForeground(false)
                settledFixture.close()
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

    /**
     * When two automatic Local setups enter together (such as permission grant plus its effect), a second call whose
     * availability read finishes after the first call is admitted must not open a delivery transaction that cancels
     * the first call before Keep connected starts.
     */
    @Test
    @Config(sdk = [31])
    fun secondDefaultSetupReadFinishingAfterAdmissionDoesNotCancelTheFirst() =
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
                val secondReadResumed = CompletableDeferred<Runnable>()
                val gate = HoldSecondDispatchDispatcher(secondReadResumed)
                val second = async(gate) { fixture.appState.enableDefaultNotificationsIfReady() }
                val resumeSecond = withTimeout(2_000L) { secondReadResumed.await() }

                val first = async { fixture.appState.enableDefaultNotificationsIfReady() }
                awaitStart(fixture, platform)

                // First call is admitted and awaiting service acknowledgement; resume the second call's post-read step.
                resumeSecond.run()
                val secondResult =
                    fixture.runWithMainLooperPumping { withTimeoutOrNull(2_000L) { second.await() } }
                assertEquals("second call must exit without opening a transaction", false, secondResult)

                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                assertTrue("first admitted call must still complete and start Keep connected", first.await())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(
                    "automatic setup preserves an intentionally disabled account setting",
                    fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled,
                )
            } finally {
                fixture.close()
            }
        }

    /**
     * When automatic Push setup is queued behind the delivery-mode lock and the person explicitly picks Local in
     * Settings, Local supersedes Push and settles initial setup once persistent delivery is confirmed — even when
     * follow-up push cleanup fails — so relaunching the app keeps Local selected.
     */
    @Test
    fun explicitLocalWinningOverQueuedDefaultPushRemainsSelectedAfterRelaunch() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val firstLaunch =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    fcmAvailable = true,
                    onSetNative = { account, _ -> settings(account, nativeEnabled = true) },
                )
            try {
                firstLaunch.bootstrap()
                val modeMutex = firstLaunch.appState.notificationDelivery.notificationDeliveryModeMutex
                modeMutex.lock()
                val defaultPush: Deferred<Boolean>
                val explicitLocal: Deferred<Boolean>
                try {
                    defaultPush = async { firstLaunch.appState.enableDefaultNotificationsIfReady() }
                    firstLaunch.runWithMainLooperPumping {
                        withTimeout(2_000L) {
                            while (!firstLaunch.appState.notificationDeliveryModeBusy) yield()
                        }
                    }
                    explicitLocal =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            firstLaunch.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local)
                        }
                } finally {
                    modeMutex.unlock()
                }
                awaitStart(firstLaunch, platform)
                firstLaunch.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                assertFalse("explicit Local must supersede queued default Push", defaultPush.await())
                assertFalse("push cleanup failure returns false while keeping Local active", explicitLocal.await())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(NotificationDeliveryMode.Local, firstLaunch.appState.notificationDeliveryMode())
            } finally {
                firstLaunch.close()
            }

            val relaunchPlatform = RecordingNativePushFallbackPlatform(context)
            val relaunch = fixture(platform = relaunchPlatform, nativeEnabled = false, fcmAvailable = true)
            try {
                relaunch.bootstrap()
                assertFalse(
                    "default setup must not re-run after confirmed explicit Local settled initial setup",
                    relaunch.appState.enableDefaultNotificationsIfReady(),
                )
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(NotificationDeliveryMode.Local, relaunch.appState.notificationDeliveryMode())
                assertTrue(relaunch.upsertedPushRegistrations.isEmpty())
                assertFalse(relaunch.notificationSettings(ACCOUNT_A).nativePushEnabled)
            } finally {
                relaunch.close()
            }
        }

    /**
     * With initial setup pending, stopping the process after explicit Local is acknowledged and native Push disable
     * commits must not lose the Local choice while registration cleanup is still running.
     */
    @Test
    fun explicitLocalRemainsSelectedIfProcessStopsDuringPushRegistrationCleanup() =
        runBlocking {
            val cleanupStarted = CountDownLatch(1)
            val releaseCleanup = CountDownLatch(1)
            val firstPlatform = RecordingNativePushFallbackPlatform(context)
            val firstLaunch =
                fixture(
                    platform = firstPlatform,
                    nativeEnabled = true,
                    fcmAvailable = true,
                    onClear = {
                        cleanupStarted.countDown()
                        check(releaseCleanup.await(10, TimeUnit.SECONDS))
                        completedPushRegistrationClear()
                    },
                )
            var explicitLocal: Deferred<Boolean>? = null
            var acknowledgement: Job? = null
            try {
                firstLaunch.bootstrap()
                explicitLocal =
                    async {
                        firstLaunch.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local)
                    }
                awaitStart(firstLaunch, firstPlatform)
                acknowledgement =
                    firstLaunch.beginNativePushFallbackRuntimeAcknowledgement(firstPlatform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                firstLaunch.runWithMainLooperPumping {
                    withTimeout(5_000L) { while (cleanupStarted.count > 0L) yield() }
                }
                assertFalse("explicit Local call is still awaiting registration cleanup", explicitLocal.isCompleted)

                val relaunchPlatform = RecordingNativePushFallbackPlatform(context)
                val relaunch = fixture(platform = relaunchPlatform, nativeEnabled = false, fcmAvailable = true)
                try {
                    relaunch.bootstrap()
                    assertFalse(
                        "default setup must not re-run after explicit Local committed its Push disable",
                        relaunch.appState.enableDefaultNotificationsIfReady(),
                    )
                    assertEquals("relaunch must not stop Keep connected", 0, relaunchPlatform.stops.get())
                    assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                    assertEquals(NotificationDeliveryMode.Local, relaunch.appState.notificationDeliveryMode())
                    assertTrue(relaunch.upsertedPushRegistrations.isEmpty())
                    assertFalse(relaunch.notificationSettings(ACCOUNT_A).nativePushEnabled)
                } finally {
                    relaunch.close()
                }
            } finally {
                releaseCleanup.countDown()
                explicitLocal?.cancel()
                firstLaunch.runWithMainLooperPumping {
                    withTimeoutOrNull(2_000L) {
                        explicitLocal?.join()
                        acknowledgement?.join()
                    }
                }
                firstLaunch.close()
            }
        }

    /** Runs the first dispatch immediately and holds the second dispatch (post-IO resumption) in [heldSecond]. */
    private class HoldSecondDispatchDispatcher(
        private val heldSecond: CompletableDeferred<Runnable>,
    ) : CoroutineDispatcher() {
        private val firstDispatched = AtomicBoolean(false)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (firstDispatched.compareAndSet(false, true)) {
                block.run()
            } else if (!heldSecond.complete(block)) {
                block.run()
            }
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
