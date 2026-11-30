package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer

internal enum class FirstRunAction { NewChat, Invite, Support }

internal data class FirstRunChatHandoff(
    val action: FirstRunAction,
    val account: AccountSummaryFfi,
    val runtime: Int,
    val nickname: String,
)

/** Holds the install-local name and the social action until the native identity is ready. */
internal class FirstRunChats(
    private val preferences: SharedPreferences,
) {
    var nickname by mutableStateOf<String?>(null)
        private set

    var connecting by mutableStateOf(false)
        private set

    var failed by mutableStateOf(false)
        private set

    var nicknameEditable by mutableStateOf(true)
        private set

    var handoff by mutableStateOf<FirstRunChatHandoff?>(null)
        private set

    private var accepted: FirstRunChatHandoff? = null
    val hasAcceptedProfile: Boolean get() = accepted != null

    suspend fun prepare(
        freshInstall: Boolean,
        suggestNickname: suspend () -> String,
    ) {
        if (preferences.getBoolean(COMPLETE, false) || nickname != null) return
        val saved = preferences.getString(NICKNAME, null)
        if (freshInstall || saved != null) setNickname(saved ?: suggestNickname())
    }

    fun setNickname(value: String) {
        val clean = ProfileSanitizer.displayName(value) ?: return
        if (!nicknameEditable || preferences.getBoolean(COMPLETE, false)) return
        preferences.edit().putString(NICKNAME, clean).apply()
        nickname = clean
    }

    /** An existing or newly activated profile ends install-only entry for this device. */
    fun complete() {
        if (!preferences.getBoolean(COMPLETE, false)) {
            preferences.edit().remove(NICKNAME).putBoolean(COMPLETE, true).apply()
        }
        nickname = null
        accepted = null
        failed = false
    }

    fun takeHandoff(request: FirstRunChatHandoff): Boolean {
        if (handoff !== request) return false
        handoff = null
        return true
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Native failures keep the accepted receipt retryable.
    suspend fun connect(
        action: FirstRunAction,
        runtime: Int,
        create: suspend (String) -> AccountSummaryFfi,
        awaitReady: suspend (FirstRunChatHandoff) -> Unit,
    ): Boolean {
        val name = nickname ?: return false
        if (connecting) return false
        connecting = true
        nicknameEditable = false
        failed = false
        try {
            val request =
                accepted?.copy(action = action) ?: FirstRunChatHandoff(action, create(name), runtime, name)
            accepted = request
            // Retry only the wait once native creation and policy qualification have succeeded.
            awaitReady(request)
            if (accepted !== request) return false
            handoff = request
            complete()
            return true
        } catch (failure: Exception) {
            rethrowIfCancellation(failure)
            failed = true
            return false
        } finally {
            connecting = false
        }
    }

    fun leaveConnection(): Boolean {
        if (connecting) return false
        failed = false
        if (accepted == null) return false
        complete()
        return true
    }

    internal companion object {
        const val NICKNAME = "first_run_chats_nickname"
        const val COMPLETE = "first_run_chats_complete"
    }
}
