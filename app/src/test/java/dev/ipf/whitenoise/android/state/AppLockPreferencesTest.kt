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

        assertEquals(
            9_876L,
            read(testStore(), legacyReader),
        )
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

    /** After a reboot the stored elapsedRealtime is meaningless; only the wall clock remains. */
    @Test
    fun monotonicBaselineIsDroppedAfterAReboot() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_000L, 456_789L), store, BOOT)

        assertEquals(AppLockBaseline(1_000L, null), AppLockPreferences.readUnlockBaseline(context, store, BOOT + 1))
        assertEquals(AppLockBaseline(1_000L, null), AppLockPreferences.readUnlockBaseline(context, store, null))
    }

    /** Without a boot count the monotonic value cannot be tied to a boot, so none is kept. */
    @Test
    fun unknownBootCountDropsAnEarlierMonotonicBaseline() {
        val store = testStore()
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(1_000L, 456_789L), store, BOOT)
        AppLockPreferences.writeUnlockBaseline(context, AppLockBaseline(2_000L, 9L), store, null)

        assertEquals(mapOf(LAST_UNLOCKED_AT_KEY to "2000"), store.readAll())
        assertEquals(AppLockBaseline(2_000L, null), AppLockPreferences.readUnlockBaseline(context, store, BOOT))
    }

    /** Data written before the monotonic keys existed keeps the wall-clock-only behavior. */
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
