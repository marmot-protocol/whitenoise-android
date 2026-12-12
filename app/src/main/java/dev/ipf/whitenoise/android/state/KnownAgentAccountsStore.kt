package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Render-time snapshot of account IDs observed as AI agents for the active account, as canonical lowercase
 * public-key hex. [None] marks nobody as an agent, so an unread or empty store never shows a false badge.
 */
@Immutable
internal class KnownAgentAccounts(
    private val accountIdsHex: Set<String>,
) {
    /** Whether [accountIdHex] is a known AI agent account. */
    fun contains(accountIdHex: String?): Boolean {
        val normalized = normalizeAgentAccountId(accountIdHex) ?: return false
        return normalized in accountIdsHex
    }

    /** Compares snapshots by their canonical agent account ID sets. */
    override fun equals(other: Any?): Boolean = other is KnownAgentAccounts && other.accountIdsHex == accountIdsHex

    /** Hashes the canonical agent account ID set. */
    override fun hashCode(): Int = accountIdsHex.hashCode()

    companion object {
        val None = KnownAgentAccounts(emptySet())

        /** Builds a canonical snapshot while keeping the active account itself out of the set. */
        fun of(
            agentIds: Collection<String>,
            ownAccountIdHex: String? = null,
        ): KnownAgentAccounts {
            val own = normalizeAgentAccountId(ownAccountIdHex)
            val ids =
                agentIds
                    .mapNotNull(::normalizeAgentAccountId)
                    .filterNot { it == own }
                    .toHashSet()
            return if (ids.isEmpty()) None else KnownAgentAccounts(ids)
        }
    }
}

/**
 * Persistent per-account store of observed AI agent account IDs (`accountIdHex`), backed by [SharedPreferences]
 * so agent badges survive process restarts.
 *
 * Kept bounded per account ([MAX_ENTRIES_PER_ACCOUNT]) in insertion order so oldest entries are evicted first.
 * Writes bump [revision] only when the persisted set actually changes, letting Compose recompose reactively
 * without redundant work.
 */
internal class KnownAgentAccountsStore(
    private val preferences: SharedPreferences,
) {
    private val lock = Any()
    private val byAccount = HashMap<String, LinkedHashSet<String>>()
    private val _revision = MutableStateFlow(0L)

    /** Monotonically increasing revision bumped whenever any account's known-agent set changes. */
    val revision: StateFlow<Long> = _revision

    /** Returns an immutable snapshot of known agent account IDs for [accountRef]. */
    fun knownAgents(accountRef: String): Set<String> {
        val normalizedAccount = normalizeAccountRef(accountRef) ?: return emptySet()
        return synchronized(lock) { loadLocked(normalizedAccount).toSet() }
    }

    /** Builds a render-time [KnownAgentAccounts] snapshot for [accountRef], excluding [ownAccountIdHex]. */
    fun snapshot(
        accountRef: String?,
        ownAccountIdHex: String? = null,
    ): KnownAgentAccounts {
        val normalizedAccount = normalizeAccountRef(accountRef) ?: return KnownAgentAccounts.None
        return KnownAgentAccounts.of(knownAgents(normalizedAccount), ownAccountIdHex)
    }

    /** True when [accountIdHex] has been recorded as an AI agent for [accountRef]. */
    fun isKnownAgent(
        accountRef: String,
        accountIdHex: String?,
    ): Boolean {
        val normalizedAccount = normalizeAccountRef(accountRef)
        val normalizedAgent = normalizeAgentAccountId(accountIdHex)
        return normalizedAccount != null &&
            normalizedAgent != null &&
            synchronized(lock) { normalizedAgent in loadLocked(normalizedAccount) }
    }

    /** Records [accountIdHex] as a known AI agent for [accountRef]. Returns true if newly added. */
    fun remember(
        accountRef: String,
        accountIdHex: String,
    ): Boolean = rememberAll(accountRef, listOf(accountIdHex))

    /** Records every valid ID in [accountIdsHex] for [accountRef] in a single write. Returns true if any was new. */
    fun rememberAll(
        accountRef: String,
        accountIdsHex: Collection<String>,
    ): Boolean {
        val normalizedAccount = normalizeAccountRef(accountRef)
        val normalizedIds =
            if (normalizedAccount != null) {
                accountIdsHex.mapNotNull(::normalizeAgentAccountId)
            } else {
                emptyList()
            }
        val persisted =
            if (normalizedAccount != null && normalizedIds.isNotEmpty()) {
                synchronized(lock) { addLocked(normalizedAccount, normalizedIds) }
            } else {
                null
            }
        if (normalizedAccount != null && persisted != null) {
            preferences.edit().putString(preferenceKey(normalizedAccount), persisted).apply()
            _revision.value += 1L
        }
        return normalizedAccount != null && persisted != null
    }

    private fun addLocked(
        normalizedAccount: String,
        normalizedIds: List<String>,
    ): String? {
        val entries = loadLocked(normalizedAccount)
        var changed = false
        for (id in normalizedIds) {
            if (entries.add(id)) {
                changed = true
            }
        }
        if (!changed) return null
        while (entries.size > MAX_ENTRIES_PER_ACCOUNT) {
            entries.remove(entries.first())
        }
        return entries.joinToString(ENTRY_SEPARATOR)
    }

    /** Removes all known agent entries persisted or cached for [accountRef]. */
    fun clearAccount(accountRef: String) {
        val normalizedAccount = normalizeAccountRef(accountRef) ?: return
        val key = preferenceKey(normalizedAccount)
        synchronized(lock) { byAccount.remove(normalizedAccount) }
        AgentSenderRegistry.clearAccount(normalizedAccount)
        if (preferences.contains(key)) {
            preferences.edit().remove(key).apply()
            _revision.value += 1L
        }
    }

    /** Account residue hook: drops persisted, cached, and in-memory agent entries for accounts matching [match]. */
    fun removeAccounts(match: AccountResidueMatch) {
        val removedKeys =
            preferences.all.keys.filter { key ->
                lengthPrefixedAccount(key, KEY_PREFIX)?.let(match::trimmedLabel) == true
            }
        synchronized(lock) {
            byAccount.keys.removeAll { account -> match.trimmedLabel(account) }
        }
        AgentSenderRegistry.removeAccounts(match::trimmedLabel)
        if (removedKeys.isNotEmpty()) {
            preferences.edit().apply { removedKeys.forEach(::remove) }.apply()
            _revision.value += 1L
        }
    }

    /** Loads and caches [normalizedAccount]'s persisted IDs while holding [lock]. */
    private fun loadLocked(normalizedAccount: String): LinkedHashSet<String> =
        byAccount.getOrPut(normalizedAccount) {
            val raw = preferences.getString(preferenceKey(normalizedAccount), null).orEmpty()
            val loaded = LinkedHashSet<String>()
            if (raw.isNotEmpty()) {
                for (token in raw.split(ENTRY_SEPARATOR)) {
                    normalizeAgentAccountId(token)?.let(loaded::add)
                }
            }
            while (loaded.size > MAX_ENTRIES_PER_ACCOUNT) {
                loaded.remove(loaded.first())
            }
            loaded
        }

    companion object {
        internal const val PREFS_NAME = "whitenoise.known_agent_accounts"
        internal const val MAX_ENTRIES_PER_ACCOUNT = 256
        private const val KEY_PREFIX = "known_agent_accounts."
        private const val ENTRY_SEPARATOR = ","

        /** Opens the app-private [SharedPreferences]-backed store for [context]. */
        fun forContext(context: Context): KnownAgentAccountsStore =
            KnownAgentAccountsStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            )

        /** Builds the length-prefixed preference key for a normalized account label. */
        private fun preferenceKey(account: String): String = "$KEY_PREFIX${account.length}:$account:"
    }
}

/** Trims an account reference and returns null when blank. */
private fun normalizeAccountRef(accountRef: String?): String? = accountRef?.trim()?.takeIf { it.isNotEmpty() }

/** Trims and lowercases an account ID hex string, returning null when blank. */
private fun normalizeAgentAccountId(id: String?): String? = id?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { null }

private val knownAgentAccountsStoreLock = Any()
private var knownAgentAccountsStoreHolder: Triple<Context, SharedPreferences, KnownAgentAccountsStore>? = null

internal val WhiteNoiseAppState.knownAgentAccountsStore: KnownAgentAccountsStore
    get() =
        synchronized(knownAgentAccountsStoreLock) {
            knownAgentAccountsStoreHolder
                ?.takeIf { it.first === appContext && it.second === preferences }
                ?.third
                ?: run {
                    val mainPrefs = appContext.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                    val store =
                        if (preferences === mainPrefs) {
                            KnownAgentAccountsStore.forContext(appContext)
                        } else {
                            KnownAgentAccountsStore(preferences)
                        }
                    knownAgentAccountsStoreHolder = Triple(appContext, preferences, store)
                    AgentSenderRegistry.onRemembered = { account, sender ->
                        store.remember(account, sender)
                    }
                    store
                }
        }

/** Records a single observed AI agent [accountIdHex] for [accountRef]. */
internal fun WhiteNoiseAppState.rememberKnownAgent(
    accountRef: String?,
    accountIdHex: String?,
) {
    if (accountRef == null || accountIdHex == null) return
    knownAgentAccountsStore.remember(accountRef, accountIdHex)
}

/** Records a batch of observed AI agent [accountIdsHex] for [accountRef]. */
internal fun WhiteNoiseAppState.rememberKnownAgents(
    accountRef: String?,
    accountIdsHex: Collection<String>,
) {
    if (accountRef == null || accountIdsHex.isEmpty()) return
    knownAgentAccountsStore.rememberAll(accountRef, accountIdsHex)
}
