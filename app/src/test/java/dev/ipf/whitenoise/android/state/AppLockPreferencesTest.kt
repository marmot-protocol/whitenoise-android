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
import java.security.GeneralSecurityException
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
        key = testAesKey()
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
            .privatePrefs(SECURE_FILE)
            .edit()
            .putString("payload", "not-base64")
            .commit()
        assertEquals(0L, read(store))
    }

    @Test
    fun legacySecureTimestampImportsIntoKeystoreStore() {
        context
            .privatePrefs(LEGACY_SECURE_FILE)
            .edit()
            .putString("marker", "1")
            .commit()
        val legacyReader: (Context, String) -> Map<String, String>? = { ctx, _ ->
            ctx
                .privatePrefs("legacy-import")
                .apply { edit().putLong(LAST_UNLOCKED_AT_KEY, 9_876L).commit() }
                .all
                .mapValues { (_, value) -> value.toString() }
        }
        assertEquals(9_876L, read(testStore(), legacyReader))
        assertFalse(legacyPrefsFile().exists())
    }

    @Test
    fun unreadableLegacyFileIsDroppedWithoutBlockingUnlockReads() {
        context
            .privatePrefs(LEGACY_SECURE_FILE)
            .edit()
            .putString("marker", "1")
            .commit()
        val legacyReader: (Context, String) -> Map<String, String>? = { _, _ ->
            throw GeneralSecurityException("corrupt legacy payload")
        }
        val store = testStore()
        write(store, 55L, legacyReader)
        assertEquals(55L, read(store, legacyReader))
        assertFalse(legacyPrefsFile().exists())
    }

    @Test
    fun failedKeyAccessDoesNotPreventALaterTimestampWriteOrFreshStoreRead() {
        var unavailable = true
        val store =
            KeystoreSecureStore(
                context = context,
                fileName = SECURE_FILE,
                keyProvider =
                    dynamicKeyProvider {
                        if (unavailable) throw GeneralSecurityException("unavailable")
                        key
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

    @Test
    fun monotonicBaselineIsDroppedAfterAReboot() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_000L, 456_789L), store, BOOT)
        assertEquals(AppLockBaseline(1_000L, null), AppLockPreferences.readUnlockBaseline(context, store, BOOT + 1))
        assertEquals(AppLockBaseline(1_000L, null), AppLockPreferences.readUnlockBaseline(context, store, null))
    }

    @Test
    fun unknownBootCountDropsAnEarlierMonotonicBaseline() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_000L, 456_789L), store, BOOT)
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(2_000L, 9L), store, null)
        assertEquals(mapOf(LAST_UNLOCKED_AT_KEY to "2000"), store.readAll())
        assertEquals(AppLockBaseline(2_000L, null), AppLockPreferences.readUnlockBaseline(context, store, BOOT))
    }

    @Test
    fun wallOnlyDataFromOlderVersionsReadsWithoutAMonotonicBaseline() {
        val store = testStore()
        store.write(LAST_UNLOCKED_AT_KEY, "3000")
        assertEquals(AppLockBaseline(3_000L, null), AppLockPreferences.readUnlockBaseline(context, store, BOOT))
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

    private fun testStore() = KeystoreSecureStore(context, SECURE_FILE, fixedKeyProvider(key))

    private fun legacyPrefsFile(): File {
        val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        return File(dir, "$LEGACY_SECURE_FILE.xml")
    }

    private companion object {
        const val SECURE_FILE = "whitenoise.app_lock.keystore"
        const val LEGACY_SECURE_FILE = "whitenoise.app_lock.secure"
        const val LAST_UNLOCKED_AT_KEY = "last_unlocked_at_millis"
        const val BOOT = 7
    }
}
