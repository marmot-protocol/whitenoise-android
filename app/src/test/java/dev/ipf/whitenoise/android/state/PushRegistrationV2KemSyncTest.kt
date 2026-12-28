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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Verifies v2 push registration forwarding, KEM fingerprint deduplication, rotation, and fail-closed handling. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PushRegistrationV2KemSyncTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Grants notification permission and starts with background connection disabled. */
    @Before
    fun prepareDelivery() {
        BackgroundConnectionPreferences.setEnabledDurably(context, false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Stops the foreground service started by any delivery-mode test. */
    @After
    fun stopTestService() {
        NotificationStreamForegroundService.stop(context)
    }

    /** Verifies builds without a KEM key call `upsertPushRegistrationV2(..., serverKemPk = null)` and deduplicate. */
    @Test
    fun syncRegistersWithNullKemAndDeduplicatesRepeatedSyncs() =
        runBlocking {
            val config = PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, rawServerKemPublicKeyHex = null)!!
            fixture(configProvider = { config }).use { fixture ->
                fixture.bootstrap()
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushKemPublicKeys.clear()

                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(listOf(ACCOUNT_A), fixture.upsertedPushRegistrations)
                assertEquals(1, fixture.upsertedPushKemPublicKeys.size)
                assertNull(fixture.upsertedPushKemPublicKeys.single())
                assertTrue(fixture.appState.notificationDelivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))

                // Repeated sync with identical token/config must be deduplicated.
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(1, fixture.upsertedPushRegistrations.size)
            }
        }

    /** Verifies KEM addition, normalization deduplication, rotation, and removal on the sync path. */
    @Test
    fun syncForwardsKemBytesDeduplicatesAndReRegistersOnAdditionRotationAndRemoval() =
        runBlocking {
            val kemAHex = "8f".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
            val kemBHex = "a3".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
            val kemABytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0x8f.toByte() }
            val kemBBytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0xa3.toByte() }

            val activeConfig =
                AtomicReference<PushServerConfig?>(
                    PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, rawServerKemPublicKeyHex = null),
                )
            fixture(configProvider = { activeConfig.get() }).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushKemPublicKeys.clear()

                // 1. Register without KEM key.
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(1, fixture.upsertedPushKemPublicKeys.size)
                assertNull(fixture.upsertedPushKemPublicKeys[0])

                // 2. Add KEM key A -> fingerprint changes and sync re-registers with A's bytes.
                activeConfig.set(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemAHex))
                assertFalse(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(2, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemABytes, fixture.upsertedPushKemPublicKeys[1])
                assertTrue(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))

                // 3. Equivalent uppercase/whitespace KEM key A normalizes to the same fingerprint (no redundant call).
                activeConfig.set(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, "  ${kemAHex.uppercase()}  "))
                assertTrue(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(2, fixture.upsertedPushKemPublicKeys.size)

                // 4. Rotate KEM key A -> B -> fingerprint changes and sync re-registers with B's bytes.
                activeConfig.set(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemBHex))
                assertFalse(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(3, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemBBytes, fixture.upsertedPushKemPublicKeys[2])
                assertTrue(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))

                // 5. Removing KEM key changes Android's fingerprint and forwards null to v2.
                //    (MDK intentionally retains an already-pinned KEM row when given None.)
                activeConfig.set(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, null))
                assertFalse(delivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(4, fixture.upsertedPushKemPublicKeys.size)
                assertNull(fixture.upsertedPushKemPublicKeys[3])
            }
        }

    /** Verifies the delivery-mode ownership path forwards KEM bytes, deduplicates, and re-registers on rotation. */
    @Test
    fun deliveryModeSelectionForwardsKemBytesAndReRegistersWhenKemChanges() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val kemAHex = "12".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
            val kemBHex = "34".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
            val kemABytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0x12.toByte() }
            val kemBBytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0x34.toByte() }
            val activeConfig =
                AtomicReference<PushServerConfig?>(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemAHex))

            fixture(
                initialNativePushEnabled = false,
                configProvider = { activeConfig.get() },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushKemPublicKeys.clear()

                val selectedA =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    }
                assertTrue(selectedA)
                assertEquals(listOf(ACCOUNT_A), fixture.upsertedPushRegistrations)
                assertEquals(1, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemABytes, fixture.upsertedPushKemPublicKeys[0])

                // Re-selecting FCM with the same KEM key hits the cached fingerprint.
                val selectedSame =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    }
                assertTrue(selectedSame)
                assertEquals(1, fixture.upsertedPushKemPublicKeys.size)

                // Rotating KEM key busts the fingerprint on the delivery-mode ownership path too.
                activeConfig.set(PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemBHex))
                val selectedB =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    }
                assertTrue(selectedB)
                assertEquals(2, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemBBytes, fixture.upsertedPushKemPublicKeys[1])
            }
        }

    /** Verifies a malformed KEM key produces a null config and skips registration instead of downgrading. */
    @Test
    fun malformedKemKeyFailsClosedAndSkipsRegistration() =
        runBlocking {
            val malformedConfig =
                PushServerConfig.fromRaw(
                    rawPubkey = VALID_PUBKEY,
                    rawRelayHint = RELAY_HINT,
                    rawServerKemPublicKeyHex = "deadbeef",
                )
            assertNull(malformedConfig)

            fixture(
                configProvider = { malformedConfig },
                capabilityResolver = { config ->
                    if (config == null) {
                        NativePushCapability.MissingPushServerConfiguration
                    } else {
                        NativePushCapability.Available
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushKemPublicKeys.clear()

                fixture.appState.syncNativePushRegistrationIfEnabled()
                assertTrue(fixture.upsertedPushRegistrations.isEmpty())
                assertTrue(fixture.upsertedPushKemPublicKeys.isEmpty())
            }
        }

    /** Verifies a rejected v2 upsert neither caches a fingerprint nor retries with a null KEM key. */
    @Test
    fun failedV2UpsertDoesNotCacheFingerprintOrFallBackToNullKem() =
        runBlocking {
            val kemHex = "9a".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
            val kemBytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0x9a.toByte() }
            val config = PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemHex)!!
            val rejectUpsert = AtomicBoolean(true)

            fixture(
                configProvider = { config },
                onUpsert = {
                    if (rejectUpsert.get()) {
                        throw IOException("marmot-push-v2 server KEM public key is invalid")
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushKemPublicKeys.clear()

                assertFalse(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(1, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemBytes, fixture.upsertedPushKemPublicKeys[0])
                assertFalse(fixture.appState.notificationDelivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
                assertFalse(fixture.appState.notificationDelivery.hasConfirmedNativePushRegistration(ACCOUNT_A))

                // Once the rejection clears, retry registers cleanly with the same KEM key.
                rejectUpsert.set(false)
                assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                assertEquals(2, fixture.upsertedPushKemPublicKeys.size)
                assertArrayEquals(kemBytes, fixture.upsertedPushKemPublicKeys[1])
                assertTrue(fixture.appState.notificationDelivery.isAlreadySyncedForCurrentToken(FCM_TOKEN))
            }
        }

    /** Verifies `PushFingerprint.toString()` redacts the raw token and excludes raw KEM hex. */
    @Test
    fun pushFingerprintToStringRedactsTokenAndExcludesRawKemHex() {
        val kemHex = "cd".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
        val config = PushServerConfig.fromRaw(VALID_PUBKEY, RELAY_HINT, kemHex)!!
        val secretToken = "fcm-super-secret-device-token-12345"
        val rendered = fcmPushFingerprint(secretToken, config).toString()

        assertFalse(rendered.contains(secretToken))
        assertFalse(rendered.contains(kemHex))
        assertTrue(rendered.contains("tokenLength=${secretToken.length}"))
        assertTrue(rendered.contains(config.serverKemPublicKeyDigestHex!!))
    }

    /** Builds a single-account notification bootstrap fixture wired to [configProvider]. */
    private fun fixture(
        initialNativePushEnabled: Boolean = true,
        configProvider: () -> PushServerConfig?,
        capabilityResolver: (PushServerConfig?) -> NativePushCapability = { NativePushCapability.Available },
        onUpsert: ((String) -> Unit)? = null,
    ): NotificationBootstrapTestFixture =
        NotificationBootstrapTestFixture(
            context = context,
            accounts = listOf(AccountSummaryFfi(ACCOUNT_A, "id-a", true, false, false, true, false)),
            initialNotificationSettings =
                NotificationSettingsFfi(
                    accountRef = ACCOUNT_A,
                    accountIdHex = "id-a",
                    localNotificationsEnabled = true,
                    nativePushEnabled = initialNativePushEnabled,
                ),
            emitStartupNotification = false,
            nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
            pushServerConfigProvider = configProvider,
            fcmTokenReader = { FCM_TOKEN },
            nativePushCapabilityResolver = capabilityResolver,
            onUpsertPushRegistration = onUpsert,
        )

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val FCM_TOKEN = "fcm-token-v2"
        const val VALID_PUBKEY = "73a4996bd18de19f6ac5f6ad42f5f2671eba6e5b739ea9695f07b00b0693fc04"
        const val RELAY_HINT = "wss://relay.eu.whitenoise.chat"
    }
}
