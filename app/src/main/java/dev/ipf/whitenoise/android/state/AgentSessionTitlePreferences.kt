package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.WeakHashMap

/** A chat's choice for showing its agent's session title as the chat name: follow the default, always or never. */
internal enum class AgentSessionTitleMode { Inherit, On, Off }

/**
 * Local display choice: whether a chat with an agent shows the agent's session title in place of the group name. The
 * default is device-wide; each chat can follow it or override it. Nothing here reaches the group.
 */
internal class AgentSessionTitlePreferences(
    private val preferences: SharedPreferences,
) {
    var showByDefault by mutableStateOf(preferences.getBoolean(DEFAULT_KEY, false))
        private set

    // Bumped on every chat write so Compose readers of [mode] recompose; values are read from the preferences.
    private var chatRevision by mutableIntStateOf(0)

    fun updateDefault(enabled: Boolean) {
        preferences.edit().putBoolean(DEFAULT_KEY, enabled).apply()
        showByDefault = enabled
    }

    fun mode(
        accountRef: String?,
        groupIdHex: String,
    ): AgentSessionTitleMode {
        chatRevision
        val key = chatKey(accountRef, groupIdHex) ?: return AgentSessionTitleMode.Inherit
        val stored = runCatching { preferences.getString(key, null) }.getOrNull()
        return AgentSessionTitleMode.entries.firstOrNull { it.name == stored && it != AgentSessionTitleMode.Inherit }
            ?: AgentSessionTitleMode.Inherit
    }

    fun updateMode(
        accountRef: String?,
        groupIdHex: String,
        mode: AgentSessionTitleMode,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        val edit = preferences.edit()
        if (mode == AgentSessionTitleMode.Inherit) edit.remove(key) else edit.putString(key, mode.name)
        edit.apply()
        chatRevision++
    }

    /** True when the chat shows the session title, after its own choice and then the default. */
    fun shows(
        accountRef: String?,
        groupIdHex: String,
    ): Boolean =
        when (mode(accountRef, groupIdHex)) {
            AgentSessionTitleMode.Inherit -> showByDefault
            AgentSessionTitleMode.On -> true
            AgentSessionTitleMode.Off -> false
        }

    companion object {
        private const val DEFAULT_KEY = "agent_session_title_as_chat_name"

        /** Per-chat keys: the prefix, the account, then the group; removed with the account. */
        internal const val CHAT_KEY_PREFIX = "agent_session_title_chat:"

        fun chatKey(
            accountRef: String?,
            groupIdHex: String,
        ): String? {
            val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef)
            val group = LongMessageCollapsePreferences.normalizedGroupId(groupIdHex)
            return if (account != null && group != null) "$CHAT_KEY_PREFIX$account:$group" else null
        }
    }
}

private val agentSessionTitleHolders = WeakHashMap<WhiteNoiseAppState, AgentSessionTitlePreferences>()

/** One shared choice per app state, so the header, chat details and settings stay in step. */
internal val WhiteNoiseAppState.agentSessionTitlePreferences: AgentSessionTitlePreferences
    get() =
        synchronized(agentSessionTitleHolders) {
            agentSessionTitleHolders.getOrPut(this) { AgentSessionTitlePreferences(preferences) }
        }
