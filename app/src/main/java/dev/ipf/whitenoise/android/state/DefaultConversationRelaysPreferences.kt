package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences

/** File of the per-account founding relays; accountResidueStores() clears an account's key with the account. */
internal const val DEFAULT_CONVERSATION_RELAYS_PREFERENCES_NAME = "whitenoise.default_conversation_relays"

/**
 * Device-local, account-scoped routing relays for chats this account founds (mdk#1369). Unset means MDK's configured
 * relays. Read only at creation: MDK owns each existing chat's relays, and admins change them per chat.
 */
internal class DefaultConversationRelaysPreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(
            DEFAULT_CONVERSATION_RELAYS_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        ),
) {
    /** The stored list, or null when this account uses MDK's configured relays. */
    fun relaysFor(accountRef: String?): List<String>? {
        val key = preferenceKey(accountRef) ?: return null
        return preferences
            .getString(key, null)
            ?.split('\n')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.takeIf(List<String>::isNotEmpty)
    }

    /** Stores [relays] for [accountRef]; an empty list goes back to MDK's configured relays. */
    fun setRelays(
        accountRef: String?,
        relays: List<String>,
    ): Boolean {
        val key = preferenceKey(accountRef) ?: return false
        val cleaned = relays.map(String::trim).filter(String::isNotEmpty)
        preferences
            .edit()
            .apply { if (cleaned.isEmpty()) remove(key) else putString(key, cleaned.joinToString("\n")) }
            .apply()
        return true
    }

    internal companion object {
        /**
         * `<length>:<account>:relays`, the shape lengthPrefixedAccount() reads, which keeps account keys distinct even
         * when one identifier is a prefix of another.
         */
        internal fun preferenceKey(accountRef: String?): String? {
            val account = accountRef?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return "${account.length}:$account:relays"
        }
    }
}

/** The founding relays for a chat the account creates; null leaves MDK's configured relays. */
internal fun WhiteNoiseAppState.defaultConversationRelays(accountRef: String? = activeAccountRef): List<String>? =
    DefaultConversationRelaysPreferences(appContext).relaysFor(accountRef)

/** Updates only the active account's founding relays; stale account UI writes are rejected. */
internal fun WhiteNoiseAppState.setDefaultConversationRelays(
    relays: List<String>,
    accountRef: String? = activeAccountRef,
): Boolean {
    if (accountRef == null || activeAccountRef != accountRef) return false
    return DefaultConversationRelaysPreferences(appContext).setRelays(accountRef, relays)
}
