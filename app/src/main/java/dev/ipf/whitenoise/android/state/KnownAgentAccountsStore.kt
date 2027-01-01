package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Render-time snapshot of account IDs observed as AI agents for the active account. */
@Immutable
internal class KnownAgentAccounts(
    private val accountIdsHex: Set<String>,
) {
    fun contains(accountIdHex: String?): Boolean = normalizedLowerHex(accountIdHex)?.let { it in accountIdsHex } == true

    /** These agents and [others]. */
    fun with(others: Set<String>) = if (others.all(::contains)) this else of(accountIdsHex + others)

    override fun equals(other: Any?): Boolean = other is KnownAgentAccounts && other.accountIdsHex == accountIdsHex

    override fun hashCode(): Int = accountIdsHex.hashCode()

    companion object {
        val None = KnownAgentAccounts(emptySet())

        fun of(
            agentIds: Collection<String>,
            ownAccountIdHex: String? = null,
        ): KnownAgentAccounts {
            val own = normalizedLowerHex(ownAccountIdHex)
            val ids = agentIds.mapNotNull(::normalizedLowerHex).filterNot { it == own }.toHashSet()
            return if (ids.isEmpty()) None else KnownAgentAccounts(ids)
        }
    }
}

/** Persistent per-account bounded store of observed AI agent account IDs. */
internal class KnownAgentAccountsStore(
    private val preferences: SharedPreferences,
) {
    private val lock = Any()
    private val byAccount = HashMap<String, LinkedHashSet<String>>()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision

    fun knownAgents(accountRef: String): Set<String> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        return synchronized(lock) { loadLocked(account).toSet() }
    }

    fun snapshot(
        accountRef: String?,
        ownAccountIdHex: String? = null,
    ): KnownAgentAccounts =
        normalizedTrimmed(accountRef)?.let { KnownAgentAccounts.of(knownAgents(it), ownAccountIdHex) }
            ?: KnownAgentAccounts.None

    fun isKnownAgent(
        accountRef: String,
        accountIdHex: String?,
    ): Boolean {
        val account = normalizedTrimmed(accountRef)
        val agent = normalizedLowerHex(accountIdHex)
        return account != null && agent != null && synchronized(lock) { agent in loadLocked(account) }
    }

    fun remember(
        accountRef: String,
        accountIdHex: String,
    ): Boolean = rememberAll(accountRef, listOf(accountIdHex))

    fun rememberAll(
        accountRef: String,
        accountIdsHex: Collection<String>,
    ): Boolean {
        val account = normalizedTrimmed(accountRef)
        val ids = accountIdsHex.mapNotNull(::normalizedLowerHex)
        val persisted =
            if (account != null && ids.isNotEmpty()) {
                synchronized(lock) { addLocked(account, ids) }
            } else {
                null
            } ?: return false
        preferences.edit().putString(preferenceKey(requireNotNull(account)), persisted).apply()
        _revision.value += 1L
        return true
    }

    private fun addLocked(
        normalizedAccount: String,
        normalizedIds: List<String>,
    ): String? {
        val entries = loadLocked(normalizedAccount)
        var changed = false
        for (id in normalizedIds) if (entries.add(id)) changed = true
        if (!changed) return null
        while (entries.size > MAX_ENTRIES_PER_ACCOUNT) entries.remove(entries.first())
        return entries.joinToString(ENTRY_SEPARATOR)
    }

    fun clearAccount(accountRef: String) {
        val account = normalizedTrimmed(accountRef) ?: return
        val key = preferenceKey(account)
        synchronized(lock) { byAccount.remove(account) }
        AgentSenderRegistry.clearAccount(account)
        if (preferences.contains(key)) {
            preferences.edit().remove(key).apply()
            _revision.value += 1L
        }
    }

    fun removeAccounts(match: AccountResidueMatch) {
        val removedKeys =
            preferences.all.keys.filter { key ->
                lengthPrefixedAccount(key, KEY_PREFIX)?.let(match::trimmedLabel) == true
            }
        synchronized(lock) { byAccount.keys.removeAll(match::trimmedLabel) }
        AgentSenderRegistry.removeAccounts(match::trimmedLabel)
        if (removedKeys.isNotEmpty()) {
            preferences.edit().apply { removedKeys.forEach(::remove) }.apply()
            _revision.value += 1L
        }
    }

    private fun loadLocked(normalizedAccount: String): LinkedHashSet<String> =
        byAccount.getOrPut(normalizedAccount) {
            val loaded = LinkedHashSet<String>()
            val raw = preferences.getString(preferenceKey(normalizedAccount), null).orEmpty()
            if (raw.isNotEmpty()) raw.split(ENTRY_SEPARATOR).mapNotNullTo(loaded, ::normalizedLowerHex)
            while (loaded.size > MAX_ENTRIES_PER_ACCOUNT) loaded.remove(loaded.first())
            loaded
        }

    companion object {
        internal const val PREFS_NAME = "whitenoise.known_agent_accounts"
        internal const val MAX_ENTRIES_PER_ACCOUNT = 256
        private const val KEY_PREFIX = "known_agent_accounts."
        private const val ENTRY_SEPARATOR = ","

        fun forContext(context: Context): KnownAgentAccountsStore =
            KnownAgentAccountsStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

        private fun preferenceKey(account: String): String = "$KEY_PREFIX${account.length}:$account:"
    }
}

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
                    AgentSenderRegistry.onRemembered = { account, sender -> store.remember(account, sender) }
                    store
                }
        }

internal fun WhiteNoiseAppState.rememberKnownAgent(
    accountRef: String?,
    accountIdHex: String?,
) {
    if (accountRef != null && accountIdHex != null) knownAgentAccountsStore.remember(accountRef, accountIdHex)
}

internal fun WhiteNoiseAppState.rememberKnownAgents(
    accountRef: String?,
    accountIdsHex: Collection<String>,
) {
    if (accountRef != null && accountIdsHex.isNotEmpty()) {
        knownAgentAccountsStore.rememberAll(accountRef, accountIdsHex)
    }
}
