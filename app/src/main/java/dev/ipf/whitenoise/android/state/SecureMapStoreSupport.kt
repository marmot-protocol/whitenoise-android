package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import org.json.JSONArray
import java.security.GeneralSecurityException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Holds a Keystore-backed key provider with a Robolectric test override hook. */
internal class SecureStoreKeyProviderHolder(
    private val alias: String,
) {
    @Volatile
    var current: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(alias)
        private set

    fun install(provider: SecureStoreKeyProvider?) {
        current = provider ?: AndroidKeystoreSecretKeyProvider(alias)
    }
}

internal fun newSingleThreadDaemonExecutor(threadName: String): ExecutorService =
    Executors.newSingleThreadExecutor { task -> Thread(task, threadName).apply { isDaemon = true } }

internal fun runOnExecutor(
    executor: ExecutorService,
    block: () -> Unit,
) {
    try {
        executor.submit(block).get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }
}

internal fun drainExecutor(executor: ExecutorService) {
    runCatching { executor.submit {}.get() }
}

internal fun encodeJsonStringSet(
    values: Set<String>,
    sorted: Boolean = false,
): String? = if (values.isEmpty()) null else JSONArray(if (sorted) values.sorted() else values.toList()).toString()

internal fun decodeJsonStringSet(
    raw: String?,
    normalize: (String) -> String? = { it.takeIf(String::isNotEmpty) },
): Set<String> {
    if (raw.isNullOrEmpty()) return emptySet()
    return runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { normalize(array.optString(it)) }.toSet()
    }.getOrDefault(emptySet())
}

internal fun applySecureMapChanges(
    current: Map<String, String>,
    changes: Map<String, String?>,
): Map<String, String> =
    changes.entries.fold(current) { merged, (key, value) ->
        if (value == null) merged - key else merged + (key to value)
    }

/** Persists via [persist] and synchronously removes [legacyKey], throwing when an error message is provided. */
@Suppress("ReturnCount")
internal fun SharedPreferences.persistAndRetireLegacyKey(
    legacyKey: String,
    errorMessage: String? = null,
    legacyErrorMessage: String? = errorMessage,
    persist: () -> Boolean,
): Boolean {
    if (!persist()) {
        errorMessage?.let { throw IllegalStateException(it) }
        return false
    }
    if (contains(legacyKey)) {
        val removed =
            if (legacyErrorMessage == null) {
                runCatching { edit().remove(legacyKey).commit() }.getOrDefault(false)
            } else {
                edit().remove(legacyKey).commit()
            }
        if (!removed) {
            legacyErrorMessage?.let { throw IllegalStateException(it) }
            return false
        }
    }
    return true
}

internal data class SecureStoreRemovalPolicy(
    val legacyPreferences: SharedPreferences?,
    val legacyKeyFilter: (String) -> Boolean = { true },
    val clearWhenEmpty: Boolean = false,
    val failureMessage: String? = null,
    val legacyFailureMessage: String? = failureMessage,
    val allowUnreadable: Boolean = false,
)

/** Durably removes matching keys from legacy plaintext preferences first, then [secureStore]. */
@Suppress("ReturnCount")
internal fun removeMatchingSecureAndLegacy(
    secureStore: KeystoreSecureStore,
    policy: SecureStoreRemovalPolicy,
    migrateLegacy: () -> Unit,
    predicate: (String) -> Boolean,
): Pair<Boolean, Boolean> {
    val legacyResult = removeMatchingLegacyKeys(policy, predicate) ?: return false to false
    val current =
        readSecureEntriesForRemoval(secureStore, policy, migrateLegacy)
            ?: return legacyResult to policy.allowUnreadable
    val kept = current.filterKeys { !predicate(it) }
    if (kept.size == current.size) return legacyResult to true
    return if (commitSecureReplacement(secureStore, policy, kept)) true to true else legacyResult to false
}

private fun removeMatchingLegacyKeys(
    policy: SecureStoreRemovalPolicy,
    predicate: (String) -> Boolean,
): Boolean? {
    val legacy = policy.legacyPreferences
    val legacyKeys =
        legacy
            ?.all
            ?.keys
            ?.filter { policy.legacyKeyFilter(it) && predicate(it) }
            .orEmpty()
    return if (legacy == null || legacyKeys.isEmpty()) {
        false
    } else {
        val edit = legacy.edit()
        legacyKeys.forEach(edit::remove)
        if (edit.commit()) {
            true
        } else {
            policy.legacyFailureMessage?.let { throw IllegalStateException(it) }
            null
        }
    }
}

private fun readSecureEntriesForRemoval(
    secureStore: KeystoreSecureStore,
    policy: SecureStoreRemovalPolicy,
    migrateLegacy: () -> Unit,
): Map<String, String>? =
    try {
        migrateLegacy()
        secureStore.readAll()
    } catch (failure: GeneralSecurityException) {
        policy.failureMessage?.let { throw IllegalStateException(it, failure) }
        null
    }

private fun commitSecureReplacement(
    secureStore: KeystoreSecureStore,
    policy: SecureStoreRemovalPolicy,
    kept: Map<String, String>,
): Boolean {
    val committed =
        try {
            if (policy.clearWhenEmpty && kept.isEmpty()) {
                secureStore.clearDurably()
            } else {
                secureStore.replaceAllDurably(kept)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    if (!committed) policy.failureMessage?.let { throw IllegalStateException(it) }
    return committed
}
