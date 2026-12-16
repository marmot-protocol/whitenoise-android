package dev.ipf.whitenoise.android.state

import android.content.Context
import android.provider.Settings
import java.io.IOException
import java.security.GeneralSecurityException

/** Keystore-backed process-restart state for the optional app-open lock (#406). */
internal object AppLockPreferences {
    private const val SECURE_FILE = "whitenoise.app_lock.keystore"
    private const val LEGACY_SECURE_FILE = "whitenoise.app_lock.secure"
    private const val KEY_ALIAS = "whitenoise.app_lock.aes_gcm.v1"
    internal const val LAST_UNLOCKED_AT_KEY = "last_unlocked_at_millis"
    internal const val LAST_UNLOCKED_ELAPSED_REALTIME_KEY = "last_unlocked_at_elapsed_realtime_millis"
    internal const val LAST_UNLOCKED_BOOT_COUNT_KEY = "last_unlocked_at_boot_count"

    @Volatile
    private var cachedStore: KeystoreSecureStore? = null
    private val cacheLock = Any()

    fun readUnlockBaseline(context: Context): AppLockBaseline {
        val bootCount = currentAppLockBootCount(context)
        return readUnlockBaseline(context, null, bootCount)
    }

    /** The persisted baseline is returned only when verified against the current boot. */
    internal fun readUnlockBaseline(
        context: Context,
        secureStore: KeystoreSecureStore?,
        bootCount: Int?,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ): AppLockBaseline =
        withRetryRecovery(context, secureStore, legacyReader) { it.readAll().toAppLockBaseline(bootCount) }
            ?: AppLockBaseline.Expired

    fun writeUnlockBaseline(
        context: Context,
        baseline: AppLockBaseline,
    ) = writeUnlockBaseline(context, baseline, secureStore = null, bootCount = currentAppLockBootCount(context))

    internal fun writeUnlockBaseline(
        context: Context,
        baseline: AppLockBaseline,
        secureStore: KeystoreSecureStore?,
        bootCount: Int?,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ) {
        val elapsedRealtime = baseline.elapsedRealtimeMillis?.takeIf { it >= 0L && bootCount != null }
        val wallMillis = baseline.wallMillis.takeIf { elapsedRealtime != null }?.coerceAtLeast(0L)
        val values =
            mapOf(
                LAST_UNLOCKED_AT_KEY to wallMillis?.toString(),
                LAST_UNLOCKED_ELAPSED_REALTIME_KEY to elapsedRealtime?.toString(),
                LAST_UNLOCKED_BOOT_COUNT_KEY to bootCount?.takeIf { elapsedRealtime != null }?.toString(),
            )
        withRetryRecovery(context, secureStore, legacyReader) { it.writeAll(values) }
    }

    private inline fun <T> withRetryRecovery(
        context: Context,
        secureStore: KeystoreSecureStore?,
        noinline legacyReader: (Context, String) -> Map<String, String>?,
        action: (KeystoreSecureStore) -> T,
    ): T? {
        repeat(2) {
            runCatching {
                return action(resolvedStore(context.applicationContext, secureStore, legacyReader))
            }.onFailure {
                if (secureStore != null) runCatching { secureStore.clear() } else recover()
            }
        }
        return null
    }

    private fun resolvedStore(
        context: Context,
        secureStore: KeystoreSecureStore?,
        legacyReader: (Context, String) -> Map<String, String>?,
    ): KeystoreSecureStore =
        if (secureStore != null) {
            importLegacyStore(context, secureStore, legacyReader)
            secureStore
        } else {
            cachedStore ?: synchronized(cacheLock) {
                cachedStore ?: KeystoreSecureStore(context, SECURE_FILE, AndroidKeystoreSecretKeyProvider(KEY_ALIAS))
                    .also {
                        importLegacyStore(context, it, legacyReader)
                        cachedStore = it
                    }
            }
        }

    private fun recover() {
        runCatching { cachedStore?.clear() }
        cachedStore = null
    }

    private fun importLegacyStore(
        context: Context,
        target: KeystoreSecureStore,
        legacyReader: (Context, String) -> Map<String, String>?,
    ) {
        val imported =
            try {
                legacyReader(context, LEGACY_SECURE_FILE)?.get(LAST_UNLOCKED_AT_KEY)
            } catch (_: GeneralSecurityException) {
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
                null
            } catch (_: IOException) {
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
                null
            } ?: return
        val stored =
            try {
                target.readAll()
            } catch (_: GeneralSecurityException) {
                return
            }
        val migrated =
            stored.containsKey(LAST_UNLOCKED_AT_KEY) ||
                try {
                    target.putAllDurably(mapOf(LAST_UNLOCKED_AT_KEY to imported))
                } catch (_: GeneralSecurityException) {
                    false
                }
        if (migrated) context.deleteSharedPreferences(LEGACY_SECURE_FILE)
    }
}

private fun currentAppLockBootCount(context: Context): Int? =
    runCatching {
        Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrNull()?.takeIf { it >= 0 }

private fun Map<String, String>.toAppLockBaseline(currentBootCount: Int?): AppLockBaseline {
    val storedBootCount = get(AppLockPreferences.LAST_UNLOCKED_BOOT_COUNT_KEY)?.toIntOrNull()
    val elapsedRealtime =
        get(AppLockPreferences.LAST_UNLOCKED_ELAPSED_REALTIME_KEY)?.toLongOrNull()?.takeIf { it >= 0L }
    val wallMillis = get(AppLockPreferences.LAST_UNLOCKED_AT_KEY)?.toLongOrNull()?.takeIf { it >= 0L }
    val sameBoot = currentBootCount != null && storedBootCount == currentBootCount
    if (!sameBoot || elapsedRealtime == null || wallMillis == null) return AppLockBaseline.Expired
    return AppLockBaseline(
        wallMillis = wallMillis,
        elapsedRealtimeMillis = elapsedRealtime,
    )
}
