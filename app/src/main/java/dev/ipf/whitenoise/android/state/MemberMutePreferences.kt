package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.GeneralSecurityException
import java.util.concurrent.Future

/**
 * Android-owned silence for one member's messages inside one group (#2782).
 * Persisted encrypted at rest via [KeystoreSecureStore] with one-way migration from legacy plaintext preferences;
 * Keystore operations and synchronous commits run on a serialized background executor.
 */
@Suppress("TooManyFunctions")
class MemberMutePreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    deferLoad: Boolean = false,
) {
    private val secureStore: KeystoreSecureStore = createSecureStore(context.applicationContext, preferences)
    private val mutationLock = Any()
    private val mutedMemberKeys = MutableStateFlow<Set<String>>(emptySet())
    private val pendingEdits = mutableMapOf<String, Boolean>()
    private var loaded = false
    private val initialLoadReady = CompletableDeferred<Unit>()
    private val initialLoad: Future<*>?

    val state: StateFlow<Set<String>> = mutedMemberKeys.asStateFlow()

    init {
        if (deferLoad) {
            initialLoad =
                ioExecutor.submit {
                    try {
                        warmLocked()
                    } finally {
                        initialLoadReady.complete(Unit)
                    }
                }
        } else {
            initialLoad = null
            try {
                runOnExecutor(ioExecutor) { warmLocked() }
            } finally {
                initialLoadReady.complete(Unit)
            }
        }
    }

    internal fun warm() {
        val pending = initialLoad
        if (pending != null) runCatching { pending.get() } else runOnExecutor(ioExecutor) { warmLocked() }
    }

    internal suspend fun awaitReady() {
        initialLoadReady.await()
    }

    @VisibleForTesting
    internal fun awaitPendingWrites() = drainExecutor(ioExecutor)

    fun isMuted(
        accountRef: String?,
        groupIdHex: String?,
        senderIdHex: String?,
    ): Boolean = memberKeyOrNull(accountRef, groupIdHex, senderIdHex)?.let { it in mutedMemberKeys.value } == true

    fun setMuted(
        accountRef: String?,
        groupIdHex: String?,
        senderIdHex: String?,
        muted: Boolean,
    ) {
        val key = memberKeyOrNull(accountRef, groupIdHex, senderIdHex) ?: return
        synchronized(mutationLock) {
            val updated = mutedMemberKeys.value.toMutableSet()
            val changed = if (muted) updated.add(key) else updated.remove(key)
            if (!loaded) {
                pendingEdits[key] = muted
            } else if (!changed) {
                return
            }
            mutedMemberKeys.value = updated.toSet()
        }
        ioExecutor.execute { persistCurrentSnapshotOffMain() }
    }

    /** Account-scoped group ids whose member mutes could outlive a group transition during process death. */
    internal fun groupIdsForAccount(account: String): Set<String> =
        mutedMemberKeys.value.mapNotNullTo(mutableSetOf()) { entry ->
            val parts = entry.split(FIELD_SEPARATOR)
            parts.getOrNull(1)?.takeIf { parts.size == MEMBER_KEY_FIELD_COUNT && parts.first() == account }
        }

    /** An upgraded chat should not make previously silenced members audible again. */
    internal fun moveMemberMutes(
        account: String,
        previousId: String,
        currentId: String,
    ) {
        runOnExecutor(ioExecutor) {
            synchronized(mutationLock) {
                if (!ensureLoadedLocked()) return@runOnExecutor
                val updated =
                    mutedMemberKeys.value.mapTo(mutableSetOf()) { entry ->
                        val fields = entry.split(FIELD_SEPARATOR)
                        if (fields.size == MEMBER_KEY_FIELD_COUNT && fields[0] == account && fields[1] == previousId) {
                            memberKeyOrNull(account, currentId, fields.last()) ?: entry
                        } else {
                            entry
                        }
                    }
                publishLocked(updated, throwOnCommitFailure = false)
            }
        }
    }

    fun retainAccounts(accountRefs: Collection<String>) {
        val retained = accountRefs.mapNotNull(::normalizedTrimmed).toSet()
        removeMatchingAccounts(throwOnCommitFailure = false) { it !in retained }
    }

    fun clearAccount(accountRef: String?) {
        val account = normalizedTrimmed(accountRef) ?: return
        removeMatchingAccounts(throwOnCommitFailure = false) { it == account }
    }

    internal fun removeAccounts(removeAccount: (String) -> Boolean) {
        removeMatchingAccounts(throwOnCommitFailure = true, removeAccount = removeAccount)
    }

    @Suppress("ReturnCount")
    private fun removeMatchingAccounts(
        throwOnCommitFailure: Boolean,
        removeAccount: (String) -> Boolean,
    ) {
        runOnExecutor(ioExecutor) {
            synchronized(mutationLock) {
                if (preferences.contains(KEY_MUTED_MEMBERS)) {
                    val remaining =
                        readMutedMembers(preferences).filterTo(mutableSetOf()) { entry ->
                            accountRefOfMemberKey(entry)?.let(removeAccount) != true
                        }
                    val edit = preferences.edit()
                    if (remaining.isEmpty()) {
                        edit.remove(KEY_MUTED_MEMBERS)
                    } else {
                        edit.putStringSet(KEY_MUTED_MEMBERS, HashSet(remaining))
                    }
                    if (!edit.commit()) {
                        check(!throwOnCommitFailure) { "legacy member mute cleanup not saved" }
                        return@runOnExecutor
                    }
                }
                if (!ensureLoadedLocked()) {
                    check(!throwOnCommitFailure) { "member mute cleanup not saved" }
                    return@runOnExecutor
                }
                val updated =
                    mutedMemberKeys.value.filterTo(mutableSetOf()) { entry ->
                        accountRefOfMemberKey(entry)?.let(removeAccount) != true
                    }
                publishLocked(updated, throwOnCommitFailure)
            }
        }
    }

    private fun warmLocked() {
        val disk = if (synchronized(mutationLock) { loaded }) null else loadAndMigrateLocked()
        if (disk == null) return
        val snapshotToPersist =
            synchronized(mutationLock) {
                if (loaded) {
                    null
                } else {
                    val merged = applyPendingEditsLocked(disk)
                    mutedMemberKeys.value = merged
                    loaded = true
                    merged.takeIf { it != disk }
                }
            }
        if (snapshotToPersist != null) persistDurablyLocked(snapshotToPersist)
    }

    private fun persistCurrentSnapshotOffMain() {
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) return
            preferences.persistAndRetireLegacyKey(KEY_MUTED_MEMBERS) { persistDurablyLocked(mutedMemberKeys.value) }
        }
    }

    private fun ensureLoadedLocked(): Boolean {
        if (!loaded) {
            val disk = loadAndMigrateLocked() ?: return false
            mutedMemberKeys.value = applyPendingEditsLocked(disk)
            loaded = true
        }
        return true
    }

    private fun applyPendingEditsLocked(base: Set<String>): Set<String> {
        if (pendingEdits.isEmpty()) return base
        val merged = base.toMutableSet()
        pendingEdits.forEach { (key, muted) -> if (muted) merged.add(key) else merged.remove(key) }
        pendingEdits.clear()
        return merged.toSet()
    }

    private fun publishLocked(
        updated: Set<String>,
        throwOnCommitFailure: Boolean,
    ) {
        if (updated == mutedMemberKeys.value && !preferences.contains(KEY_MUTED_MEMBERS)) return
        val saved =
            preferences.persistAndRetireLegacyKey(
                legacyKey = KEY_MUTED_MEMBERS,
                errorMessage = if (throwOnCommitFailure) "member mute cleanup not saved" else null,
                legacyErrorMessage = if (throwOnCommitFailure) "legacy member mute cleanup not saved" else null,
            ) { persistDurablyLocked(updated) }
        if (saved) mutedMemberKeys.value = updated.toSet()
    }

    private fun persistDurablyLocked(entries: Set<String>): Boolean =
        try {
            val encoded = encodeJsonStringSet(entries, sorted = true)
            if (encoded == null) {
                secureStore.clearDurably()
            } else {
                secureStore.replaceAllDurably(mapOf(KEY_MUTED_MEMBERS to encoded))
            }
        } catch (_: GeneralSecurityException) {
            false
        }

    @Suppress("ReturnCount")
    private fun loadAndMigrateLocked(): Set<String>? {
        val encrypted =
            try {
                secureStore.readAll()
            } catch (_: GeneralSecurityException) {
                return null
            }
        val legacy = readMutedMembers(preferences)
        val hasLegacyKey = preferences.contains(KEY_MUTED_MEMBERS)
        val sealedRaw = encrypted[KEY_MUTED_MEMBERS]
        val base = if (sealedRaw != null) decodeMembers(sealedRaw) else emptySet()
        if (!hasLegacyKey) return base
        val merged = base + legacy
        val needsWrite = if (sealedRaw != null) merged != base else legacy.isNotEmpty()
        if (!needsWrite || persistDurablyLocked(merged)) {
            runCatching { preferences.edit().remove(KEY_MUTED_MEMBERS).commit() }
        }
        return merged
    }

    internal companion object {
        private const val PREFERENCES_NAME = "whitenoise.member_mute"
        const val SECURE_PREFERENCES_NAME = "whitenoise.member_mute.keystore"
        private const val KEY_ALIAS = "whitenoise.member_mute.aes_gcm.v1"
        private const val KEY_MUTED_MEMBERS = "mutedMembers"
        private const val FIELD_SEPARATOR = '\u0000'
        private const val MEMBER_KEY_FIELD_COUNT = 3
        private val ioExecutor = newSingleThreadDaemonExecutor("wn-member-mute-io")
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        private fun createSecureStore(
            appContext: Context,
            legacyPreferences: SharedPreferences,
        ): KeystoreSecureStore {
            val defaultLegacy = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val isDefault = legacyPreferences === defaultLegacy
            return KeystoreSecureStore(
                context = if (isDefault) appContext else null,
                fileName = SECURE_PREFERENCES_NAME,
                keyProvider = keyProviders.current,
                cacheReads = true,
                backingPreferences = if (isDefault) null else legacyPreferences,
            )
        }

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)

        fun memberKeyOrNull(
            accountRef: String?,
            groupIdHex: String?,
            senderIdHex: String?,
        ): String? {
            val fields =
                listOfNotNull(
                    normalizedTrimmed(accountRef),
                    normalizedLowerHex(groupIdHex),
                    normalizedLowerHex(senderIdHex),
                )
            return fields.takeIf { it.size == MEMBER_KEY_FIELD_COUNT }?.joinToString(FIELD_SEPARATOR.toString())
        }

        fun accountRefOfMemberKey(key: String): String? {
            val fields = key.split(FIELD_SEPARATOR)
            return fields.firstOrNull()?.takeIf { fields.size == MEMBER_KEY_FIELD_COUNT && it.isNotEmpty() }
        }

        fun readMutedMembers(preferences: SharedPreferences): Set<String> =
            preferences
                .getStringSet(KEY_MUTED_MEMBERS, emptySet())
                .orEmpty()
                .filterTo(mutableSetOf()) { accountRefOfMemberKey(it) != null }

        private fun decodeMembers(raw: String): Set<String> {
            val valid: (String) -> String? = { it.takeIf { accountRefOfMemberKey(it) != null } }
            return decodeJsonStringSet(raw, valid)
        }
    }
}
