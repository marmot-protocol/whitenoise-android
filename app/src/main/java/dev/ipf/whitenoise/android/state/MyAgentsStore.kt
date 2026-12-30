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
 * The user's private "Your agent" marks, per account and keyed by public key. An account is its label together with its
 * own key, so another account that later gets the same label never inherits them.
 *
 * A mark is only ever the user's own choice: nothing an agent sends, no name and no picture may write here. It stays on
 * this device, is never published and grants the agent nothing. No mark is ever evicted, because each one is a choice.
 */
internal class MyAgentsStore(
    private val preferences: SharedPreferences,
) {
    private val lock = Any()
    private val byAccount = HashMap<SettingOwner, Set<String>>()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision

    /** The public keys [owner] marked, or none without an account. */
    fun marked(owner: SettingOwner?): Set<String> {
        val account = owner?.let(ScopedPreferenceKey::normalizedOwner) ?: return emptySet()
        return synchronized(lock) { loadLocked(account) }
    }

    /** The marks of [owner] for drawing, without the user's own key. */
    fun snapshot(owner: SettingOwner?): MyAgents {
        val own = normalizedLowerHex(owner?.accountIdHex)
        val ids = marked(owner).filterNotTo(LinkedHashSet()) { it == own }
        return if (ids.isEmpty()) MyAgents.None else MyAgents(ids)
    }

    /**
     * Records or removes the user's mark and returns whether it is now stored as asked. A value that is not a full
     * public key changes nothing. A mark that could not be written is never shown, because it would be gone after a
     * restart, and a removed one would be back. This writes to disk, so it is not for the main thread.
     */
    fun setMine(
        owner: SettingOwner,
        agentIdHex: String,
        mine: Boolean,
    ): Boolean {
        val account = ScopedPreferenceKey.normalizedOwner(owner)
        val agent = normalizedLowerHex(agentIdHex)?.takeIf(PUBLIC_KEY_HEX::matches)
        if (account == null || agent == null) return false
        return synchronized(lock) {
            val current = loadLocked(account)
            val next = if (mine) current + agent else current - agent
            next == current || persistLocked(account, current, next)
        }
    }

    /** Drops every mark of the accounts [match] names, stored or only loaded. Throws when the disk still has them. */
    fun removeAccounts(match: AccountResidueMatch) {
        synchronized(lock) {
            byAccount.keys.removeAll { match.owner(it.label, it.accountIdHex) }
            val keys =
                preferences.all.keys.filter { key ->
                    lengthPrefixedAccount(key, KEY_PREFIX)
                        ?.let { label -> match.owner(label, key.substringAfterLast(':')) } == true
                }
            // Without keys this still writes a removal that an earlier try could not save.
            val saved = preferences.edit().apply { keys.forEach(::remove) }.commit()
            if (keys.isNotEmpty()) _revision.update { it + 1L }
            check(saved) { "agent mark cleanup not saved" }
        }
    }

    /** Publishes [next] once it is on disk, or puts [current] back. The caller holds the lock. */
    private fun persistLocked(
        account: SettingOwner,
        current: Set<String>,
        next: Set<String>,
    ): Boolean {
        val saved = preferences.edit().putMarks(account, next).commit()
        if (saved) {
            byAccount[account] = next
            _revision.update { it + 1L }
        } else {
            // A failed commit still changed the preferences in memory, which a later write would save.
            preferences.edit().putMarks(account, current).apply()
        }
        return saved
    }

    /** Stores [agents] as the marks of [account], or nothing at all without any. */
    private fun SharedPreferences.Editor.putMarks(
        account: SettingOwner,
        agents: Set<String>,
    ): SharedPreferences.Editor =
        if (agents.isEmpty()) {
            remove(preferenceKey(account))
        } else {
            putString(preferenceKey(account), agents.joinToString(ENTRY_SEPARATOR))
        }

    /** Reads the marks once and drops damaged entries. The caller holds the lock. */
    private fun loadLocked(account: SettingOwner): Set<String> =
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
        private fun preferenceKey(account: SettingOwner): String {
            val label = account.label
            return "$KEY_PREFIX${label.length}:$label:${account.accountIdHex}"
        }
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
