package dev.ipf.whitenoise.android.state

import android.content.Context
import android.provider.Settings
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Secure process-restart state for the optional app-open lock (#406).
 *
 * The values are only timestamps, but they control whether chat content is shown
 * before an OS credential challenge, so it stays in a Keystore-backed store
 * rather than the plain app prefs.
 */
internal object AppLockPreferences {
    private const val SECURE_FILE = "whitenoise.app_lock.keystore"
    private const val LEGACY_SECURE_FILE = "whitenoise.app_lock.secure"
    private const val KEY_ALIAS = "whitenoise.app_lock.aes_gcm.v1"
    internal const val LAST_UNLOCKED_AT_KEY = "last_unlocked_at_millis"

    // Boot-relative copy of the same event, so a wall-clock change cannot extend the grace period
    // after process death. Valid only while the boot count still matches.
    internal const val LAST_UNLOCKED_ELAPSED_REALTIME_KEY = "last_unlocked_at_elapsed_realtime_millis"
    internal const val LAST_UNLOCKED_BOOT_COUNT_KEY = "last_unlocked_at_boot_count"

    // One instance for the process: every open pays a Keystore access plus a
    // synchronous prefs-file read. Reads and the ordered unlock/background
    // timestamp writer run off-main; reusing the store avoids repeated initialization.
    @Volatile
    private var cachedStore: KeystoreSecureStore? = null
    private val cacheLock = Any()

    fun readUnlockBaseline(context: Context): AppLockBaseline {
        val bootCount = currentAppLockBootCount(context)
        return readUnlockBaseline(context, secureStore = null, bootCount = bootCount)
    }

    /** The monotonic baseline is returned only when it was written during the current boot. */
    internal fun readUnlockBaseline(
        context: Context,
        secureStore: KeystoreSecureStore?,
        bootCount: Int?,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ): AppLockBaseline {
        // One immediate retry after invalidating the cache: a Keystore entry
        // invalidated mid-process recreates through the corruption-recovery
        // path right away instead of failing every call until the next one.
        repeat(2) {
            runCatching {
                return resolvedStore(context.applicationContext, secureStore, legacyReader)
                    .readAll()
                    .toAppLockBaseline(bootCount)
            }.onFailure {
                if (secureStore != null) {
                    runCatching { secureStore.clear() }
                } else {
                    recover()
                }
            }
        }
        return AppLockBaseline(wallMillis = 0L, elapsedRealtimeMillis = null)
    }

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
        // A monotonic reading is only meaningful together with the boot it belongs to.
        val elapsedRealtime = baseline.elapsedRealtimeMillis?.takeIf { bootCount != null }
        val values =
            mapOf(
                LAST_UNLOCKED_AT_KEY to baseline.wallMillis.coerceAtLeast(0L).toString(),
                LAST_UNLOCKED_ELAPSED_REALTIME_KEY to elapsedRealtime?.toString(),
                LAST_UNLOCKED_BOOT_COUNT_KEY to bootCount?.takeIf { elapsedRealtime != null }?.toString(),
            )
        repeat(2) {
            runCatching {
                resolvedStore(context.applicationContext, secureStore, legacyReader).writeAll(values)
                return
            }.onFailure {
                if (secureStore != null) {
                    runCatching { secureStore.clear() }
                } else {
                    recover()
                }
            }
        }
    }

    private fun resolvedStore(
        context: Context,
        secureStore: KeystoreSecureStore?,
        legacyReader: (Context, String) -> Map<String, String>?,
    ): KeystoreSecureStore {
        if (secureStore != null) {
            importLegacyStore(context, secureStore, legacyReader)
            return secureStore
        }
        return store(context, legacyReader)
    }

    private fun store(
        context: Context,
        legacyReader: (Context, String) -> Map<String, String>? = LegacySecurePreferences::read,
    ): KeystoreSecureStore {
        cachedStore?.let { return it }
        return synchronized(cacheLock) {
            cachedStore ?: create(context).also {
                importLegacyStore(context, it, legacyReader)
                cachedStore = it
            }
        }
    }

    // A failed read/write means the keyset or the payload is unusable. The
    // stored value is a disposable timestamp, so clearing it is safe: the next
    // launch simply asks for a credential challenge once.
    private fun recover() {
        runCatching { cachedStore?.clear() }
        cachedStore = null
    }

    private fun create(context: Context): KeystoreSecureStore =
        KeystoreSecureStore(
            context = context,
            fileName = SECURE_FILE,
            keyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS),
        )

    /**
     * One-way import from the retired `androidx.security-crypto` file, so an
     * existing install is not challenged for credentials again purely because
     * the storage backend changed. The legacy file is deleted afterwards; a
     * failure to read it is not worth surfacing for a timestamp.
     */
    private fun importLegacyStore(
        context: Context,
        target: KeystoreSecureStore,
        legacyReader: (Context, String) -> Map<String, String>?,
    ) {
        val imported =
            try {
                legacyReader(context, LEGACY_SECURE_FILE)?.get(LAST_UNLOCKED_AT_KEY)
            } catch (error: GeneralSecurityException) {
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
                null
            } catch (error: IOException) {
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
                null
            }
        val stored =
            if (imported == null) {
                null
            } else {
                try {
                    target.readAll()
                } catch (error: GeneralSecurityException) {
                    null
                }
            }
        when {
            imported == null -> Unit
            // Unreadable new store: retry on a later open rather than dropping
            // the only copy of the timestamp.
            stored == null -> Unit
            // A value already here wins; re-importing would overwrite a fresher
            // unlock with the stale legacy one on every recovery.
            stored.containsKey(LAST_UNLOCKED_AT_KEY) ->
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
            persistImported(target, imported) ->
                context.deleteSharedPreferences(LEGACY_SECURE_FILE)
            else -> Unit
        }
    }

    private fun persistImported(
        target: KeystoreSecureStore,
        value: String,
    ): Boolean =
        try {
            target.putAllDurably(mapOf(LAST_UNLOCKED_AT_KEY to value))
        } catch (error: GeneralSecurityException) {
            false
        }
}

/** `Settings.Global.BOOT_COUNT`, or null when the platform does not expose it. */
private fun currentAppLockBootCount(context: Context): Int? =
    runCatching {
        Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrNull()?.takeIf { it >= 0 }

private fun Map<String, String>.toAppLockBaseline(currentBootCount: Int?): AppLockBaseline {
    val storedBootCount = get(AppLockPreferences.LAST_UNLOCKED_BOOT_COUNT_KEY)?.toIntOrNull()
    val sameBoot = currentBootCount != null && storedBootCount == currentBootCount
    val elapsedRealtime = get(AppLockPreferences.LAST_UNLOCKED_ELAPSED_REALTIME_KEY)?.toLongOrNull()
    return AppLockBaseline(
        wallMillis = get(AppLockPreferences.LAST_UNLOCKED_AT_KEY)?.toLongOrNull() ?: 0L,
        elapsedRealtimeMillis = elapsedRealtime.takeIf { sameBoot },
    )
}
