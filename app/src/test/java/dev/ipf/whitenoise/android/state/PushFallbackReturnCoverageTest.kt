package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Names the thread that writes the remembered accounts while the user chooses the connection. */
private const val FALLBACK_WRITER_THREAD = "push-fallback-set-writer"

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

    /** Cleaning up a removed account while the user chooses the connection cannot bring the fallback back. */
    @Test
    fun accountCleanupCannotUndoAChosenConnection() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true, accounts = listOf(ACCOUNT_A, ACCOUNT_B)).use { fixture ->
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                fixture.bootstrap()
                loseCapability(fixture, platform)
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), replacedPush())

                val chosen =
                    fixture.chooseLocalDuring(platform) { overlap ->
                        BackgroundConnectionPreferences.removeAccounts(context) { account ->
                            overlap()
                            account == ACCOUNT_B
                        }
                    }

                assertTrue(chosen)
                assertStaysLocalWhenPushWorksAgain(fixture, platform)
            }
        }

    /** A fallback that passed its check just before the user chose the connection cannot record itself after. */
    @Test
    fun aLateFallbackCannotUndoAChosenConnection() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            pushFixture(platform, nativeEnabled = true).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                val runtime = checkNotNull(delivery.marmotRuntime)
                val fallbackOwner = checkNotNull(delivery.captureNativePushFallbackOwner())
                var checkPassed = false

                val chosen =
                    fixture.chooseLocalDuring(platform) { overlap ->
                        runBlocking {
                            delivery.rememberPushBeforeFallback(runtime, listOf(ACCOUNT_A), pushAvailable = false) {
                                checkPassed = delivery.ownsNativePushFallback(fallbackOwner)
                                overlap()
                                checkPassed
                            }
                        }
                    }

                assertTrue("the fallback must have passed its check before the choice", checkPassed)
                assertTrue(chosen)
                assertStaysLocalWhenPushWorksAgain(fixture, platform)
            }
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

    /** Checks that nothing is remembered and that an app return with Push working keeps the chosen connection. */
    private suspend fun assertStaysLocalWhenPushWorksAgain(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
    ) {
        assertEquals("a chosen connection is no fallback", emptySet<String>(), replacedPush())
        capability = NativePushCapability.Available
        assertTrue(fixture.answeringStarts(platform) { fixture.reconcile() })
        assertDelivery(fixture, NotificationDeliveryMode.Local)
        assertTrue("Push must not take over a chosen connection", fixture.upsertedPushRegistrations.isEmpty())
    }

    /**
     * Runs [write] on its own thread. Between its read and its write of the remembered accounts, it calls the hook it
     * is given, and the user chooses the background connection in settings on this thread. The hook returns once
     * that choice has finished, or once the choice waits for [write] to finish first. Returns the choice's result.
     */
    private suspend fun NotificationBootstrapTestFixture.chooseLocalDuring(
        platform: RecordingNativePushFallbackPlatform,
        write: (overlap: () -> Unit) -> Unit,
    ): Boolean {
        val inWindow = CountDownLatch(1)
        val choiceDone = AtomicBoolean(false)
        val failure = AtomicReference<Throwable>()
        val writer =
            thread(name = FALLBACK_WRITER_THREAD) {
                runCatching {
                    write {
                        if (inWindow.count > 0L) {
                            inWindow.countDown()
                            awaitCondition("the choice neither finished nor waited for the write") {
                                choiceDone.get() || threadWaitsFor(FALLBACK_WRITER_THREAD)
                            }
                        }
                    }
                }.onFailure(failure::set)
            }
        withTimeout(10_000L) { while (inWindow.count > 0L && writer.isAlive) delay(1L) }
        failure.get()?.let { throw it }
        check(inWindow.count == 0L) { "the write never reached the hook" }
        val chosen = answeringStarts(platform) { appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
        choiceDone.set(true)
        writer.join(10_000L)
        check(!writer.isAlive) { "the write never finished" }
        failure.get()?.let { throw it }
        return chosen
    }

    /**
     * True when some thread is blocked entering a monitor that the thread named [owner] holds. Matches the start of
     * the name, because coroutine debug mode appends " @coroutine#N" while a coroutine runs on that thread.
     */
    private fun threadWaitsFor(owner: String): Boolean =
        ManagementFactory.getThreadMXBean().dumpAllThreads(false, false).any {
            it.threadState == Thread.State.BLOCKED && it.lockOwnerName?.startsWith(owner) == true
        }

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

    /** Signed-in [accounts], [ACCOUNT_A] first, whose Push capability follows [capability]. */
    private fun pushFixture(
        platform: NativePushFallbackPlatform,
        nativeEnabled: Boolean,
        tokenReader: suspend () -> String? = { "test-token" },
        accounts: List<String> = listOf(ACCOUNT_A),
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = accounts.map(::account),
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
