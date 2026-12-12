package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.DirectConversationOptionsFfi
import dev.ipf.whitenoise.android.ui.group.disappearingCustomUnits
import dev.ipf.whitenoise.android.ui.group.disappearingPresetSecs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-local, account-scoped defaults used only when founding a new chat.
 * MDK remains authoritative for every created group's current retention policy.
 */
internal class DefaultDisappearingMessagesPreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
) {
    private val mutationLock = Any()
    private val _durations = MutableStateFlow(loadDurations())
    val durations: StateFlow<Map<String, Long>> = _durations.asStateFlow()

    /** Returns Off for an unset account, an absent preference, or an invalid stored value. */
    fun durationFor(
        accountRef: String?,
        snapshot: Map<String, Long> = _durations.value,
    ): Long {
        val key = preferenceKey(accountRef) ?: return OFF_SECONDS
        return snapshot[key] ?: OFF_SECONDS
    }

    /** Saves Off explicitly and rejects values the shared picker cannot produce. */
    fun setDuration(
        accountRef: String?,
        seconds: Long,
    ): Boolean {
        val key = preferenceKey(accountRef)
        if (key == null || !isValidDisappearingMessageDurationSeconds(seconds)) return false
        synchronized(mutationLock) {
            if (_durations.value[key] != seconds || !preferences.contains(key)) {
                preferences.edit().putLong(key, seconds).apply()
                _durations.value = _durations.value + (key to seconds)
            }
        }
        return true
    }

    /** Removes only this device-local account setting after a destructive account wipe. */
    fun removeAccount(accountRef: String?) {
        val key = preferenceKey(accountRef) ?: return
        synchronized(mutationLock) {
            preferences.edit().remove(key).commit()
            _durations.value = _durations.value - key
        }
    }

    /** Durably removes defaults for every account [remove] selects and updates in-memory state. */
    fun removeAccounts(remove: (String) -> Boolean) {
        synchronized(mutationLock) {
            val stale =
                (preferences.all.keys + _durations.value.keys)
                    .filterTo(mutableSetOf()) { key -> accountFromKey(key)?.let(remove) == true }
            if (stale.isEmpty()) return
            val editor = preferences.edit()
            stale.forEach(editor::remove)
            check(editor.commit()) { "default disappearing messages cleanup not saved" }
            _durations.value = _durations.value - stale
        }
    }

    /** Loads only account keys with durations accepted by the shared picker. */
    private fun loadDurations(): Map<String, Long> =
        preferences.all
            .mapNotNull { (key, value) ->
                val seconds = value as? Long
                if (
                    key.startsWith(KEY_PREFIX) &&
                    seconds != null &&
                    isValidDisappearingMessageDurationSeconds(seconds)
                ) {
                    key to seconds
                } else {
                    null
                }
            }.toMap()

    internal companion object {
        internal const val PREFERENCES_NAME = "whitenoise"
        internal const val OFF_SECONDS = 0L
        internal const val KEY_PREFIX = "default_disappearing_messages:"

        /** Keeps account keys distinct even when one identifier is a prefix of another. */
        internal fun preferenceKey(accountRef: String?): String? {
            val account = accountRef?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return "$KEY_PREFIX${account.length}:$account"
        }

        /** Parses the exact trimmed account from `"default_disappearing_messages:<len>:<account>"`. */
        internal fun accountFromKey(key: String): String? {
            val lengthEnd = if (key.startsWith(KEY_PREFIX)) key.indexOf(':', KEY_PREFIX.length) else -1
            val length =
                key
                    .takeIf { lengthEnd > KEY_PREFIX.length }
                    ?.substring(KEY_PREFIX.length, lengthEnd)
                    ?.takeIf { it.all(Char::isDigit) }
                    ?.toIntOrNull()
                    ?.takeIf { it > 0 }
            val accountStart = length?.let { lengthEnd + 1 }
            return accountStart
                ?.takeIf { key.length == it + length }
                ?.let(key::substring)
        }
    }
}

/** True for Off or a positive duration representable by the existing preset/custom picker. */
internal fun isValidDisappearingMessageDurationSeconds(seconds: Long): Boolean =
    seconds in disappearingPresetSecs ||
        disappearingCustomUnits.any { unit ->
            seconds > 0L &&
                seconds % unit.seconds == 0L &&
                seconds / unit.seconds in 1L..unit.max.toLong()
        }

/** Reads the local founding default for the selected account without changing existing chats. */
internal fun WhiteNoiseAppState.defaultDisappearingMessagesSeconds(accountRef: String? = activeAccountRef): Long =
    defaultDisappearingMessagesPreferences.durationFor(accountRef)

/** Updates only the active account's founding default; stale account UI writes are rejected. */
internal fun WhiteNoiseAppState.setDefaultDisappearingMessagesSeconds(
    seconds: Long,
    accountRef: String? = activeAccountRef,
): Boolean {
    if (accountRef == null || activeAccountRef != accountRef) return false
    return defaultDisappearingMessagesPreferences.setDuration(accountRef, seconds)
}

/**
 * Starts a 1:1 DM with the active account's current disappearing-message default.
 *
 * MarmotKit sets both participants as founding admins and includes the timer in the initial Welcome.
 * If the conversation already exists, MarmotKit returns its ID with its existing timer and roles.
 * A nonzero timer needs the recipient's key to support retention; otherwise nothing is created and
 * MarmotKit throws `IncompatibleKeyPackage`, which the caller presents as update guidance.
 * This lower-level variant leaves failure presentation to the caller so the New Message flow can keep
 * an inline retry state instead of collapsing everything into a transient toast.
 */
internal suspend fun WhiteNoiseAppState.createProfileChatGroup(npub: String): String {
    val account = activeAccountRef ?: throw StartProfileChatNoActiveAccountException()
    val retentionSeconds = defaultDisappearingMessagesSeconds(account)
    return marmotIo(MarmotTraceSection.CREATE_GROUP) {
        startDirectConversationWithOptions(
            account,
            npub,
            DirectConversationOptionsFfi(disappearingMessageSecs = retentionSeconds.toULong()),
        )
    }
}
