package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppLockPreferencesTest {
    private lateinit var context: Context
    private lateinit var key: SecretKey

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteSharedPreferences(SECURE_FILE)
        context.deleteSharedPreferences(LEGACY_SECURE_FILE)
        legacyPrefsFile().delete()
        key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    @Test
    fun readReturnsZeroWhenNeverWritten() {
        assertEquals(0L, read(testStore()))
    }

    @Test
    fun writeLastUnlockedAtMillisRoundTrips() {
        val store = testStore()
        write(store, 1_700_000_123L)
        assertEquals(1_700_000_123L, read(store))
    }

    @Test
    fun readReturnsZeroAfterStoreCorruption() {
        val store = testStore()
        write(store, 42L)
        context
            .getSharedPreferences(SECURE_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString("payload", "not-base64")
            .commit()
        assertEquals(0L, read(store))
    }

    @Test
    fun legacySecureTimestampImportsIntoKeystoreStore() {
        context
            .getSharedPreferences(LEGACY_SECURE_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString("marker", "1")
            .commit()
        val legacyReader: (Context, String) -> Map<String, String>? = { ctx, _ ->
            ctx
                .getSharedPreferences("legacy-import", Context.MODE_PRIVATE)
                .apply {
                    edit().putLong(LAST_UNLOCKED_AT_KEY, 9_876L).commit()
                }.all
                .mapValues { (_, value) -> value.toString() }
        }
        val store = testStore()
        assertEquals(0L, read(store, legacyReader))
        assertEquals("9876", store.readAll()[LAST_UNLOCKED_AT_KEY])
        assertFalse(legacyPrefsFile().exists())
    }

    @Test
    fun unreadableLegacyFileIsDroppedWithoutBlockingUnlockReads() {
        context
            .getSharedPreferences(LEGACY_SECURE_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString("marker", "1")
            .commit()
        val legacyReader: (Context, String) -> Map<String, String>? = { _, _ ->
            throw java.security.GeneralSecurityException("corrupt legacy payload")
        }
        val store = testStore()
        write(store, 55L, legacyReader)
        assertEquals(55L, read(store, legacyReader))
        assertFalse(legacyPrefsFile().exists())
    }

    /** A failed encryption attempt must remain recoverable by later writes and a fresh reader. */
    @Test
    fun failedKeyAccessDoesNotPreventALaterTimestampWriteOrFreshStoreRead() {
        var unavailable = true
        val store =
            KeystoreSecureStore(
                context = context,
                fileName = SECURE_FILE,
                keyProvider =
                    object : SecureStoreKeyProvider {
                        override fun secretKey(): SecretKey {
                            if (unavailable) throw java.security.GeneralSecurityException("unavailable")
                            return key
                        }
                    },
            )
        write(store, 100L)
        assertEquals(0L, read(store))
        unavailable = false
        write(store, 200L)
        assertEquals(200L, read(testStore()))
    }

    @Test
    fun monotonicBaselineRoundTripsWithinTheSameBoot() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_700_000_123L, 456_789L), store, BOOT)
        assertEquals(
            AppLockBaseline(1_700_000_123L, 456_789L),
            AppLockPreferences.readUnlockBaseline(context, testStore(), BOOT),
        )
    }

    /** After a reboot or unreadable boot count, the entire baseline expires immediately. */
    @Test
    fun unlockBaselineExpiresImmediatelyAfterRebootOrUnreadableBootCount() {
        val store = testStore()
        val wallAtUnlock = 1_700_000_000_000L
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(wallAtUnlock, 456_789L), store, BOOT)
        val afterReboot = AppLockPreferences.readUnlockBaseline(context, store, BOOT + 1)
        val withUnreadableBoot = AppLockPreferences.readUnlockBaseline(context, store, null)
        assertEquals(AppLockBaseline.Expired, afterReboot)
        assertEquals(AppLockBaseline.Expired, withUnreadableBoot)

        for (delay in listOf(AppLockDelay.FiveMinutes, AppLockDelay.FifteenMinutes)) {
            // Even 10 seconds after unlock on the wall clock, reboot expires the grace window.
            assertEquals(
                true,
                shouldShowAppLock(
                    requireUnlock = true,
                    credentialAvailable = true,
                    lastUnlockedAtMillis = afterReboot.wallMillis,
                    nowMillis = wallAtUnlock + 10_000L,
                    delay = delay,
                    lastUnlockedAtElapsedRealtime = afterReboot.elapsedRealtimeMillis,
                    nowElapsedRealtime = 10_000L,
                ),
            )
            // Wall-clock rollback across reboot (even to Unix epoch) cannot bypass the lock.
            assertEquals(
                true,
                shouldShowAppLock(
                    requireUnlock = true,
                    credentialAvailable = true,
                    lastUnlockedAtMillis = afterReboot.wallMillis,
                    nowMillis = 1_000L,
                    delay = delay,
                    lastUnlockedAtElapsedRealtime = afterReboot.elapsedRealtimeMillis,
                    nowElapsedRealtime = 10_000L,
                ),
            )
        }
    }

    /** Without a boot count the baseline cannot be tied to a boot, so stored keys are cleared and expired. */
    @Test
    fun unknownBootCountClearsAndExpiresAnEarlierBaseline() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_000L, 456_789L), store, BOOT)
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(2_000L, 9L), store, null)
        assertEquals(emptyMap<String, String>(), store.readAll())
        assertEquals(AppLockBaseline.Expired, AppLockPreferences.readUnlockBaseline(context, store, BOOT))
    }

    /** Wall-only data without a verified boot count fails closed instead of granting an unverified grace window. */
    @Test
    fun wallOnlyDataWithoutBootCountExpiresImmediately() {
        val store = testStore()
        store.write(LAST_UNLOCKED_AT_KEY, "3000")
        assertEquals(AppLockBaseline.Expired, AppLockPreferences.readUnlockBaseline(context, store, BOOT))
    }

    /** Negative persisted wall or monotonic timestamps are rejected and expire immediately. */
    @Test
    fun negativePersistedTimestampsExpireImmediately() {
        val store = testStore()
        store.writeAll(
            mapOf(
                LAST_UNLOCKED_AT_KEY to "5000",
                AppLockPreferences.LAST_UNLOCKED_ELAPSED_REALTIME_KEY to "-1",
                AppLockPreferences.LAST_UNLOCKED_BOOT_COUNT_KEY to BOOT.toString(),
            ),
        )
        assertEquals(AppLockBaseline.Expired, AppLockPreferences.readUnlockBaseline(context, store, BOOT))

        store.writeAll(
            mapOf(
                LAST_UNLOCKED_AT_KEY to "-5",
                AppLockPreferences.LAST_UNLOCKED_ELAPSED_REALTIME_KEY to "100",
                AppLockPreferences.LAST_UNLOCKED_BOOT_COUNT_KEY to BOOT.toString(),
            ),
        )
        assertEquals(AppLockBaseline.Expired, AppLockPreferences.readUnlockBaseline(context, store, BOOT))

        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(5_000L, -10L), store, BOOT)
        assertEquals(emptyMap<String, String>(), store.readAll())
        assertEquals(AppLockBaseline.Expired, AppLockPreferences.readUnlockBaseline(context, store, BOOT))
    }

    private fun read(
        store: KeystoreSecureStore,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ): Long = AppLockPreferences.readUnlockBaseline(context, store, BOOT, legacyReader).wallMillis

    private fun write(
        store: KeystoreSecureStore,
        wallMillis: Long,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ) = AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(wallMillis, 1L), store, BOOT, legacyReader)

    private fun testStore(): KeystoreSecureStore =
        KeystoreSecureStore(
            context = context,
            fileName = SECURE_FILE,
            keyProvider =
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey = key
                },
        )

    private fun legacyPrefsFile(): File =
        File(
            File(context.applicationInfo.dataDir, "shared_prefs"),
            "$LEGACY_SECURE_FILE.xml",
        )

    private companion object {
        const val SECURE_FILE = "whitenoise.app_lock.keystore"
        const val LEGACY_SECURE_FILE = "whitenoise.app_lock.secure"
        const val LAST_UNLOCKED_AT_KEY = "last_unlocked_at_millis"
        const val BOOT = 7
    }
}
