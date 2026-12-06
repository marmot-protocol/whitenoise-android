package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Firebase auto-init is off in the manifest (#4081). A sync for accounts already on Push turns it on right
 * before it reads an FCM token. A new Push selection reads its token with auto-init still off and turns it on
 * only once its cutover commits. It goes off when every account leaves native push, a change fails or the
 * last account is removed. A device that only uses the persistent connection never turns it on and never
 * reads a token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FcmAutoInitDeliveryTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Starts every test with the persistent connection off and the notification permission granted. */
    @Before
    fun resetDeliveryState() {
        BackgroundConnectionPreferences.setEnabledDurably(context, false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Stops the foreground service a persistent-delivery test may have started. */
    @After
    fun stopTestService() {
        NotificationStreamForegroundService.stop(context)
    }

    /**
     * A first Push selection reads its token with auto-init still off and turns auto-init on only once every
     * account's registration has committed, so a provisional selection never starts the SDK's background sync.
     */
    @Test
    fun fcmSelectionEnablesAutoInitOnlyAfterRegistration() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val writesAtTokenRead = CopyOnWriteArrayList<List<Boolean>>()
            val writesAtUpsert = CopyOnWriteArrayList<List<Boolean>>()
            val recordUpsert: (String) -> Unit = { writesAtUpsert += platform.autoInitWrites.toList() }
            val fixture =
                fixture(platform, nativeEnabled = false, onUpsert = recordUpsert) {
                    writesAtTokenRead += platform.autoInitWrites.toList()
                    TOKEN
                }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()

                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertTrue("the selection must read a token", writesAtTokenRead.isNotEmpty())
                writesAtTokenRead.forEach { writes -> assertFalse("on before the read: $writes", true in writes) }
                assertTrue("the selection must register", writesAtUpsert.isNotEmpty())
                writesAtUpsert.forEach { writes -> assertFalse("on before registration: $writes", true in writes) }
                assertEquals(true, platform.autoInitWrites.last())
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.upsertedPushRegistrations.toSet())
            } finally {
                fixture.close()
            }
        }

    /** The SDK's first-token callback, which arrives before getToken() resolves, does not fail the selection. */
    @Test
    fun firstTokenCallbackDuringSelectionKeepsSelection() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            lateinit var fixture: NotificationBootstrapTestFixture
            fixture =
                fixture(platform, nativeEnabled = false) {
                    // Firebase saves a new token and calls onNewToken before completing the getToken() task.
                    fixture.appState.onPushTokenRotated(TOKEN)
                    TOKEN
                }
            try {
                fixture.bootstrap()

                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.upsertedPushRegistrations.toSet())
                assertEquals(true, platform.autoInitWrites.last())
            } finally {
                fixture.close()
            }
        }

    /**
     * A Push selection whose token read fails, as it would offline, never turns auto-init on, so no SDK
     * background sync is left to retry registration when the network returns.
     */
    @Test
    fun failedTokenReadNeverEnablesAutoInit() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform, nativeEnabled = false) { null }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()

                assertFalse(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                val writes = platform.autoInitWrites.toList()
                assertFalse("a failed selection must never turn auto-init on: $writes", true in writes)
                assertTrue(fixture.upsertedPushRegistrations.isEmpty())
            } finally {
                fixture.close()
            }
        }

    /** A first Push selection whose registration fails rolls back without ever turning auto-init on. */
    @Test
    fun failedRegistrationNeverEnablesAutoInit() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(platform, nativeEnabled = false, onUpsert = { error("registration failed") }) { TOKEN }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()

                assertFalse(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                val writes = platform.autoInitWrites.toList()
                assertFalse("a failed registration must never turn auto-init on: $writes", true in writes)
            } finally {
                fixture.close()
            }
        }

    /** A failed Push reselection for existing Push accounts keeps auto-init on and leaves a sync pending. */
    @Test
    fun failedReselectionKeepsAutoInitForExistingPushAccounts() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            var failUpserts = false
            var token = TOKEN
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = true,
                    onUpsert = { if (failUpserts) error("registration failed") },
                ) { token }
            try {
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                fixture.bootstrap()
                platform.autoInitWrites.clear()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                // A rotated token forces a fresh registration, which now fails.
                token = "rotated-token"
                failUpserts = true

                assertFalse(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertFalse("existing Push accounts must keep auto-init", false in platform.autoInitWrites)
                assertTrue("Push accounts left after it keep a sync pending", store.nativePushRegistrationSyncPending())
            } finally {
                failUpserts = false
                fixture.close()
            }
        }

    /** A stale `false` write that lands during the selection's token read cannot leave Push without auto-init. */
    @Test
    fun lateDisableDuringFcmSelectionIsOverwrittenAfterRegistration() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(platform, nativeEnabled = false) {
                    // Models a concurrent no-Push sync whose `false` lands while the selection reads its token.
                    platform.setFcmAutoInitEnabled(false)
                    TOKEN
                }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()

                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertEquals(listOf(false, true), platform.autoInitWrites.take(2))
                assertEquals(true, platform.autoInitWrites.last())
            } finally {
                fixture.close()
            }
        }

    /** Removing the last signed-in account drops the cached token and turns auto-init off. */
    @Test
    fun lastAccountRemovalTurnsAutoInitOff() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform, nativeEnabled = true) { TOKEN }
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.setToken(TOKEN)
                platform.autoInitWrites.clear()

                fixture.appState.notificationDelivery.forgetFcmTokenAfterLastAccount()

                assertEquals(listOf(false), platform.autoInitWrites)
                assertNull(store.lastToken())
            } finally {
                fixture.close()
            }
        }

    /** An account that already uses native push turns auto-init on during its next sync, before the read. */
    @Test
    fun nativePushSyncEnablesAutoInitBeforeTokenRead() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val writesAtTokenRead = CopyOnWriteArrayList<List<Boolean>>()
            val fixture =
                fixture(platform, nativeEnabled = true) {
                    writesAtTokenRead += platform.autoInitWrites.toList()
                    TOKEN
                }
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                platform.autoInitWrites.clear()
                writesAtTokenRead.clear()

                assertTrue(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })

                assertEquals(listOf(listOf(true)), writesAtTokenRead)
                assertEquals(listOf(true), platform.autoInitWrites)
                assertTrue(fixture.upsertedPushRegistrations.containsAll(listOf(ACCOUNT_A, ACCOUNT_B)))
            } finally {
                fixture.close()
            }
        }

    /** Leaving native push for every signed-in account turns auto-init off. */
    @Test
    fun localSelectionDisablesAutoInitForEveryAccount() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = CopyOnWriteArrayList<Unit>()
            val fixture =
                fixture(platform, nativeEnabled = true) {
                    tokenReads += Unit
                    TOKEN
                }
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                platform.autoInitWrites.clear()
                tokenReads.clear()
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                fixture.runWithMainLooperPumping { withTimeout(10_000L) { platform.awaitFirstStart() } }
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")

                assertTrue(fixture.runWithMainLooperPumping { result.await().also { acknowledgement.join() } })

                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertFalse("leaving native push must never enable auto-init", true in platform.autoInitWrites)
                assertEquals(false, platform.autoInitWrites.lastOrNull())
                assertTrue("leaving native push must not read a token", tokenReads.isEmpty())
            } finally {
                fixture.close()
            }
        }

    /** A device on the persistent connection syncs without enabling auto-init or reading a token. */
    @Test
    fun persistentOnlySyncNeverEnablesAutoInitOrReadsToken() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = CopyOnWriteArrayList<Unit>()
            val fixture =
                fixture(platform, nativeEnabled = false) {
                    tokenReads += Unit
                    TOKEN
                }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()

                assertTrue(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })

                val writes = platform.autoInitWrites.distinct()
                assertEquals("a sync with no Push account turns auto-init off", listOf(false), writes)
                assertTrue("persistent delivery must not read a token", tokenReads.isEmpty())
                assertTrue(fixture.upsertedPushRegistrations.isEmpty())
            } finally {
                fixture.close()
            }
        }

    /** A sync without the native-push capability turns auto-init off once no account uses Push. */
    @Test
    fun unavailableCapabilitySyncTurnsAutoInitOffWithoutPushAccounts() =
        assertUnavailableCapabilitySync(nativeEnabled = false) { writes ->
            assertEquals(listOf(false), writes.distinct())
        }

    /** While a Push account still waits for the persistent fallback, the sync leaves auto-init alone. */
    @Test
    fun unavailableCapabilitySyncKeepsAutoInitForPendingPushAccount() =
        assertUnavailableCapabilitySync(nativeEnabled = true) { writes ->
            assertTrue("a pending Push account must keep auto-init: $writes", writes.isEmpty())
        }

    /** Runs one sync with native push unavailable and checks its auto-init writes and that it read no token. */
    private fun assertUnavailableCapabilitySync(
        nativeEnabled: Boolean,
        assertWrites: (List<Boolean>) -> Unit,
    ) = runBlocking {
        val platform = RecordingNativePushFallbackPlatform(context)
        val tokenReads = CopyOnWriteArrayList<Unit>()
        val unavailable = NativePushCapability.GooglePlayServicesUnavailable
        // The fallback service is never acknowledged here, so a Push account stays on native push.
        val fixture =
            fixture(platform, nativeEnabled = nativeEnabled, capability = unavailable) {
                tokenReads += Unit
                TOKEN
            }
        try {
            fixture.bootstrap()
            platform.autoInitWrites.clear()

            fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }

            assertEquals(nativeEnabled, fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
            assertWrites(platform.autoInitWrites.toList())
            assertTrue(tokenReads.isEmpty())
        } finally {
            fixture.close()
        }
    }

    /** With notification permission revoked, a sync still turns auto-init off once no account uses Push. */
    @Test
    fun permissionLossSyncTurnsAutoInitOffWithoutPushAccounts() =
        assertPermissionLossSync(nativeEnabled = false) { writes ->
            assertEquals(listOf(false), writes.distinct())
        }

    /** With notification permission revoked, a Push account keeps auto-init for when permission returns. */
    @Test
    fun permissionLossSyncKeepsAutoInitForPushAccount() =
        assertPermissionLossSync(nativeEnabled = true) { writes ->
            assertTrue("a Push account must keep auto-init: $writes", writes.isEmpty())
        }

    /** Revokes the notification permission, runs one sync, and checks its auto-init writes and token reads. */
    private fun assertPermissionLossSync(
        nativeEnabled: Boolean,
        assertWrites: (List<Boolean>) -> Unit,
    ) = runBlocking {
        val platform = RecordingNativePushFallbackPlatform(context)
        val tokenReads = CopyOnWriteArrayList<Unit>()
        val fixture =
            fixture(platform, nativeEnabled = nativeEnabled) {
                tokenReads += Unit
                TOKEN
            }
        try {
            fixture.bootstrap()
            platform.autoInitWrites.clear()
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

            assertFalse(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })

            assertWrites(platform.autoInitWrites.toList())
            assertTrue(tokenReads.isEmpty())
        } finally {
            fixture.close()
        }
    }

    /** A sync cancelled right after it drains the last Push account's pending disable still turns auto-init off. */
    @Test
    fun cancelledPendingDisableDrainStillTurnsAutoInitOff() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val syncJob = AtomicReference<Job?>()
            val cancelOnDisable = AtomicBoolean(false)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    onSetNative = { ref, enabled ->
                        // The native disable commits, then the sync is cancelled before the drain returns.
                        if (!enabled && cancelOnDisable.get()) syncJob.get()?.cancel()
                        settings(ref, nativeEnabled = enabled)
                    },
                ) { TOKEN }
            try {
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                fixture.bootstrap()
                assertTrue(PushTokenStore.create(context).recordPendingDisable(ACCOUNT_B))
                platform.autoInitWrites.clear()
                cancelOnDisable.set(true)

                val job = launch { fixture.appState.syncNativePushRegistrationIfEnabled() }
                syncJob.set(job)
                fixture.runWithMainLooperPumping { job.join() }

                assertTrue("the sync must have been cancelled", job.isCancelled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertEquals(listOf(false), platform.autoInitWrites.distinct())
            } finally {
                cancelOnDisable.set(false)
                fixture.close()
            }
        }

    /** A settings read failure with no account known to need push neither reads a token nor flips auto-init. */
    @Test
    fun unreadableSettingsKeepAutoInitUntouched() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val tokenReads = CopyOnWriteArrayList<Unit>()
            var failReads = false
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    onNotificationSettings = { if (failReads) error("settings unavailable") else null },
                ) {
                    tokenReads += Unit
                    TOKEN
                }
            try {
                fixture.bootstrap()
                platform.autoInitWrites.clear()
                failReads = true

                assertFalse(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })

                assertTrue(platform.autoInitWrites.isEmpty())
                assertTrue(tokenReads.isEmpty())
            } finally {
                failReads = false
                fixture.close()
            }
        }

    /** Builds a two-account fixture with the given push capability and token reader. */
    private fun fixture(
        platform: RecordingNativePushFallbackPlatform,
        nativeEnabled: Boolean,
        onNotificationSettings: ((String) -> NotificationSettingsFfi?)? = null,
        capability: NativePushCapability = NativePushCapability.Available,
        onUpsert: (String) -> Unit = {},
        onSetNative: ((String, Boolean) -> NotificationSettingsFfi)? = null,
        fcmTokenReader: suspend () -> String?,
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
        initialNotificationSettings = settings(ACCOUNT_A, nativeEnabled),
        nativePushFallbackPlatform = platform,
        onUpsertPushRegistration = onUpsert,
        onSetNativePushEnabled = onSetNative,
        onNotificationSettings = onNotificationSettings,
        pushServerConfigProvider = { CONFIG },
        fcmTokenReader = fcmTokenReader,
        nativePushCapabilityResolver = { capability },
    )

    /** Builds a running local-signing account summary for the given ref. */
    private fun account(ref: String) = AccountSummaryFfi(ref, "$ref-id", true, false, false, true, false)

    /** Builds notification settings with rendering on and the given native-push flag. */
    private fun settings(
        ref: String,
        nativeEnabled: Boolean,
    ) = NotificationSettingsFfi(ref, "$ref-id", true, nativeEnabled)

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val TOKEN = "test-token"
        val CONFIG = PushServerConfig("0".repeat(64), null)
    }
}
