package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Invariant gate: an automatic fallback from Push is temporary, a connection the user chose is not (#6352). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class PushFallbackReturnCoverageTest : NotificationDeliveryModeTestBase() {
    private var capability = NativePushCapability.Available
    private var capabilityAfterOneRead: NativePushCapability? = null

    /** Play services being unavailable for a while moves a Push user away and then back. */
    @Test
    fun pushReturnsWhenItWorksAgain() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                loseCapability(fixture, platform)
                assertDelivery(fixture, NotificationDeliveryMode.Local)
                assertEquals(setOf(ACCOUNT_A), replacedPush())
                fixture.appState.notificationDelivery.connectionStalled = true

                capability = NativePushCapability.Available
                assertTrue(fixture.reconcile())

                assertDelivery(fixture, NotificationDeliveryMode.Fcm)
                assertTrue("the fallback is over", replacedPush().isEmpty())
                assertFalse(fixture.appState.notificationDelivery.connectionStalled)
                assertEquals("Push must be registered before it takes over", 1, fixture.upsertedPushRegistrations.size)
            }
        }

    /** Push coming back right after the check that ended it is still a fallback, so the user returns to it. */
    @Test
    fun pushReturningDuringTheFallbackIsNotMissed() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                capabilityAfterOneRead = NativePushCapability.Available
                loseCapability(fixture, platform)
                assertDelivery(fixture, NotificationDeliveryMode.Local)
                assertEquals(setOf(ACCOUNT_A), replacedPush())

                assertTrue(fixture.reconcile())
                assertDelivery(fixture, NotificationDeliveryMode.Fcm)
            }
        }

    /** An account whose setting cannot be read may have been on Push, so it is remembered too. */
    @Test
    fun anAccountThatCannotBeReadIsRemembered() =
        runBlocking {
            var readable = true
            fixture(
                platform = RecordingNativePushFallbackPlatform(context),
                nativeEnabled = true,
                onNotificationSettings = { account ->
                    check(readable) { "settings cannot be read" }
                    settings(account, nativeEnabled = true)
                },
            ).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                BackgroundConnectionPreferences.setReplacedPushAccounts(context, emptySet())
                delivery.backgroundConnectionEnabled = false
                readable = false

                val runtime = checkNotNull(delivery.marmotRuntime)
                delivery.rememberPushBeforeFallback(runtime, listOf(ACCOUNT_A), pushAvailable = false) { true }

                assertEquals(setOf(ACCOUNT_A), replacedPush())
            }
        }

    /** The fallback is still recognised after the app's process ends, on the next cold open. */
    @Test
    fun pushReturnsOnAColdOpenAfterTheFallback() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                loseCapability(fixture, platform)
            }

            capability = NativePushCapability.Available
            pushFixture(RecordingNativePushFallbackPlatform(context), nativeEnabled = false).use { reopened ->
                try {
                    reopened.appState.setAppInForeground(true)
                    reopened.bootstrap()
                    reopened.runWithMainLooperPumping {
                        withTimeout(10_000L) { while (reopened.appState.backgroundConnectionEnabled) yield() }
                    }
                    assertTrue(reopened.notificationSettings(ACCOUNT_A).nativePushEnabled)
                } finally {
                    reopened.appState.setAppInForeground(false)
                }
            }
        }

    /** Choosing the background connection in settings during a fallback makes it the user's own choice. */
    @Test
    fun aChosenConnectionStaysWhenPushWorksAgain() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                loseCapability(fixture, platform)
                assertTrue(
                    fixture.answeringStarts(platform) {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local)
                    },
                )

                capability = NativePushCapability.Available
                assertTrue(fixture.answeringStarts(platform) { fixture.reconcile() })

                assertDelivery(fixture, NotificationDeliveryMode.Local)
                assertTrue(fixture.upsertedPushRegistrations.isEmpty())
            }
        }

    /** A user who never used Push is not moved to it when Play services appears. */
    @Test
    fun aConnectionThatWasNeverAFallbackStays() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            capability = NativePushCapability.GooglePlayServicesUnavailable
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                loseCapability(fixture, platform)
                capability = NativePushCapability.Available
                assertTrue(fixture.answeringStarts(platform) { fixture.reconcile() })
                assertDelivery(fixture, NotificationDeliveryMode.Local)
            }
        }

    /** The fallback of an account that is signed out does not move another account's own connection to Push. */
    @Test
    fun aSignedOutAccountsFallbackIsNotInherited() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            BackgroundConnectionPreferences.setReplacedPushAccounts(context, setOf(ACCOUNT_B))
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                assertTrue(fixture.answeringStarts(platform) { fixture.reconcile() })
                assertDelivery(fixture, NotificationDeliveryMode.Local)
            }
        }

    /** A change of transport while Push works is not a fallback, so it is not undone on the next app return. */
    @Test
    fun aChangeWhilePushWorksIsNotAFallback() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            pushFixture(RecordingNativePushFallbackPlatform(context), nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                val runtime = checkNotNull(delivery.marmotRuntime)
                BackgroundConnectionPreferences.setReplacedPushAccounts(context, setOf(ACCOUNT_A))

                delivery.rememberPushBeforeFallback(runtime, listOf(ACCOUNT_A), pushAvailable = true) { true }

                assertTrue(replacedPush().isEmpty())
            }
        }

    /** An account removed from the device leaves nothing behind, and the others keep their fallback. */
    @Test
    fun removingAnAccountForgetsOnlyItsFallback() {
        BackgroundConnectionPreferences.setReplacedPushAccounts(context, setOf(ACCOUNT_A, ACCOUNT_B))
        BackgroundConnectionPreferences.removeAccounts(context) { it == ACCOUNT_B }
        assertEquals(setOf(ACCOUNT_A), replacedPush())
    }

    /** While Push cannot register yet, the working connection keeps running and Push is tried again later. */
    @Test
    fun aFailedReturnKeepsTheWorkingConnection() =
        runBlocking {
            var token: String? = null
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true, tokenReader = { token }).use { fixture ->
                fixture.bootstrap()
                loseCapability(fixture, platform)

                capability = NativePushCapability.Available
                assertFalse(fixture.reconcile())
                assertDelivery(fixture, NotificationDeliveryMode.Local)

                token = "test-token"
                assertTrue(fixture.reconcile())
                assertDelivery(fixture, NotificationDeliveryMode.Fcm)
            }
        }

    /** The accounts White Noise remembers moving from Push. */
    private fun replacedPush() = BackgroundConnectionPreferences.replacedPushAccounts(context)

    /** Reconciles while Play services is unavailable, which starts the fallback connection. */
    private suspend fun loseCapability(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
    ) {
        capability = NativePushCapability.GooglePlayServicesUnavailable
        assertTrue(fixture.answeringStarts(platform) { fixture.reconcile() })
    }

    /** Runs [change] while every service start it requests comes up, as it would on a phone. */
    private suspend fun NotificationBootstrapTestFixture.answeringStarts(
        platform: RecordingNativePushFallbackPlatform,
        change: suspend () -> Boolean,
    ): Boolean =
        coroutineScope {
            val answered = platform.starts.size
            val result = async { change() }
            runWithMainLooperPumping {
                withTimeout(10_000L) { while (platform.starts.size == answered && !result.isCompleted) yield() }
            }
            if (platform.starts.size > answered) acknowledgeNativePushFallbackRuntime(platform.starts.last())
            result.await()
        }

    /** Runs the production reconcile that an app return runs. */
    private suspend fun NotificationBootstrapTestFixture.reconcile(): Boolean =
        runWithMainLooperPumping { appState.notificationDelivery.reconcileNotificationDeliveryMode() }

    /** Checks that exactly the transport of [mode] is on. */
    private fun assertDelivery(
        fixture: NotificationBootstrapTestFixture,
        mode: NotificationDeliveryMode,
    ) {
        val push = mode == NotificationDeliveryMode.Fcm
        assertEquals(push, fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
        assertEquals(!push, fixture.appState.backgroundConnectionEnabled)
        assertEquals(!push, BackgroundConnectionPreferences.isEnabled(context))
    }

    /** One signed-in account whose Push capability follows [capability]. */
    private fun pushFixture(
        platform: NativePushFallbackPlatform,
        nativeEnabled: Boolean,
        tokenReader: suspend () -> String? = { "test-token" },
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = listOf(account(ACCOUNT_A)),
        initialNotificationSettings = settings(ACCOUNT_A, nativeEnabled),
        nativePushFallbackPlatform = platform,
        pushServerConfigProvider = { CONFIG },
        fcmTokenReader = tokenReader,
        nativePushCapabilityResolver = {
            capability.also {
                capabilityAfterOneRead?.let { next -> capability = next }
                capabilityAfterOneRead = null
            }
        },
    )
}
