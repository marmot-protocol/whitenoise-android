package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** The agents the active account's user marked as their own, by public key. */
@Immutable
internal data class MyAgents(
    val accountIdsHex: Set<String>,
) {
    /** Whether the user marked this account as their own agent. */
    fun contains(accountIdHex: String?): Boolean = normalizedLowerHex(accountIdHex)?.let { it in accountIdsHex } == true

    companion object {
        val None = MyAgents(emptySet())
    }
}

/**
 * The user's private "Your agent" marks, per account and keyed by public key.
 *
 * A mark is only ever the user's own choice: nothing an agent sends, no name and no picture may write here. It stays on
 * this device, is never published and grants the agent nothing. No mark is ever evicted, because each one is a choice.
 */
internal class MyAgentsStore(
    private val preferences: SharedPreferences,
) {
    private val lock = Any()
    private val byAccount = HashMap<String, Set<String>>()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision

    /** The public keys [accountRef] marked, or none without an account. */
    fun marked(accountRef: String?): Set<String> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        return synchronized(lock) { loadLocked(account) }
    }

    /** The marks of [accountRef] for drawing, without the user's own key. */
    fun snapshot(
        accountRef: String?,
        ownAccountIdHex: String? = null,
    ): MyAgents {
        val own = normalizedLowerHex(ownAccountIdHex)
        val ids = marked(accountRef).filterNotTo(LinkedHashSet()) { it == own }
        return if (ids.isEmpty()) MyAgents.None else MyAgents(ids)
    }

    /** Records or removes the user's mark; a value that is not a full public key changes nothing. */
    fun setMine(
        accountRef: String,
        agentIdHex: String,
        mine: Boolean,
    ): Boolean {
        val account = normalizedTrimmed(accountRef)
        val agent = normalizedLowerHex(agentIdHex)?.takeIf(PUBLIC_KEY_HEX::matches)
        val changed =
            account != null &&
                agent != null &&
                synchronized(lock) {
                    val current = loadLocked(account)
                    val next = if (mine) current + agent else current - agent
                    if (next != current) persistLocked(account, next)
                    next != current
                }
        if (changed) _revision.update { it + 1L }
        return changed
    }

    /** Drops every mark of the accounts [match] names, stored or only loaded. */
    fun removeAccounts(match: AccountResidueMatch) {
        val removed =
            synchronized(lock) {
                byAccount.keys.removeAll(match::trimmedLabel)
                val keys =
                    preferences.all.keys.filter { key ->
                        lengthPrefixedAccount(key, KEY_PREFIX)?.let(match::trimmedLabel) == true
                    }
                if (keys.isNotEmpty()) preferences.edit().apply { keys.forEach(::remove) }.apply()
                keys.isNotEmpty()
            }
        if (removed) _revision.update { it + 1L }
    }

    /** Keeps [agents] in memory and on disk. The caller holds the lock. */
    private fun persistLocked(
        account: String,
        agents: Set<String>,
    ) {
        byAccount[account] = agents
        val edit = preferences.edit()
        if (agents.isEmpty()) {
            edit.remove(preferenceKey(account))
        } else {
            edit.putString(preferenceKey(account), agents.joinToString(ENTRY_SEPARATOR))
        }
        edit.apply()
    }

    /** Reads the marks once and drops damaged entries. The caller holds the lock. */
    private fun loadLocked(account: String): Set<String> =
        byAccount.getOrPut(account) {
            readPrefSafe(null) { preferences.getString(preferenceKey(account), null) }
                .orEmpty()
                .split(ENTRY_SEPARATOR)
                .mapNotNull(::normalizedLowerHex)
                .filterTo(LinkedHashSet(), PUBLIC_KEY_HEX::matches)
        }

    companion object {
        internal const val PREFS_NAME = "whitenoise.my_agents"
        private const val KEY_PREFIX = "my_agents."
        private const val ENTRY_SEPARATOR = ","
        private val PUBLIC_KEY_HEX = Regex("[0-9a-f]{64}")

        /** Opens the store on the app's own preference file. */
        fun forContext(context: Context): MyAgentsStore {
            val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return MyAgentsStore(preferences)
        }

        /** The length prefix keeps an account from matching another one that starts the same. */
        private fun preferenceKey(account: String): String = "$KEY_PREFIX${account.length}:$account:"
    }
}

private val myAgentsStoreLock = Any()
private var myAgentsStoreHolder: Triple<Context, SharedPreferences, MyAgentsStore>? = null

/** Process-wide marks store; a test app state with its own preferences gets its own store. */
internal val WhiteNoiseAppState.myAgentsStore: MyAgentsStore
    get() =
        synchronized(myAgentsStoreLock) {
            myAgentsStoreHolder
                ?.takeIf { it.first === appContext && it.second === preferences }
                ?.third
                ?: run {
                    val mainPrefs = appContext.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                    val store =
                        if (preferences === mainPrefs) {
                            MyAgentsStore.forContext(appContext)
                        } else {
                            MyAgentsStore(preferences)
                        }
                    myAgentsStoreHolder = Triple(appContext, preferences, store)
                    store
                }
        }
