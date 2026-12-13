package dev.ipf.whitenoise.android.state

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val LOOKALIKE_DISMISSAL_PREFERENCES_NAME = "whitenoise.lookalike_dismissals"

/** Local store of dismissed `(candidateHex, matchedHex)` lookalike warnings per account. */
internal class LookalikeDismissalPreferences(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(LOOKALIKE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val dismissedKeysFlow =
        MutableStateFlow(
            preferences.all
                .filterValues { it == true }
                .keys
                .toSet(),
        )
    val state: StateFlow<Set<String>> = dismissedKeysFlow.asStateFlow()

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

    fun dismissedPairs(
        accountRef: String?,
        snapshot: Set<String> = dismissedKeysFlow.value,
    ): Set<Pair<String, String>> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        val prefix = accountPrefix(account)
        return snapshot.mapNotNullTo(hashSetOf()) { parsePair(it, prefix) }
    }

    internal fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val matches: (String) -> Boolean = { key ->
                lengthPrefixedAccount(key, keyPrefix = "")?.let(removeAccount) == true
            }
            val diskKeysToRemove = preferences.all.keys.filter(matches)
            if (diskKeysToRemove.isNotEmpty()) {
                val editor = preferences.edit()
                diskKeysToRemove.forEach(editor::remove)
                check(editor.commit()) { "lookalike dismissal cleanup not saved" }
            }
            val remaining = dismissedKeysFlow.value.filterNotTo(hashSetOf(), matches)
            if (remaining != dismissedKeysFlow.value) dismissedKeysFlow.value = remaining
        }
    }

    internal companion object {
        fun entryKey(
            accountRef: String?,
            candidateHex: String?,
            matchedHex: String?,
        ): String? {
            val account = normalizedTrimmed(accountRef)
            val candidate = normalizedLowerHex(candidateHex)
            val matched = normalizedLowerHex(matchedHex)
            return if (account != null && candidate != null && matched != null) {
                "${accountPrefix(account)}$candidate:$matched"
            } else {
                null
            }
        }

        private fun accountPrefix(account: String): String = "${account.length}:$account:"

        private fun parsePair(
            key: String,
            prefix: String,
        ): Pair<String, String>? {
            if (!key.startsWith(prefix)) return null
            val rest = key.substring(prefix.length)
            val candidate = rest.substringBefore(':', "")
            val matched = rest.substringAfter(':', "")
            return if (candidate.isNotEmpty() && matched.isNotEmpty() && ':' !in matched) candidate to matched else null
        }
    }
}
