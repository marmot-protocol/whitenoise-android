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
    /** An absent choice can inherit; an explicit unmute cannot. */
    private data class Choices(
        val muted: Set<String>,
        val unmuted: Set<String>,
    )

    private val secureStore: KeystoreSecureStore = createSecureStore(context.applicationContext, preferences)
    private val mutationLock = Any()
    private val mutedMemberKeys = MutableStateFlow<Set<String>>(emptySet())

    @Volatile private var unmutedMemberKeys = emptySet<String>()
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

    /** A saved unmute overrides inheritance even when the effective mute set is unchanged. */
    internal fun explicitlyUnmuted(
        accountRef: String,
        groupIdHex: String,
        senderIdHex: String,
    ): Boolean = memberKeyOrNull(accountRef, groupIdHex, senderIdHex)?.let { it in unmutedMemberKeys } == true

    /** Publishes the member filter immediately and queues its durable choice. */
    fun setMuted(
        accountRef: String?,
        groupIdHex: String?,
        senderIdHex: String?,
        muted: Boolean,
    ) {
        val key = memberKeyOrNull(accountRef, groupIdHex, senderIdHex) ?: return
        synchronized(mutationLock) {
            val before = choicesLocked()
            val updated =
                if (muted) {
                    Choices(before.muted + key, before.unmuted - key)
                } else {
                    Choices(before.muted - key, before.unmuted + key)
                }
            if (!loaded) {
                pendingEdits[key] = muted
            } else if (updated == before) {
                return
            }
            replaceChoicesLocked(updated)
        }
        ioExecutor.execute { persistCurrentSnapshotOffMain() }
    }

    /** Account-scoped group ids whose member choices could outlive a group transition during process death. */
    internal fun groupIdsForAccount(account: String): Set<String> =
        (mutedMemberKeys.value + unmutedMemberKeys).mapNotNullTo(mutableSetOf()) { entry ->
            val parts = entry.split(FIELD_SEPARATOR)
            parts.getOrNull(1)?.takeIf { parts.size == MEMBER_KEY_FIELD_COUNT && parts.first() == account }
        }

    /** The notification lookup cache also tracks changes that leave the effective mute set unchanged. */
    internal fun explicitUnmutes(): Set<String> = unmutedMemberKeys

    /** An upgraded chat should not make previously silenced members audible again. */
    internal fun moveMemberMutes(
        account: String,
        previousId: String,
        currentId: String,
        stillCurrent: () -> Boolean = { true },
    ) {
        runOnExecutor(ioExecutor) {
            synchronized(mutationLock) {
                if (!stillCurrent()) return@runOnExecutor
                check(ensureLoadedLocked()) { "member mutes could not be loaded" }
                val before = choicesLocked()
                val muted = before.muted.toMutableSet()
                val unmuted = before.unmuted.toMutableSet()
                for (entry in before.muted + before.unmuted) {
                    val target = upgradedMemberKey(entry, account, previousId, currentId) ?: continue
                    val oldWasMuted = muted.remove(entry)
                    unmuted.remove(entry)
                    // The successor's explicit unmute is a choice even though it is absent from the exposed mute set.
                    if (target !in muted && target !in unmuted) {
                        if (oldWasMuted) muted.add(target) else unmuted.add(target)
                    }
                }
                if (stillCurrent()) publishLocked(Choices(muted, unmuted), throwOnCommitFailure = true)
            }
        }
    }

    /** Returns the new key only for a choice on the predecessor owned by this account. */
    private fun upgradedMemberKey(
        entry: String,
        account: String,
        previousId: String,
        currentId: String,
    ): String? {
        val fields = entry.split(FIELD_SEPARATOR)
        if (fields.size != MEMBER_KEY_FIELD_COUNT || fields[0] != account || fields[1] != previousId) return null
        return memberKeyOrNull(account, currentId, fields.last())?.takeUnless { it == entry }
    }

    /** Removes choices belonging to accounts that no longer exist locally. */
    fun retainAccounts(accountRefs: Collection<String>) {
        val retained = accountRefs.mapNotNull(::normalizedTrimmed).toSet()
        removeMatchingAccounts(throwOnCommitFailure = false) { it !in retained }
    }

    /** Clears both kinds of member choices for one removed account. */
    fun clearAccount(accountRef: String?) {
        val account = normalizedTrimmed(accountRef) ?: return
        removeMatchingAccounts(throwOnCommitFailure = false) { it == account }
    }

    internal fun removeAccounts(removeAccount: (String) -> Boolean) {
        removeMatchingAccounts(throwOnCommitFailure = true, removeAccount = removeAccount)
    }

    /** Retires matching choices in both the legacy preferences and encrypted snapshot. */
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

                /** Leaves all choices for owners outside the removal intact. */
                fun retain(entry: String): Boolean = accountRefOfMemberKey(entry)?.let(removeAccount) != true
                val before = choicesLocked()
                val updated =
                    Choices(
                        before.muted.filterTo(mutableSetOf(), ::retain),
                        before.unmuted.filterTo(mutableSetOf(), ::retain),
                    )
                publishLocked(updated, throwOnCommitFailure)
            }
        }
    }

    /** Loads encrypted choices and reapplies edits made before the executor finished warming. */
    private fun warmLocked() {
        val disk = if (synchronized(mutationLock) { loaded }) null else loadAndMigrateLocked()
        if (disk == null) return
        val snapshotToPersist =
            synchronized(mutationLock) {
                if (loaded) {
                    null
                } else {
                    val merged = applyPendingEditsLocked(disk)
                    replaceChoicesLocked(merged)
                    loaded = true
                    merged.takeIf { it != disk }
                }
            }
        if (snapshotToPersist != null) persistDurablyLocked(snapshotToPersist)
    }

    /** Saves the latest choice pair in one write on the storage executor. */
    private fun persistCurrentSnapshotOffMain() {
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) return
            preferences.persistAndRetireLegacyKey(KEY_MUTED_MEMBERS) { persistDurablyLocked(choicesLocked()) }
        }
    }

    /** Requires a readable snapshot before an update can replace its on-disk contents. */
    private fun ensureLoadedLocked(): Boolean {
        if (!loaded) {
            val disk = loadAndMigrateLocked() ?: return false
            replaceChoicesLocked(applyPendingEditsLocked(disk))
            loaded = true
        }
        return true
    }

    /** Captures the muted and explicit unmute keys under the same store lock. */
    private fun choicesLocked(): Choices = Choices(mutedMemberKeys.value, unmutedMemberKeys)

    /** Updates the private choices and the public mute-only view. */
    private fun replaceChoicesLocked(choices: Choices) {
        unmutedMemberKeys = choices.unmuted
        mutedMemberKeys.value = choices.muted
    }

    /** Applies choices made before loading, retaining their order relative to on-disk state. */
    private fun applyPendingEditsLocked(base: Choices): Choices {
        if (pendingEdits.isEmpty()) return base
        val muted = base.muted.toMutableSet()
        val unmuted = base.unmuted.toMutableSet()
        pendingEdits.forEach { (key, setMuted) ->
            if (setMuted) {
                unmuted.remove(key)
                muted.add(key)
            } else {
                muted.remove(key)
                unmuted.add(key)
            }
        }
        pendingEdits.clear()
        return Choices(muted, unmuted)
    }

    /** Publish only after the encrypted snapshot and any legacy retirement have saved. */
    private fun publishLocked(
        updated: Choices,
        throwOnCommitFailure: Boolean,
    ) {
        if (updated == choicesLocked() && !preferences.contains(KEY_MUTED_MEMBERS)) return
        val saved =
            preferences.persistAndRetireLegacyKey(
                legacyKey = KEY_MUTED_MEMBERS,
                errorMessage = if (throwOnCommitFailure) "member mutes not saved" else null,
                legacyErrorMessage = if (throwOnCommitFailure) "legacy member mute cleanup not saved" else null,
            ) { persistDurablyLocked(updated) }
        if (saved) replaceChoicesLocked(updated)
    }

    /** Stores both choices in the same encrypted snapshot or reports a failed write. */
    private fun persistDurablyLocked(choices: Choices): Boolean =
        try {
            val encoded =
                buildMap {
                    encodeJsonStringSet(choices.muted, sorted = true)?.let { put(KEY_MUTED_MEMBERS, it) }
                    encodeJsonStringSet(choices.unmuted, sorted = true)?.let { put(KEY_UNMUTED_MEMBERS, it) }
                }
            if (encoded.isEmpty()) {
                secureStore.clearDurably()
            } else {
                secureStore.replaceAllDurably(encoded)
            }
        } catch (_: GeneralSecurityException) {
            false
        }

    /** Reads old mute-only snapshots and folds in legacy entries without undoing explicit unmutes. */
    @Suppress("ReturnCount")
    private fun loadAndMigrateLocked(): Choices? {
        val encrypted =
            try {
                secureStore.readAll()
            } catch (_: GeneralSecurityException) {
                return null
            }
        val legacy = readMutedMembers(preferences)
        val hasLegacyKey = preferences.contains(KEY_MUTED_MEMBERS)
        val sealedRaw = encrypted[KEY_MUTED_MEMBERS]
        val unmuted = encrypted[KEY_UNMUTED_MEMBERS]?.let(::decodeMembers).orEmpty()
        val base = Choices(sealedRaw?.let(::decodeMembers).orEmpty() - unmuted, unmuted)
        if (!hasLegacyKey) return base
        val merged = base.copy(muted = base.muted + (legacy - unmuted))
        val needsWrite = merged != base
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
        private const val KEY_UNMUTED_MEMBERS = "unmutedMembers"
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
