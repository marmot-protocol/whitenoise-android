package dev.ipf.whitenoise.android.state

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/** Keys are `<account length>:<account>:<candidateHex>:<matchedHex>`, so an account can be cleared on wipe. */
internal const val LOOKALIKE_DISMISSAL_PREFERENCES_NAME = "whitenoise.lookalike_dismissals"

/**
 * Lightweight local store of dismissed `(candidateHex, matchedHex)` lookalike warnings per account.
 *
 * Allows users to dismiss a caution notice for a legitimate same-name person without silencing future
 * alerts if that account later mimics a different contact or escalates to high severity.
 */
internal class LookalikeDismissalPreferences(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(LOOKALIKE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val dismissedKeysFlow = MutableStateFlow(readAllKeys())

    /** Observable snapshot of all dismissed keys across local accounts. */
    val state: StateFlow<Set<String>> = dismissedKeysFlow.asStateFlow()

    /** Dismisses lookalike caution warnings for [candidateHex] matching [matchedHex] under [accountRef]. */
    fun dismiss(
        accountRef: String?,
        candidateHex: String?,
        matchedHex: String?,
    ) {
        val key = entryKey(accountRef, candidateHex, matchedHex) ?: return
        synchronized(lock) {
            if (key in dismissedKeysFlow.value) return
            dismissedKeysFlow.value = dismissedKeysFlow.value + key
            preferences.edit().putBoolean(key, true).apply()
        }
    }

    /** Returns all dismissed `(candidateHex, matchedHex)` pairs for [accountRef]. */
    fun dismissedPairs(
        accountRef: String?,
        snapshot: Set<String> = dismissedKeysFlow.value,
    ): Set<Pair<String, String>> {
        val account = accountRef?.trim()?.takeIf(String::isNotEmpty) ?: return emptySet()
        val prefix = accountPrefix(account)
        val pairs = hashSetOf<Pair<String, String>>()
        snapshot.forEach { key ->
            parsePair(key, prefix)?.let(pairs::add)
        }
        return pairs
    }

    /**
     * Account residue reconciliation hook: durably removes every entry whose account [removeAccount] accepts
     * from both disk and the live in-memory snapshot. Throws on commit failure so cleanup retries.
     */
    internal fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val diskKeysToRemove =
                preferences.all.keys.filter { key ->
                    lengthPrefixedAccount(key, keyPrefix = "")?.let(removeAccount) == true
                }
            if (diskKeysToRemove.isNotEmpty()) {
                val editor = preferences.edit()
                diskKeysToRemove.forEach(editor::remove)
                check(editor.commit()) { "lookalike dismissal cleanup not saved" }
            }
            val remaining =
                dismissedKeysFlow.value.filterTo(hashSetOf()) { key ->
                    lengthPrefixedAccount(key, keyPrefix = "")?.let(removeAccount) != true
                }
            if (remaining != dismissedKeysFlow.value) {
                dismissedKeysFlow.value = remaining
            }
        }
    }

    /** Loads persisted boolean dismissal keys from [preferences]. */
    private fun readAllKeys(): Set<String> =
        preferences.all
            .filterValues { it == true }
            .keys
            .toSet()

    internal companion object {
        /** Builds the canonical length-prefixed storage key for one `(account, candidate, matched)` dismissal. */
        fun entryKey(
            accountRef: String?,
            candidateHex: String?,
            matchedHex: String?,
        ): String? {
            val account = accountRef?.trim()?.takeIf(String::isNotEmpty)
            val candidate = candidateHex?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            val matched = matchedHex?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            return if (account != null && candidate != null && matched != null) {
                "${accountPrefix(account)}$candidate:$matched"
            } else {
                null
            }
        }

        /** Length-prefixes [account] so cleanup matches exact account labels without prefix collisions. */
        private fun accountPrefix(account: String): String = "${account.length}:$account:"

        /** Extracts `(candidateHex, matchedHex)` from [key] when it belongs to [prefix], else null. */
        private fun parsePair(
            key: String,
            prefix: String,
        ): Pair<String, String>? {
            if (!key.startsWith(prefix)) return null
            val rest = key.substring(prefix.length)
            val candidate = rest.substringBefore(':', "")
            val matched = rest.substringAfter(':', "")
            val valid = candidate.isNotEmpty() && matched.isNotEmpty() && ':' !in matched
            return if (valid) candidate to matched else null
        }
    }
}
