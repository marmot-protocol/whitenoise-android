package dev.ipf.whitenoise.android.notifications

import android.Manifest
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.RecordingNativePushFallbackPlatform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * #6353: a new push token reaches every account that can take it in one round, and an account that keeps failing is
 * retried, ever more slowly, until it is registered or no longer wants Push. Runs the production worker and sync.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushRegistrationRetryCoverageTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val app = RuntimeEnvironment.getApplication() as WhiteNoiseApplication
    private val failing = mutableSetOf<String>()
    private val platform = RecordingNativePushFallbackPlatform(app)
    private var capability = NativePushCapability.Available

    /** Starts on Push with notifications allowed and no token waiting. */
    @Before
    fun prepareDelivery() {
        BackgroundConnectionPreferences.setEnabledDurably(app, false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PushTokenStore.create(app).apply {
            clear()
            clearPendingNativePushRegistrationSync()
        }
    }

    /** One account's failure costs no other account its token, and only the failed one is tried again. */
    @Test
    fun everyAccountIsTriedWhenTheFirstFails() =
        withFixture { fixture, store ->
            failing += ACCOUNTS.first()
            assertEquals(Result.retry(), run(fixture))
            assertEquals(ACCOUNTS, fixture.upsertedPushRegistrations.toList())
            assertTrue("the failed account still needs the token", store.nativePushRegistrationSyncPending())

            failing.clear()
            assertEquals(Result.success(), run(fixture))
            assertEquals(ACCOUNTS + ACCOUNTS.first(), fixture.upsertedPushRegistrations.toList())
            assertFalse(store.nativePushRegistrationSyncPending())
        }

    /** An outage that outlasts the quick attempts still ends with the token registered, without opening the app. */
    @Test
    fun retriesContinueAfterALongOutage() =
        withFixture { fixture, store ->
            failing += ACCOUNTS
            repeat(LONG_OUTAGE_ATTEMPTS) { assertEquals(Result.retry(), run(fixture)) }
            assertTrue(store.nativePushRegistrationSyncPending())

            failing.clear()
            assertEquals(Result.success(), run(fixture))
            assertFalse(store.nativePushRegistrationSyncPending())
        }

    /** Turning Push off, which signing out also does, ends the retries. */
    @Test
    fun turningPushOffStopsRetrying() =
        withFixture { fixture, store ->
            failing += ACCOUNTS
            assertEquals(Result.retry(), run(fixture))

            ACCOUNTS.forEach { fixture.replaceNotificationSettings(settings(it, push = false)) }
            assertEquals(Result.success(), run(fixture))
            assertFalse(store.nativePushRegistrationSyncPending())
        }

    /** A token replaced while an old one is being registered gets its own request, not the old one's interval. */
    @Test
    fun aTokenReplacedDuringARetryStartsAFreshRequest() =
        runBlocking {
            val store = PushTokenStore.create(app)
            store.recordRotatedTokenAndPendingSync("token-A")
            var successors = 0
            val result =
                executeNativePushRegistrationSyncWork(
                    loadStore = { store },
                    scheduleSuccessor = {
                        successors++
                        true
                    },
                    syncRegistration = { store.recordRotatedTokenAndPendingSync("token-B") },
                )
            assertEquals(Result.success(), result)
            assertEquals(1, successors)
            assertTrue("token B is still waiting", store.nativePushRegistrationSyncPending())
        }

    /**
     * The same goes for a token replaced after the retry was queued and before it ran: the retry tries the new token
     * once, and a failure does not leave that token to the old one's interval.
     */
    @Test
    fun aTokenReplacedBeforeARetryRunsStartsAFreshRequest() =
        withFixture { fixture, store ->
            WorkManagerTestInitHelper.initializeTestWorkManager(app)
            val oldRequest = nativePushRegistrationSyncWorkRequest(store.nativePushRegistrationSyncGeneration())
            store.recordRotatedTokenAndPendingSync("newer-token")
            failing += ACCOUNTS

            assertEquals(Result.success(), run(fixture, oldRequest.tags.toList()))
            assertTrue("the newer token is still waiting", store.nativePushRegistrationSyncPending())
            val workName = NativePushRegistrationSyncScheduler.WORK_NAME
            val manager = WorkManager.getInstance(app)
            val queued = manager.getWorkInfosForUniqueWork(workName).get().single()
            val newerTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
            assertTrue("the newer token has its own request", newerTag in queued.tags)
        }

    /** Where Push is unavailable and Firebase cannot be turned off, the retry slows down instead of restarting. */
    @Test
    fun anUnfinishedRunWithoutPushKeepsItsSlowedRetry() =
        withFixture { fixture, store ->
            WorkManagerTestInitHelper.initializeTestWorkManager(app)
            ACCOUNTS.forEach { fixture.replaceNotificationSettings(settings(it, push = false)) }
            capability = NativePushCapability.FirebaseUnavailable
            platform.failAutoInitWrites = true
            val generation = store.nativePushRegistrationSyncGeneration()

            repeat(2) { assertEquals(Result.retry(), run(fixture)) }
            assertEquals("no new token, so no fresh request", generation, store.nativePushRegistrationSyncGeneration())

            platform.failAutoInitWrites = false
            assertEquals(Result.success(), run(fixture))
            assertFalse(store.nativePushRegistrationSyncPending())
        }

    /** Retries need a connection, and their interval doubles from the first wait to a fixed maximum. */
    @Test
    fun retriesNeedANetworkAndSlowDownToAMaximum() {
        val spec = nativePushRegistrationSyncWorkRequest().workSpec
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        spec.lastEnqueueTime = 0L
        val waits =
            (1..LONG_OUTAGE_ATTEMPTS).map { attempt ->
                spec.runAttemptCount = attempt
                spec.calculateNextRunTime()
            }
        assertEquals(NATIVE_PUSH_REGISTRATION_SYNC_BACKOFF_MS, waits.first())
        assertEquals(waits.sorted(), waits)
        assertEquals(WorkRequest.MAX_BACKOFF_MILLIS, waits.last())
        assertEquals(TimeUnit.HOURS.toMillis(5), waits.last())
    }

    /** Runs one WorkManager attempt of the production worker, for a request with [tags]. */
    private suspend fun run(
        fixture: NotificationBootstrapTestFixture,
        tags: List<String> = emptyList(),
    ): Result {
        val workerApp = NotificationWorkerTestApplication(app, fixture.appState)
        val worker = TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp).setTags(tags).build()
        return pumpingMainLooper { worker.doWork() }
    }

    /** Gives [block] three accounts on Push and a rotated token none of them has. */
    private fun withFixture(block: suspend (NotificationBootstrapTestFixture, PushTokenStore) -> Unit) =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = app,
                accounts = ACCOUNTS.map { AccountSummaryFfi(it, "id-$it", true, false, false, true, false) },
                initialNotificationSettings = settings(ACCOUNTS.first(), push = true),
                emitStartupNotification = false,
                onUpsertPushRegistration = { account -> if (account in failing) throw IOException("relay outage") },
                nativePushFallbackPlatform = platform,
                pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                nativePushCapabilityResolver = { capability },
                fcmTokenReader = { "rotated-token" },
            ).use { fixture ->
                ACCOUNTS.forEach { fixture.replaceNotificationSettings(settings(it, push = true)) }
                val store = PushTokenStore.create(app)
                assertTrue(store.recordRotatedTokenAndPendingSync("rotated-token"))
                block(fixture, store)
            }
        }

    /** Notification settings with notifications on and Push as given. */
    private fun settings(
        account: String,
        push: Boolean,
    ) = NotificationSettingsFfi(account, "id-$account", true, push)

    private companion object {
        val ACCOUNTS = listOf("account-a", "account-b", "account-c")
        const val LONG_OUTAGE_ATTEMPTS = 12
    }
}
